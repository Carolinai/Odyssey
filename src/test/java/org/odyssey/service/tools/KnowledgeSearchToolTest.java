package org.odyssey.service.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.store.SupportKnowledgeStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 问答知识检索工具测试（智能支持 m2 补漏）：
 * - 空命中返回「未找到相关问答知识」
 * - 插入 knowledge 后 keyword 命中：输出含【知识】标题、正文与来源标识
 * - sessionId 过滤：排除本会话自己沉淀的条目（防循环自证）
 * - 非 String 入参防抖：keyword 传数字/缺参不抛异常
 * 全量上下文加载（@SpringBootTest），由 TicketSchemaInitializer 在启动阶段建表。
 */
@SpringBootTest
class KnowledgeSearchToolTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private KnowledgeSearchTool tool;

    @Autowired
    private SupportKnowledgeStore knowledgeStore;

    /** 组工具入参（Java 8 无 Map.of） */
    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void 空命中返回未找到文案() {
        // 独特关键词，确保不与本类其他用例插入的条目串扰
        String out = tool.execute("tester", null, 0L,
                args("keyword", "绝无仅有关键词qwerty"));
        assertTrue(out.contains("未找到相关问答知识"), "空命中应返回未找到文案，实际：" + out);
    }

    @Test
    void keyword命中含标题正文与来源标识() {
        long manualId = knowledgeStore.create(null, "堆内存不足排查手册",
                "服务 OOM 时先取堆转储，再用 MAT 分析大对象，调大 -Xmx 后重启恢复。",
                "manual", "tester");
        assertTrue(manualId > 0);

        String out = tool.execute("tester", null, 0L, args("keyword", "堆内存"));
        assertTrue(out.contains("【知识】堆内存不足排查手册"), "命中应含【知识】标题，实际：" + out);
        assertTrue(out.contains("MAT 分析大对象"), "命中应含正文片段");
        assertTrue(out.contains("手动录入"), "manual 来源应标识手动录入");

        // 会话沉淀条目：来源标识为「来自历史会话」
        knowledgeStore.create(101L, "部署卡住排查", "部署卡住先查 Jenkins agent 掉线。",
                "session", "tester");
        String out2 = tool.execute("tester", null, 0L, args("keyword", "Jenkins agent"));
        assertTrue(out2.contains("【知识】部署卡住排查"), "session 条目应命中");
        assertTrue(out2.contains("来自历史会话"), "session 来源应标识来自历史会话");
    }

    @Test
    void sessionId过滤排除本会话条目() {
        // 两个会话各沉淀一条含相同关键词的知识
        knowledgeStore.create(201L, "本会话知识", "专线抖动的本会话结论：换光模块。",
                "session", "tester");
        knowledgeStore.create(202L, "历史会话知识", "专线抖动的历史结论：查运营商链路。",
                "session", "tester");

        // 不传 sessionId 且注入会话 id=0（无会话上下文，兜底不生效）：两条都命中
        String all = tool.execute("tester", null, 0L, args("keyword", "专线抖动"));
        assertTrue(all.contains("本会话知识"), "无会话上下文时不应排除任何条目");
        assertTrue(all.contains("历史会话知识"));

        // 不传 sessionId：兜底用 execute 注入的当前会话 id 排除（终审 I-1 守卫始终生效）
        String fallback = tool.execute("tester", null, 201L, args("keyword", "专线抖动"));
        assertFalse(fallback.contains("本会话知识"), "未传 sessionId 应按注入会话 id 兜底排除，实际：" + fallback);
        assertTrue(fallback.contains("历史会话知识"), "其他会话条目应保留");

        // 传 sessionId=201：排除本会话刚沉淀的条目，只留历史会话的
        String filtered = tool.execute("tester", null, 201L,
                args("keyword", "专线抖动", "sessionId", 201));
        assertFalse(filtered.contains("本会话知识"), "应排除本会话条目，实际：" + filtered);
        assertTrue(filtered.contains("历史会话知识"), "其他会话条目应保留");

        // 本会话条目被排除后无其他命中 → 未找到文案
        knowledgeStore.create(301L, "孤本知识", "唯一命中这条的结论。", "session", "tester");
        String none = tool.execute("tester", null, 301L,
                args("keyword", "唯一命中这条的结论", "sessionId", 301));
        assertTrue(none.contains("未找到相关问答知识"), "全部被排除后应返回未找到文案，实际：" + none);
    }

    @Test
    void 非字符串入参防抖() {
        // keyword 传数字：String.valueOf 转字符串检索，不抛异常（大概率未命中）
        String numeric = tool.execute("tester", null, 0L, args("keyword", 12345));
        assertTrue(numeric.contains("未找到相关问答知识") || !numeric.contains("工具执行失败"),
                "数字入参不应抛异常，实际：" + numeric);

        // keyword 缺参 → 参数错误文案，不抛异常
        String missing = tool.execute("tester", null, 0L, args());
        assertTrue(missing.contains("参数错误"), "缺 keyword 应返回参数错误文案，实际：" + missing);

        // sessionId 传字符串/非法值：不抛异常，照常执行
        String sidStr = tool.execute("tester", null, 0L,
                args("keyword", "部署卡住", "sessionId", "101"));
        assertFalse(sidStr.contains("工具执行失败"), "字符串 sessionId 不应报错，实际：" + sidStr);
        String sidBad = tool.execute("tester", null, 0L,
                args("keyword", "部署卡住", "sessionId", "abc"));
        assertFalse(sidBad.contains("工具执行失败"), "非法 sessionId 不应报错，实际：" + sidBad);
    }
}
