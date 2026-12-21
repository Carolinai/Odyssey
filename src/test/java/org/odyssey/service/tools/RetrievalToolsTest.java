package org.odyssey.service.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.odyssey.store.InsightStore;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索工具测试（spec-smart-support-m1 Task 6）：
 * - search_tickets 空库返回「未检索到相关工单」
 * - 插入工单后按工单号命中，输出含 #工单号 与解决经验
 * - 插入工单后关键词兜底命中（描述精确包含问题全文）
 * - search_insights 空库返回「未找到相关解决经验」；插数据后按关键词/客户命中
 * 全量上下文加载（@SpringBootTest），由 TicketSchemaInitializer 在启动阶段建表迁移。
 */
@SpringBootTest
class RetrievalToolsTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private TicketSearchTool ticketTool;

    @Autowired
    private InsightSearchTool insightTool;

    @Autowired
    private InsightStore insightStore;

    @Autowired
    private JdbcTemplate jdbc;

    /** 组工具入参（Java 8 无 Map.of） */
    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /** 直接 JDBC 插入一张最小工单 */
    private void insertTicket(String uuid, int number, String name,
                              String description, String statusName) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text,"
                        + " status_category, status_name, customer_name, create_time, synced_at)"
                        + " VALUES (?, ?, ?, ?, 'done', ?, ?, ?, ?)",
                uuid, number, name, description, statusName, "星河银行", System.currentTimeMillis(),
                System.currentTimeMillis());
    }

    @Test
    void searchTickets空库返回未检索到相关工单() {
        String out = ticketTool.execute("tester", null, 0L,
                args("query", "VPN 连接频繁断开如何排查"));
        assertTrue(out.contains("未检索到相关工单"), "空库应返回未命中文案，实际：" + out);
    }

    @Test
    void searchTickets按工单号命中且输出含井号与经验() {
        insertTicket("uuid-t1", 380123, "登录页验证码不显示",
                "用户反馈登录页验证码图片无法加载，刷新无效。", "已解决");
        insightStore.upsert("uuid-t1", "星河银行", "vp_gate",
                "根因是验证码服务容器 OOM，重启并调大内存限制后恢复。", "test-model");

        String out = ticketTool.execute("tester", null, 0L,
                args("query", "#380123 验证码不显示怎么办"));
        assertTrue(out.contains("#380123"), "命中工单应带 #号，实际：" + out);
        assertTrue(out.contains("登录页验证码不显示"), "应含工单标题");
        assertTrue(out.contains("验证码服务容器 OOM"), "应含解决经验正文");
    }

    @Test
    void searchTickets关键词兜底命中描述() {
        // 关键词兜底：分词 AND 匹配描述（本用例单词，等价于 LIKE %query%）
        insertTicket("uuid-t2", 380234, "采集数据缺失",
                "故障现象：采集代理连接超时，重试三次后恢复上传。", "已解决");

        String out = ticketTool.execute("tester", null, 0L,
                args("query", "采集代理连接超时"));
        assertTrue(out.contains("#380234"), "关键词兜底应命中工单，实际：" + out);
        // AI 传 JSON 时 query 可能不是字符串：String.valueOf 取值也应正常工作
        Map<String, Object> numArgs = args("query", 380234);
        String numOut = ticketTool.execute("tester", null, 0L, numArgs);
        assertTrue(numOut.contains("#380234"), "非 String 入参（数字工单号）也应命中，实际：" + numOut);
    }

    @Test
    void searchTickets缺参返回参数错误() {
        String out = ticketTool.execute("tester", null, 0L, args());
        assertTrue(out.contains("query 不能为空"), "缺 query 应返回参数提示，实际：" + out);
    }

    @Test
    void searchInsights空库返回未找到相关解决经验() {
        String out = insightTool.execute("tester", null, 0L,
                args("keyword", "通知推送失败"));
        assertTrue(out.contains("未找到相关解决经验"), "空库应返回未命中文案，实际：" + out);
    }

    @Test
    void searchInsights关键词与客户过滤命中() {
        insertTicket("uuid-t3", 380345, "Nginx 网关超时",
                "网关 504 超时，上游服务响应慢。", "已解决");
        insightStore.upsert("uuid-t3", "星河银行", "vp_gate",
                "检查 Nginx upstream 超时配置，将 proxy_read_timeout 调大到 120s 后恢复。", "test-model");

        // 关键词命中经验正文，输出源工单号与正文
        String out = insightTool.execute("tester", null, 0L,
                args("keyword", "proxy_read_timeout"));
        assertTrue(out.contains("#380345"), "应含源工单号，实际：" + out);
        assertTrue(out.contains("proxy_read_timeout 调大到"), "应含经验正文");

        // 客户过滤：匹配客户能命中，不匹配客户则无结果
        String withCustomer = insightTool.execute("tester", null, 0L,
                args("keyword", "proxy_read_timeout", "customer", "星河银行"));
        assertTrue(withCustomer.contains("#380345"), "客户匹配应命中");
        String noCustomer = insightTool.execute("tester", null, 0L,
                args("keyword", "proxy_read_timeout", "customer", "不存在客户"));
        assertFalse(noCustomer.contains("#380345"), "客户不匹配不应命中");
    }
}
