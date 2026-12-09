package org.odyssey.service.tools;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.service.SupportAttachmentService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 附件读取工具测试（spec-smart-support-m1 Task 10）：
 * - list：返回 3 个附件文件与开头预览
 * - search：命中 ≤50 条且每条为「行号:行文本」格式
 * - read：50 万行大文件 startLine=499900 只读切片且含续读提示
 * - op=read 无 path：返回参数错误
 * 全量上下文加载（@SpringBootTest），数据目录用 @TempDir 隔离；
 * 测试文件按存储布局直接写入 {data-dir}/data/support/{sessionId}/（与 SupportAttachmentService 布局一致）。
 */
@SpringBootTest
class AttachmentToolTest {

    /** 测试用支持会话 id */
    private static final long SESSION_ID = 42L;
    /** 大文件总行数（50 万行） */
    private static final int BIG_LINES = 500_000;

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private AttachmentTool attachmentTool;

    @BeforeAll
    static void createAttachments() throws Exception {
        // 会话附件根目录：{data-dir}/data/support/{sessionId}（与 Service 存储布局一致）
        Path sessionDir = tempDir.resolve("data").resolve("support")
                .resolve(String.valueOf(SESSION_ID));
        Files.createDirectories(sessionDir);

        // 文件 1：小文本
        writeFile(sessionDir.resolve("small.txt"),
                "hello odyssey\nsecond line\n");
        // 文件 2：markdown
        writeFile(sessionDir.resolve("notes.md"),
                "# 排查笔记\nERROR 只出现在偶数行附近\n");

        // 文件 3：50 万行大日志（程序化生成，逐行写不占内存）
        Path big = sessionDir.resolve("big.log");
        try (BufferedWriter w = Files.newBufferedWriter(big, StandardCharsets.UTF_8)) {
            for (int i = 1; i <= BIG_LINES; i++) {
                // 固定在 3 个已知行埋入关键词 NEEDLE，便于断言命中数
                String line = (i == 100_000 || i == 250_000 || i == 400_000)
                        ? "log line " + i + " NEEDLE" : "log line " + i;
                w.write(line);
                w.write('\n');
            }
        }
    }

    /** 组工具入参（Java 8 无 Map.of） */
    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static void writeFile(Path path, String content) throws Exception {
        try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            w.write(content);
        }
    }

    @Test
    void list返回三个文件与预览() {
        String out = attachmentTool.execute("tester", null, SESSION_ID, args("op", "list"));
        assertTrue(out.contains("small.txt"), "应列出 small.txt，实际：" + out);
        assertTrue(out.contains("notes.md"), "应列出 notes.md，实际：" + out);
        assertTrue(out.contains("big.log"), "应列出 big.log，实际：" + out);
        assertTrue(out.contains("hello odyssey"), "应含 small.txt 开头预览，实际：" + out);
        assertTrue(out.contains("排查笔记"), "应含 notes.md 开头预览，实际：" + out);
        assertTrue(out.contains("字节"), "应含文件大小，实际：" + out);
    }

    @Test
    void search命中不超过50条且格式为行号冒号文本() {
        String out = attachmentTool.execute("tester", null, SESSION_ID,
                args("op", "search", "path", "big.log", "keyword", "NEEDLE"));
        String[] lines = out.split("\n");
        // 大文件里只埋了 3 处 NEEDLE，命中应为 3 条且 ≤50
        assertEquals(3, lines.length, "命中条数应为 3，实际输出：" + out);
        assertTrue(lines.length <= 50, "命中不应超过 50 条");
        // 每条均为「行号:行文本」
        for (String line : lines) {
            assertTrue(line.matches("\\d+:.*"), "应为 行号:文本 格式，实际：" + line);
        }
        assertTrue(out.contains("100000:log line 100000 NEEDLE"), "应命中第 100000 行，实际：" + out);
        assertTrue(out.contains("400000:log line 400000 NEEDLE"), "应命中第 400000 行，实际：" + out);

        // 未命中时给出明确文案
        String miss = attachmentTool.execute("tester", null, SESSION_ID,
                args("op", "search", "path", "big.log", "keyword", "不存在的词"));
        assertTrue(miss.contains("未命中"), "未命中应有提示，实际：" + miss);
    }

    @Test
    void search缺keyword返回参数提示() {
        String out = attachmentTool.execute("tester", null, SESSION_ID,
                args("op", "search", "path", "big.log"));
        assertTrue(out.contains("参数错误"), "缺 keyword 应返回参数提示，实际：" + out);
        assertTrue(out.contains("keyword"), "提示应提到 keyword，实际：" + out);
    }

    @Test
    void read大文件从499900行只读切片并含续读提示() {
        String out = attachmentTool.execute("tester", null, SESSION_ID,
                args("op", "read", "path", "big.log", "startLine", 499900, "maxLines", 2000));
        // 从 499900 行读起（文件共 500000 行，切片只含 101 行）
        assertTrue(out.contains("499900: log line 499900"), "应含起始行，实际：" + out);
        assertTrue(out.contains("500000: log line 500000"), "应含末行，实际：" + out);
        // 不应读到 499900 之前的行
        assertTrue(!out.contains("499899: "), "不应含切片之前的行，实际：" + out);
        // 末尾续读提示
        assertTrue(out.contains("已读到第 500000 行"), "应含已读行数提示，实际：" + out);
        assertTrue(out.contains("续读传 startLine=500001"), "应含续读 startLine 提示，实际：" + out);
    }

    @Test
    void opRead缺path返回参数错误() {
        String out = attachmentTool.execute("tester", null, SESSION_ID, args("op", "read"));
        assertTrue(out.contains("参数错误"), "缺 path 应返回参数错误，实际：" + out);
        assertTrue(out.contains("path"), "提示应提到 path，实际：" + out);
    }

    @Test
    void op缺失或非法返回参数提示() {
        String noOp = attachmentTool.execute("tester", null, SESSION_ID, args());
        assertTrue(noOp.contains("参数错误"), "缺 op 应返回参数提示，实际：" + noOp);

        String badOp = attachmentTool.execute("tester", null, SESSION_ID, args("op", "delete"));
        assertTrue(badOp.contains("参数错误"), "非法 op 应返回参数提示，实际：" + badOp);
    }
}
