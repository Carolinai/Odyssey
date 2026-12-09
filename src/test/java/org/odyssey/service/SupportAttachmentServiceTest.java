package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.store.ChatStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 智能支持附件上传服务测试（spec-smart-support-m1 Task 3）：
 * 1. txt 上传后 manifest 可见、read 带行号正确
 * 2. zip 正常条目解包成功且 files 列出
 * 3. zip 含 ../evil.txt 越界条目 → 拒绝整个包（zip-slip）
 * 4. docx 上传后提取文本含原文字
 * 5. 超 100MB 拒绝（Mockito 模拟 size）
 * 6. read 越界路径（../x）→ IllegalArgumentException
 */
@SpringBootTest
class SupportAttachmentServiceTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private SupportAttachmentService attachmentService;

    @Autowired
    private ChatStore chatStore;

    @Autowired
    private OdysseyProperties properties;

    private long sessionId;

    @BeforeEach
    void setup() {
        sessionId = chatStore.createSession("tester", "附件测试", "support");
    }

    /** ① txt 上传：store 结果、manifest 可见、read 带行号 */
    @Test
    void txt上传后manifest可见且read带行号() throws IOException {
        MockMultipartFile file = new MockMultipartFile("file", "run.log", "text/plain",
                "第一行\n第二行\n第三行".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> result = attachmentService.store(sessionId, file);

        assertEquals("run.log", result.get("name"));
        assertEquals("text", result.get("kind"));
        assertEquals(0, ((List<?>) result.get("files")).size(), "纯文本无派生产物");

        // manifest 可见：path 相对会话附件根（含 {uuid}/ 前缀），head 为前 200 字符
        String uuid = (String) result.get("uuid");
        List<Map<String, Object>> manifest = attachmentService.manifest(sessionId);
        assertEquals(1, manifest.size());
        assertEquals(uuid + "/run.log", manifest.get(0).get("path"));
        assertEquals("第一行\n第二行\n第三行", manifest.get(0).get("head"));

        // 往返一致：manifest 返回的 path 直接喂给 read 应能读到（同一套相对路径）
        String manifestPath = (String) manifest.get(0).get("path");

        // read 全量带行号（1-based，格式 "行号: 内容"）
        String all = attachmentService.read(sessionId, manifestPath, 1, 100);
        assertTrue(all.contains("1: 第一行"));
        assertTrue(all.contains("2: 第二行"));
        assertTrue(all.contains("3: 第三行"));

        // read 分页：从第 2 行起只取 1 行
        String page = attachmentService.read(sessionId, manifestPath, 2, 1);
        assertFalse(page.contains("第一行"));
        assertTrue(page.contains("2: 第二行"));
        assertFalse(page.contains("3: 第三行"));
    }

    /** ② zip 正常条目解包成功，files 列出相对路径且落盘可见 */
    @Test
    void zip正常条目解包成功且files列出() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("a.txt", "hello");
        entries.put("sub/b.txt", "world");
        byte[] zip = zipOf(entries);

        Map<String, Object> result = attachmentService.store(sessionId,
                new MockMultipartFile("file", "bundle.zip", "application/zip", zip));
        assertEquals("archive", result.get("kind"));

        String uuid = (String) result.get("uuid");

        // files 体现解包布局：相对 {uuid} 工作目录，带 {uuid}-files/ 前缀
        @SuppressWarnings("unchecked")
        List<String> files = (List<String>) result.get("files");
        assertTrue(files.contains(uuid + "-files/a.txt"));
        assertTrue(files.contains(uuid + "-files/sub/b.txt"));

        // 落盘布局：{data-dir}/data/support/{sessionId}/{uuid}/{uuid}-files/a.txt
        Path extracted = Paths.get(properties.getDataDir(), "data", "support",
                String.valueOf(sessionId), uuid, uuid + "-files", "a.txt");
        assertTrue(Files.exists(extracted), "解包产物应存在于 {uuid}/{uuid}-files/ 下");

        // manifest 路径 = "{uuid}/" + files 条目（前缀一致），且可直接喂给 read 往返
        List<String> manifestPaths = manifestPaths();
        String manifestPath = uuid + "/" + uuid + "-files/a.txt";
        assertTrue(manifestPaths.contains(manifestPath));
        assertTrue(manifestPaths.contains(uuid + "/" + uuid + "-files/sub/b.txt"));
        String content = attachmentService.read(sessionId, manifestPath, 1, 10);
        assertTrue(content.contains("1: hello"));
    }

    /** ③ zip 含 ../evil.txt 越界条目：zip-slip 防护拒绝整个包 */
    @Test
    void zip含越界条目抛IllegalArgumentException() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("ok.txt", "fine");
        entries.put("../evil.txt", "boom");
        byte[] zip = zipOf(entries);

        MockMultipartFile file = new MockMultipartFile("file", "evil.zip", "application/zip", zip);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> attachmentService.store(sessionId, file));
        assertTrue(e.getMessage().contains("../evil.txt"), "报错应指出越界条目");

        // 拒绝整个包：半成品目录已清理，manifest 不留任何文件
        assertTrue(attachmentService.manifest(sessionId).isEmpty(), "失败的包不应残留文件");
    }

    /** ④ docx 上传后提取文本写 {uuid}.txt 且含原文字 */
    @Test
    void docx上传后提取文本含原文字() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (XWPFDocument doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("Odyssey 附件提取测试文字");
            doc.write(bos);
        }
        Map<String, Object> result = attachmentService.store(sessionId,
                new MockMultipartFile("file", "说明.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        bos.toByteArray()));
        assertEquals("office", result.get("kind"));

        String uuid = (String) result.get("uuid");
        assertEquals(java.util.Collections.singletonList(uuid + ".txt"), result.get("files"));

        // 提取文本落盘在 {uuid}/{uuid}.txt，经 read（相对会话附件根）读到且包含原文字
        String text = attachmentService.read(sessionId, uuid + "/" + uuid + ".txt", 1, 100);
        assertTrue(text.contains("Odyssey 附件提取测试文字"));

        // manifest 中同样可见（与 read 同一套相对路径）
        assertTrue(manifestPaths().contains(uuid + "/" + uuid + ".txt"));
    }

    /** ⑤ 超 100MB 拒绝（Mockito 模拟 size，不真造大文件） */
    @Test
    void 超过100MB拒绝() {
        org.springframework.web.multipart.MultipartFile big = mock(org.springframework.web.multipart.MultipartFile.class);
        when(big.isEmpty()).thenReturn(false);
        when(big.getSize()).thenReturn(100L * 1024 * 1024 + 1);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> attachmentService.store(sessionId, big));
        assertTrue(e.getMessage().contains("100MB"));
    }

    /** ⑥ read 越界路径抛 IllegalArgumentException */
    @Test
    void read越界路径抛IllegalArgumentException() {
        assertThrows(IllegalArgumentException.class,
                () -> attachmentService.read(sessionId, "../x", 1, 10));
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 当前会话 manifest 的全部 path（排序无关，只断言包含关系） */
    private List<String> manifestPaths() throws IOException {
        List<String> paths = new java.util.ArrayList<>();
        for (Map<String, Object> item : attachmentService.manifest(sessionId)) {
            paths.add((String) item.get("path"));
        }
        return paths;
    }

    /** 测试内现做 zip（UTF-8 文件名），不落二进制 fixture */
    private byte[] zipOf(Map<String, String> entries) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        } catch (IOException e) {
            throw new IllegalStateException("构造测试 zip 失败", e);
        }
        return bos.toByteArray();
    }
}
