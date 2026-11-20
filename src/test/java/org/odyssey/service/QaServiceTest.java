package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.Environment;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.InsightStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工单问答服务测试（spec-phase2 §4.2）：真实 SQLite + 假 AI 网关，
 * 覆盖检索命中（工单号/客户名/别名/产品线/关键词）、refs 落库、
 * 无命中约束、多轮上下文、AI 异常兜底、会话标题生成。
 */
class QaServiceTest {

    private static final String USER = "tester";

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private ChatStore chatStore;
    private UserConfigStore userConfigStore;
    private FakeAi ai;

    /** 捕获提示词的假 AI 网关 */
    private static class FakeAi extends AiGatewayClient {
        final List<String> systems = new java.util.ArrayList<>();
        final List<String> prompts = new java.util.ArrayList<>();
        RuntimeException fail = null;

        FakeAi(UserConfigStore configStore) {
            super(configStore);
        }

        @Override
        public String chat(String user, String system, String userText,
                           List<AiImage> images, int maxTokens) {
            if (fail != null) {
                throw fail;
            }
            systems.add(system);
            prompts.add(userText);
            return "fake-回答";
        }
    }

    private QaService newService() {
        ai = new FakeAi(userConfigStore);
        return new QaService(chatStore, new TicketStore(jdbc),
                new EnvironmentStore(tempDir.resolve("envs")), new InsightStore(jdbc),
                ai, userConfigStore,
                new TicketImageStore(tempDir, new OnesClient()), new OnesClient());
    }

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        chatStore = new ChatStore(jdbc);
        userConfigStore = new UserConfigStore(tempDir);
    }

    /** 插入一张测试工单（含可选评论） */
    private void insertTicket(String uuid, int number, String name, String desc,
                              String customer, String product, String comment) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES (?, ?, ?, ?, 'done', '已解决', '中', 'c-uuid', ?,"
                        + " 1, 1, 1)", uuid, number, name, desc, customer);
        if (product != null) {
            jdbc.update("INSERT INTO ticket_product(ticket_uuid, product_uuid, product_name)"
                    + " VALUES (?, 'p-uuid', ?)", uuid, product);
        }
        if (comment != null) {
            jdbc.update("INSERT INTO ticket_comment(uuid, ticket_uuid, from_uuid, from_name,"
                    + " send_time, text) VALUES ('cmt-" + uuid + "', ?, 'u1', '张三', 1000, ?)",
                    uuid, comment);
        }
    }

    // ---- 检索命中 ----

    @Test
    void 工单号命中_工单评论经验流转进语料_refs落库() {
        insertTicket("t1", 380933, "打印格式错位", "打印出的标签整体右移2毫米",
                "张三公司", "QMS", "已让现场重装驱动，恢复正常");
        jdbc.update("INSERT INTO ticket_history(ticket_uuid, send_time, operator_uuid,"
                        + " field_name, old_value, new_value) VALUES ('t1', 2000, 'u1', '状态',"
                        + " '处理中', '已解决')");
        jdbc.update("INSERT INTO insight(ticket_uuid, customer_name, product_name,"
                        + " content_md, model, status, created_at) VALUES ('t1', '张三公司',"
                        + " 'QMS', '经验：先检查驱动版本再重装', 'm', 'done', 1)");

        QaService service = newService();
        long sessionId = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, sessionId, "#380933 是什么问题？");

        String prompt = ai.prompts.get(0);
        assertTrue(prompt.contains("打印格式错位"), "语料应含工单标题");
        assertTrue(prompt.contains("重装驱动"), "语料应含评论");
        assertTrue(prompt.contains("先检查驱动版本"), "语料应含解决经验");
        assertTrue(prompt.contains("已解决"), "语料应含流转记录");

        assertEquals("assistant", answer.get("role"));
        assertEquals("fake-回答", answer.get("content_md"));
        assertEquals(Collections.singletonList("t1"), answer.get("refs"));

        // 落库：user + assistant 两条消息，refs_json 指向命中工单
        List<Map<String, Object>> messages = chatStore.messages(sessionId);
        assertEquals(2, messages.size());
        assertTrue(String.valueOf(messages.get(1).get("refs_json")).contains("t1"));
    }

    @Test
    void 客户名与别名命中() {
        insertTicket("t2", 380001, "导出报错", "导出 Excel 空白", "澳斯康", "MES", null);
        insertTicket("t3", 380002, "登录超时", "登录页面无响应", "李四公司", null, null);

        Environment env = new Environment();
        env.setName("澳斯康");
        env.setAlias(Arrays.asList("ASKCN"));
        new EnvironmentStore(tempDir.resolve("envs")).create(env);

        QaService service = newService();
        long s1 = chatStore.createSession(USER, null);
        service.ask(USER, s1, "澳斯康最近有什么工单？");
        assertTrue(String.valueOf(ai.prompts.get(0)).contains("导出报错"));

        // 别名同样命中
        long s2 = chatStore.createSession(USER, null);
        service.ask(USER, s2, "ASKCN 的登录问题多吗？");
        String prompt2 = ai.prompts.get(1);
        assertTrue(prompt2.contains("导出报错"), "别名应命中该客户的工单");
        assertTrue(!prompt2.contains("李四公司"), "别名不命中其他客户");
    }

    @Test
    void 产品线命中() {
        insertTicket("t4", 380003, "审批流卡住", "流程节点不流转", "王五公司", "BPM", null);
        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        service.ask(USER, s, "BPM 产品线最近有什么问题？");
        assertTrue(String.valueOf(ai.prompts.get(0)).contains("审批流卡住"));
    }

    // ---- 约束与兜底 ----

    @Test
    void 无命中_提示词含未找到约束_refs为空() {
        insertTicket("t5", 380004, "打印格式错位", "描述", "张三公司", null, null);
        QaService service = newService();
        long s = chatStore.createSession(USER, null);

        Map<String, Object> answer = service.ask(USER, s, "今天中午食堂吃什么？");

        assertTrue(ai.systems.get(0).contains("未找到"), "系统提示词应含无命中的回答约束");
        assertTrue(String.valueOf(ai.prompts.get(0)).contains("未检索到相关工单"),
                "语料应说明没有检索到相关工单");
        assertTrue(((List<?>) answer.get("refs")).isEmpty(), "无命中时 refs 为空");
        assertEquals("fake-回答", answer.get("content_md"));
    }

    @Test
    void 多轮对话_历史消息进上下文() {
        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        service.ask(USER, s, "380933 是什么问题？");
        service.ask(USER, s, "上面这个工单的客户是谁？");

        String prompt2 = ai.prompts.get(1);
        assertTrue(prompt2.contains("380933 是什么问题？"), "第二轮应带入第一轮提问");
        assertTrue(prompt2.contains("fake-回答"), "第二轮应带入第一轮回答");
    }

    @Test
    void AI异常时落失败回答_不抛出() {
        QaService service = newService();
        ai.fail = new RuntimeException("网关超时");
        long s = chatStore.createSession(USER, null);

        Map<String, Object> answer = service.ask(USER, s, "随便问问");

        assertEquals("assistant", answer.get("role"));
        assertTrue(String.valueOf(answer.get("content_md")).contains("失败"),
                "AI 异常应转为失败文案落库");
        List<Map<String, Object>> messages = chatStore.messages(s);
        assertEquals(2, messages.size(), "user 与失败 assistant 消息都应持久化");
    }

    @Test
    void 首条消息生成会话标题() {
        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        service.ask(USER, s, "张三公司的打印工单最近的情况到底是怎么样的一种状态呢，请帮我详细分析一下");

        String title = String.valueOf(chatStore.findSession(s).get("title"));
        assertTrue(title.contains("张三公司"), "标题取自首条提问");
        assertTrue(title.length() <= 31, "标题截断到 30 字");
    }
}
