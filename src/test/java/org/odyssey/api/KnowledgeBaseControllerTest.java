package org.odyssey.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.service.kb.KbParseTaskHandler;
import org.odyssey.service.kb.QdrantClient;
import org.odyssey.store.kb.KbDocumentStore;
import org.odyssey.store.kb.KbFolderStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 知识库 REST 接口测试（AI 知识库 B1 Task 7）：临时数据目录 + 打桩解析任务与 Qdrant，
 * 覆盖文件夹增删改查 / 多文件上传（重复内容与同名替换）/ 文档列表 / 级联删除 / 重试 / 格式校验。
 * 上传大小上限统一压到 1KB，便于在测试里构造「超限」文件。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class KnowledgeBaseControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
        // 上传大小上限压小（EX-04 校验逻辑走控制器侧读取的同一配置），便于构造超限用例
        registry.add("spring.servlet.multipart.max-file-size", () -> "1KB");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private KbFolderStore folderStore;

    @Autowired
    private KbDocumentStore docStore;

    /** 打桩：解析任务提交与 Qdrant 删除只断言调用，不真跑管道 / 不真连向量库 */
    @MockBean
    private KbParseTaskHandler parseHandler;

    @MockBean
    private QdrantClient qdrant;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void resetMocks() {
        // @MockBean 实例跨用例共享，逐用例复位避免 verify 计数串扰
        reset(parseHandler, qdrant);
    }

    @AfterEach
    void cleanUploadedFiles() throws Exception {
        // 兜底清理落盘文件（各用例自建独立文件夹，正常互不影响）
        Path kb = tempDir.resolve("kb");
        if (Files.exists(kb)) {
            deleteRecursively(kb);
        }
    }

    // ========== 文件夹 ==========

    @Test
    void 建文件夹成功_返回snake_case字段与初始计数() throws Exception {
        mvc.perform(post("/api/kb/folders")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"接入文档\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.folder_id").value(org.hamcrest.Matchers.startsWith("fld_")))
                .andExpect(jsonPath("$.name").value("接入文档"))
                .andExpect(jsonPath("$.doc_count").value(0))
                .andExpect(jsonPath("$.created_at").isNotEmpty());

        // 全量列表可见
        mvc.perform(get("/api/kb/folders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].folder_id").isNotEmpty())
                .andExpect(jsonPath("$[0].doc_count").exists());
    }

    @Test
    void 同级重名建文件夹返回400() throws Exception {
        createFolder("重名组");
        mvc.perform(post("/api/kb/folders")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"重名组\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已存在")));
    }

    @Test
    void 改名成功_非法名返回400() throws Exception {
        String folderId = createFolder("旧名组");

        mvc.perform(put("/api/kb/folders/" + folderId)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"新名组\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("新名组"));

        // 非法字符 / 空名走 store 校验 → 400
        mvc.perform(put("/api/kb/folders/" + folderId)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"a/b\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 删除不存在的文件夹返回400() throws Exception {
        mvc.perform(delete("/api/kb/folders/fld_notexist"))
                .andExpect(status().isBadRequest());
    }

    // ========== 上传 ==========

    @Test
    void 上传3文件产生3记录3任务提交且文件落盘() throws Exception {
        String folderId = createFolder("上传组");

        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("a.txt", "内容甲"))
                .file(file("b.md", "内容乙"))
                .file(file("c.csv", "内容丙")));

        JsonNode results = mapper.readTree(body);
        assertEquals(3, results.size());
        for (int i = 0; i < 3; i++) {
            assertTrue(results.get(i).has("doc_id"));
            assertEquals("待解析", results.get(i).get("parse_status").asText());
        }

        // 3 条记录全部待解析、version=1
        assertEquals(3, docStore.listByFolder(folderId).size());
        // 3 次解析任务提交（docId 与文件名逐一对上）
        ArgumentCaptor<String> docIds = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
        verify(parseHandler, times(3)).submit(docIds.capture(), anyString(),
                names.capture(), any(), anyString());
        assertEquals(Arrays.asList("a.txt", "b.md", "c.csv"), names.getAllValues());
        // 文件按 data/kb/{folderId}/{docId}/ 约定落盘
        for (int i = 0; i < 3; i++) {
            String docId = docIds.getAllValues().get(i);
            assertTrue(Files.exists(tempDir.resolve("kb").resolve(folderId)
                    .resolve(docId).resolve(names.getAllValues().get(i))));
        }
    }

    @Test
    void 超限文件拒绝_其余正常入库() throws Exception {
        String folderId = createFolder("超限组");

        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("ok.txt", "正常内容"))
                .file(file("big.txt", repeat("超限内容", 400)))); // > 1KB

        JsonNode results = mapper.readTree(body);
        assertEquals(2, results.size());
        assertEquals("ok.txt", results.get(0).get("file_name").asText());
        assertTrue(results.get(0).has("doc_id"));
        assertEquals("big.txt", results.get(1).get("file_name").asText());
        assertTrue(results.get(1).get("rejected").asBoolean());
        assertNull(results.get(1).get("doc_id"));

        // 只有 1 条入库记录，且只提交 1 个解析任务
        assertEquals(1, docStore.listByFolder(folderId).size());
        verify(parseHandler, times(1)).submit(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void 重复内容返回duplicated标记且不入库() throws Exception {
        String folderId = createFolder("查重组");
        upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("a.txt", "相同内容")));
        String firstDocId = docStore.listByFolder(folderId).get(0).get("docId").toString();

        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("a.txt", "相同内容")));

        JsonNode results = mapper.readTree(body);
        assertTrue(results.get(0).get("duplicated").asBoolean());
        assertNull(results.get(0).get("doc_id"));
        assertEquals(firstDocId, results.get(0).get("existing_doc_id").asText());
        // 仍只有 1 条记录，且没有新增解析任务
        assertEquals(1, docStore.listByFolder(folderId).size());
        verify(parseHandler, times(1)).submit(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void 同名不同内容返回same_name_确认替换后旧删新入库version加一() throws Exception {
        String folderId = createFolder("替换组");
        String oldDocId = uploadOne(folderId, "x.txt", "第一版内容");

        // 未确认：返回 same_name 标记，不入库
        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("x.txt", "第二版内容")));
        JsonNode results = mapper.readTree(body);
        assertTrue(results.get(0).get("same_name").asBoolean());
        assertEquals(oldDocId, results.get(0).get("existing_doc_id").asText());
        assertEquals(1, docStore.listByFolder(folderId).size());

        // 确认替换：旧 doc 下线，新 doc version=2
        String replaceBody = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("x.txt", "第二版内容"))
                .param("replaceSameName", "true"));
        JsonNode replaced = mapper.readTree(replaceBody);
        String newDocId = replaced.get(0).get("doc_id").asText();
        assertFalse(newDocId.equals(oldDocId));

        assertNull(docStore.get(oldDocId)); // 旧记录已删
        assertEquals(2, ((Number) docStore.get(newDocId).get("version")).intValue());
        verify(qdrant).deleteByDoc(oldDocId); // 旧向量已删
        // 旧目录已清、新文件落盘
        assertFalse(Files.exists(tempDir.resolve("kb").resolve(folderId).resolve(oldDocId)));
        assertTrue(Files.exists(tempDir.resolve("kb").resolve(folderId).resolve(newDocId).resolve("x.txt")));
    }

    @Test
    void 非法扩展名单文件返回400_混合批次其余正常入库() throws Exception {
        String folderId = createFolder("格式组");

        // 单个非法文件：无可入库项 → 400
        mvc.perform(multipart("/api/kb/folders/" + folderId + "/documents")
                        .file(file("virus.exe", "恶意内容")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不支持")));

        // 混合批次：非法的不入库，其余正常入库（PRD EX-03）
        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("bad.zip", "压缩包"))
                .file(file("good.txt", "合法内容")));
        JsonNode results = mapper.readTree(body);
        assertEquals(2, results.size());
        assertTrue(results.get(0).get("rejected").asBoolean());
        assertTrue(results.get(1).has("doc_id"));
        assertEquals(1, docStore.listByFolder(folderId).size());
    }

    @Test
    void 上传到不存在的文件夹返回400() throws Exception {
        mvc.perform(multipart("/api/kb/folders/fld_notexist/documents")
                        .file(file("a.txt", "内容")))
                .andExpect(status().isBadRequest());
    }

    // ========== 文档列表 / 删除 / 重试 ==========

    @Test
    void 文档列表含状态切片数版本与失败原因字段() throws Exception {
        String folderId = createFolder("列表组");
        String docId = uploadOne(folderId, "d.txt", "列表内容");
        // 模拟解析失败落原因，验证 parse_error 透出
        docStore.markStatus(docId, KbDocumentStore.STATUS_FAILED, "嵌入服务不可用", 0);

        mvc.perform(get("/api/kb/folders/" + folderId + "/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].doc_id").value(docId))
                .andExpect(jsonPath("$[0].file_name").value("d.txt"))
                .andExpect(jsonPath("$[0].parse_status").value("解析失败"))
                .andExpect(jsonPath("$[0].parse_error").value("嵌入服务不可用"))
                .andExpect(jsonPath("$[0].chunk_count").exists())
                .andExpect(jsonPath("$[0].version").value(1));
    }

    @Test
    void 删除文档级联删记录文件与向量() throws Exception {
        String folderId = createFolder("删文档组");
        String docId = uploadOne(folderId, "del.txt", "待删除内容");
        Path docDir = tempDir.resolve("kb").resolve(folderId).resolve(docId);
        assertTrue(Files.exists(docDir));

        mvc.perform(delete("/api/kb/documents/" + docId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));

        assertNull(docStore.get(docId)); // 记录已删
        verify(qdrant).deleteByDoc(docId); // 向量已删
        assertFalse(Files.exists(docDir)); // 原文件目录已删
    }

    @Test
    void 删除不存在的文档返回400() throws Exception {
        mvc.perform(delete("/api/kb/documents/doc_notexist"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 删除文件夹级联返回被删文档列表并清文件与向量() throws Exception {
        String folderId = createFolder("删文件夹组");
        String docId1 = uploadOne(folderId, "f1.txt", "文件夹内容一");
        String docId2 = uploadOne(folderId, "f2.txt", "文件夹内容二");

        String body = mvc.perform(delete("/api/kb/folders/" + folderId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode result = mapper.readTree(body);
        assertEquals(2, result.get("deleted_doc_ids").size());
        assertTrue(result.get("deleted_doc_ids").toString().contains(docId1));
        assertTrue(result.get("deleted_doc_ids").toString().contains(docId2));

        assertNull(folderStore.get(folderId)); // 文件夹记录已删
        verify(qdrant).deleteByDoc(docId1); // 向量逐文档删
        verify(qdrant).deleteByDoc(docId2);
        assertFalse(Files.exists(tempDir.resolve("kb").resolve(folderId))); // 整个目录已清
        assertEquals(0, folderStore.countDocs(folderId));
    }

    @Test
    void 删除父文件夹_子文件夹文档的物理目录一并清掉() throws Exception {
        // 父 + 子两层，各挂一个文档：落盘路径按文档所属 folderId 分目录
        String root = createFolder("父层");
        String sub = mapper.readTree(mvc.perform(post("/api/kb/folders")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"子层\",\"parentId\":\"" + root + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("folder_id").asText();
        String rootDocId = uploadOne(root, "p.txt", "父层文档");
        String subDocId = uploadOne(sub, "c.txt", "子层文档");
        Path rootDocDir = tempDir.resolve("kb").resolve(root).resolve(rootDocId);
        Path subDocDir = tempDir.resolve("kb").resolve(sub).resolve(subDocId);
        assertTrue(Files.exists(rootDocDir) && Files.exists(subDocDir));

        String body = mvc.perform(delete("/api/kb/folders/" + root))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode result = mapper.readTree(body);
        assertEquals(2, result.get("deleted_doc_ids").size());
        assertTrue(result.get("cleanup_failed_doc_ids").isEmpty());
        assertNull(folderStore.get(root));
        assertNull(folderStore.get(sub));
        // 两层文档的物理目录都消失（子文件夹文档不残留）
        assertFalse(Files.exists(rootDocDir));
        assertFalse(Files.exists(subDocDir));
        verify(qdrant).deleteByDoc(rootDocId);
        verify(qdrant).deleteByDoc(subDocId);
    }

    @Test
    void 级联清理失败仍返回成功并留cleanup_failed标记() throws Exception {
        String folderId = createFolder("清理失败组");
        String docId1 = uploadOne(folderId, "f1.txt", "内容一");
        String docId2 = uploadOne(folderId, "f2.txt", "内容二");
        // 模拟 qdrant 对其中一个文档删向量失败（store 已删成功，外围尽力而为）
        doThrow(new RuntimeException("qdrant 不可用")).when(qdrant).deleteByDoc(docId1);

        String body = mvc.perform(delete("/api/kb/folders/" + folderId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode result = mapper.readTree(body);
        assertEquals(2, result.get("deleted_doc_ids").size()); // 删除结果不被掩盖
        assertEquals(1, result.get("cleanup_failed_doc_ids").size());
        assertEquals(docId1, result.get("cleanup_failed_doc_ids").get(0).asText());
        // 记录均已删（不回滚），失败仅留痕
        assertNull(docStore.get(docId1));
        assertNull(docStore.get(docId2));
    }

    @Test
    void 替换新文档落盘失败_旧文档完好() throws Exception {
        String folderId = createFolder("替换失败组");
        String oldDocId = uploadOne(folderId, "x.txt", "旧内容");
        Path oldDir = tempDir.resolve("kb").resolve(folderId).resolve(oldDocId);
        assertTrue(Files.exists(oldDir));

        // 构造「建记录成功后写文件 IO 失败」的文件：真实覆盖先写新后删旧的替换顺序
        // （MockMultipartFile.transferTo 未声明受检异常，用运行时异常模拟写盘故障，控制器兜底收敛为 io_error）
        MockMultipartFile failing = new MockMultipartFile("files", "x.txt",
                "application/octet-stream", "新内容".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void transferTo(java.io.File dest) {
                throw new IllegalStateException("模拟写盘失败");
            }
        };

        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(failing)
                .param("replaceSameName", "true"));

        // io_error 不触发整体 400，逐文件结果可见
        JsonNode results = mapper.readTree(body);
        assertTrue(results.get(0).get("rejected").asBoolean());
        assertTrue(results.get(0).get("io_error").asBoolean());
        // 新文档半成品已回收
        assertNull(results.get(0).get("doc_id"));
        assertEquals(1, docStore.listByFolder(folderId).size());
        // 旧文档完好：记录、version、物理文件都在，向量未动
        assertEquals(oldDocId, docStore.get(oldDocId).get("docId").toString());
        assertEquals(1, ((Number) docStore.get(oldDocId).get("version")).intValue());
        assertTrue(Files.exists(oldDir.resolve("x.txt")));
        verify(qdrant, never()).deleteByDoc(anyString());
    }

    @Test
    void 批次中单文件处理失败_其余照常入库且逐文件结果完整() throws Exception {
        String folderId = createFolder("写失败组");
        // Windows 非法文件名字符（: ?）→ 写盘抛 InvalidPathException，模拟单文件落盘故障
        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file("ok1.txt", "内容一"))
                .file(file("bad:?.txt", "坏名字"))
                .file(file("ok2.txt", "内容二")));

        JsonNode results = mapper.readTree(body);
        assertEquals(3, results.size()); // 逐文件结果完整，批次不中断
        assertTrue(results.get(0).has("doc_id"));
        assertTrue(results.get(1).get("rejected").asBoolean());
        assertTrue(results.get(1).get("io_error").asBoolean());
        assertEquals("bad:?.txt", results.get(1).get("file_name").asText());
        assertTrue(results.get(2).has("doc_id"));
        assertEquals(2, docStore.listByFolder(folderId).size());
        // 坏名字文件不产生半成品记录
        for (Map<String, Object> doc : docStore.listByFolder(folderId)) {
            assertFalse(doc.get("fileName").toString().contains("bad"));
        }
        verify(parseHandler, times(2)).submit(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void retry复位状态并重新入队解析任务() throws Exception {
        String folderId = createFolder("重试组");
        String docId = uploadOne(folderId, "r.txt", "重试内容");
        // 模拟首轮解析失败
        docStore.markStatus(docId, KbDocumentStore.STATUS_FAILED, "解析失败：超时", 0);
        reset(parseHandler); // 清掉上传时的提交记录（必须放在 retry 请求之前，否则会把 retry 的调用也清掉）

        String body = mvc.perform(post("/api/kb/documents/" + docId + "/retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doc_id").value(docId))
                .andExpect(jsonPath("$.task_id").exists())
                .andExpect(jsonPath("$.parse_status").value("待解析"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        // 状态复位待解析，且重新入队（filePath 指向已落盘的原始文件）
        assertEquals("待解析", docStore.get(docId).get("parseStatus"));
        ArgumentCaptor<String> paths = ArgumentCaptor.forClass(String.class);
        verify(parseHandler, times(1)).submit(org.mockito.ArgumentMatchers.eq(docId),
                paths.capture(), org.mockito.ArgumentMatchers.eq("r.txt"), any(), anyString());
        assertTrue(paths.getValue().replace('\\', '/').endsWith("/r.txt"));

        // 已删除的文档不能重试
        docStore.delete(docId);
        mvc.perform(post("/api/kb/documents/" + docId + "/retry"))
                .andExpect(status().isBadRequest());
        assertTrue(mapper.readTree(body).has("task_id"));
    }

    // ========== 辅助 ==========

    /** 建文件夹并返回 folder_id */
    private String createFolder(String name) throws Exception {
        String body = mvc.perform(post("/api/kb/folders")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body).get("folder_id").asText();
    }

    /** 上传多文件（打桩解析任务），返回响应体 */
    private String upload(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder)
            throws Exception {
        return mvc.perform(builder)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 上传单文件并返回生成的 doc_id */
    private String uploadOne(String folderId, String fileName, String content) throws Exception {
        String body = upload(multipart("/api/kb/folders/" + folderId + "/documents")
                .file(file(fileName, content)));
        return mapper.readTree(body).get(0).get("doc_id").asText();
    }

    /** 构造 multipart 文件部件（统一挂到 files 字段） */
    private static MockMultipartFile file(String name, String content) {
        return new MockMultipartFile("files", name, "application/octet-stream",
                content.getBytes(StandardCharsets.UTF_8));
    }

    /** 重复字符串（构造超限大文件用） */
    private static String repeat(String s, int times) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < times; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    /** 递归删除目录（兜底清理用） */
    private static void deleteRecursively(Path dir) {
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (java.io.IOException ignored) {
            // 兜底清理失败不影响用例
        }
    }
}
