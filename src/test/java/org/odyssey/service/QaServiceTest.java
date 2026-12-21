package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.Environment;
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.GlobalConfigStore;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    private GlobalConfigStore globalConfigStore;
    private FakeAi ai;

    /** 捕获提示词的假 AI 网关 */
    private static class FakeAi extends AiGatewayClient {
        final List<String> systems = new java.util.ArrayList<>();
        final List<String> prompts = new java.util.ArrayList<>();
        final List<List<String>> embedInputs = new java.util.ArrayList<>();
        /** embedBatch 的固定应答（按请求顺序消费） */
        final java.util.Deque<float[]> embedReplies = new java.util.ArrayDeque<>();
        /** 捕获每次调用传入的 extraBody（摘要模型覆盖用） */
        final List<Map<String, Object>> extraBodies = new java.util.ArrayList<>();
        RuntimeException fail = null;
        RuntimeException embedFail = null;
        /** 置为空串/空白时 chat 返回空正文（模拟思考失控） */
        boolean emptyAnswer = false;

        FakeAi(GlobalConfigStore globalConfigStore) {
            super(globalConfigStore);
        }

        @Override
        public String chat(String user, String system, String userText,
                           List<AiImage> images, int maxTokens, Map<String, Object> extraBody) {
            if (fail != null) {
                throw fail;
            }
            systems.add(system);
            prompts.add(userText);
            extraBodies.add(extraBody);
            return emptyAnswer ? "  " : "fake-回答";
        }

        @Override
        public float[][] embedBatch(String user, List<String> texts) {
            if (embedFail != null) {
                throw embedFail;
            }
            embedInputs.add(texts);
            float[] reply = embedReplies.poll();
            if (reply == null) {
                throw new IllegalStateException("测试未准备嵌入应答");
            }
            return new float[][]{reply};
        }
    }

    private QaService newService() {
        ai = new FakeAi(globalConfigStore);
        return new QaService(chatStore, new TicketStore(jdbc),
                new EnvironmentStore(tempDir.resolve("envs")), new InsightStore(jdbc),
                ai, userConfigStore,
                new TicketImageStore(tempDir, new OnesClient()), new OnesClient(),
                new org.odyssey.store.EmbeddingStore(jdbc));
    }

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        chatStore = new ChatStore(jdbc);
        userConfigStore = new UserConfigStore(tempDir);
        globalConfigStore = new GlobalConfigStore(tempDir);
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

    // ---- 评论人信号 + 语义/关键词合并（用户实测反馈：#387074 关键信息只在评论里） ----

    /** 插入吴志林的评论到指定工单（评论人信号测试数据） */
    private void insertWzlComment(String ticketUuid) {
        jdbc.update("INSERT INTO ticket_comment(uuid, ticket_uuid, from_uuid, from_name,"
                        + " send_time, text) VALUES (?, ?, 'u-wzl', '吴志林', 1000, ?)",
                "cmt-wzl-" + ticketUuid, ticketUuid,
                "写入的所有者不匹配不是usercode是account导入写入的部门也不对，最终数据没权限查询；[image]");
    }

    /** 目标工单 A：描述不含「权限」「迁移」，关键信息只在吴志林的评论里 */
    private void insertTicketA() {
        insertTicket("ta", 387074, "导入后功能异常", "导入完成后部分功能异常", "赛孚士", "TMS", null);
        insertWzlComment("ta");
    }

    /** 干扰工单 B：描述含「权限」，评论 by 别人（李四） */
    private void insertTicketB() {
        insertTicket("tb", 387075, "权限配置异常", "用户权限配置有误导致查询失败", "另一客户", null, null);
        jdbc.update("INSERT INTO ticket_comment(uuid, ticket_uuid, from_uuid, from_name,"
                        + " send_time, text) VALUES ('cmt-b', 'tb', 'u-other', '李四', 1000,"
                        + " '权限已重新配置')");
    }

    /** 用例①：问题含评论人姓名 → 评论人信号命中该人评论过的工单 A */
    @Test
    void 评论人信号命中其评论过的工单() {
        insertTicketA();
        insertTicketB();
        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, s, "吴志林评论过的数据迁移导致用户权限的工单");

        assertTrue(String.valueOf(ai.prompts.get(0)).contains("所有者不匹配"),
                "评论人信号应命中吴志林评论过的工单 A（语料含评论正文）");
        assertTrue(((List<?>) answer.get("refs")).contains("ta"), "refs 应含工单 A");
        assertFalse(((List<?>) answer.get("refs")).contains("tb"),
                "干扰工单 B（评论人不是吴志林）不应命中");
    }

    /** 用例②：关键词兜底空格分词 AND——两词分别命中 A 评论的不同位置 */
    @Test
    void 关键词分词兜底命中评论内容() {
        insertTicketA();
        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, s, "导入 所有者不匹配");

        assertTrue(((List<?>) answer.get("refs")).contains("ta"),
                "关键词分词 AND（导入 + 所有者不匹配）应命中评论含两词的工单 A");
    }

    /** 用例③：语义命中干扰工单 B 后不再提前 return——关键词命中的 A 合并进 hits 不被挤掉 */
    @Test
    void 语义命中不挤掉关键词与评论人结果_合并去重() {
        insertTicketA();
        insertTicketB();
        QaService service = newService();
        // 语义把干扰工单 B 带进候选（B 向量与问题向量同向，余弦 ≈ 1 ≥ 阈值）
        //（ai 由 newService() 装配，stubbing 必须在其之后）
        embedTicket("tb", new float[]{1, 0});
        ai.embedReplies.add(new float[]{0.9f, 0.1f});

        long s = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, s, "吴志林评论过的 导入 所有者不匹配");

        List<?> refs = (List<?>) answer.get("refs");
        assertTrue(refs.contains("tb"), "语义命中的干扰工单 B 仍在候选（合并去重）");
        assertTrue(refs.contains("ta"), "评论人与关键词命中的目标工单 A 不被语义挤掉");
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

    // ---- 语义检索（issue 27） ----

    /** 给工单落一条向量（模拟已完成语义索引） */
    private void embedTicket(String uuid, float[] vector) {
        new org.odyssey.store.EmbeddingStore(jdbc)
                .upsert(uuid, AiGatewayClient.EMBEDDING_MODEL, vector);
    }

    @Test
    void 语义命中_措辞不同也能检索到() {
        insertTicket("t9", 380500, "飞书收不到系统推送的通知",
                "用户反馈飞书应用的消息提醒一直不来，重新登录后恢复", "张三公司", null, null);

        QaService service = newService();
        // 工单向量 [1,0]，问题向量 [0.9,0.1] → 余弦 ≈ 0.993 ≥ 阈值
        embedTicket("t9", new float[]{1, 0});
        ai.embedReplies.add(new float[]{0.9f, 0.1f});
        long s = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, s, "为什么消息提醒一直不来");

        // 问题不含工单号/客户/产品线/状态等词面信号，仅语义命中
        assertEquals(Collections.singletonList("t9"), answer.get("refs"));
        assertTrue(String.valueOf(ai.prompts.get(0)).contains("飞书收不到系统推送的通知"),
                "语料应含语义命中的工单");
        assertEquals(1, ai.embedInputs.size(), "问题应被嵌入一次");
        assertTrue(ai.embedInputs.get(0).get(0).contains("消息提醒"), "嵌入输入应为问题文本");
    }

    @Test
    void 语义低于阈值_退关键词不误命中() {
        insertTicket("t10", 380501, "打印格式错位", "描述", "张三公司", null, null);

        QaService service = newService();
        embedTicket("t10", new float[]{1, 0});
        ai.embedReplies.add(new float[]{0, 1}); // 余弦 = 0，低于阈值
        long s = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, s, "今天天气怎么样呀");

        assertTrue(((List<?>) answer.get("refs")).isEmpty(),
                "相似度低于阈值应视为不相关，退关键词后仍无命中");
        assertEquals("fake-回答", answer.get("content_md"));
    }

    @Test
    void 嵌入网关失败_退关键词_提问不受影响() {
        insertTicket("t11", 380502, "打印格式错位", "描述", "张三公司", null, null);

        QaService service = newService();
        ai.embedFail = new RuntimeException("嵌入网关超时");
        long s = chatStore.createSession(USER, null);
        Map<String, Object> answer = service.ask(USER, s, "完全不相关的问题内容呀");

        assertEquals("fake-回答", answer.get("content_md"), "嵌入失败应降级而非让提问报错");
        assertTrue(((List<?>) answer.get("refs")).isEmpty(), "降级后关键词无命中，refs 为空");
    }

    @Test
    void 余弦相似度计算() {
        assertEquals(1.0, QaService.cosine(new float[]{1, 2, 3}, new float[]{1, 2, 3}), 1e-9);
        assertEquals(0.0, QaService.cosine(new float[]{1, 0}, new float[]{0, 1}), 1e-9);
        assertEquals(-1.0, QaService.cosine(new float[]{1, 0}, new float[]{1, 0, 0}), 1e-9,
                "维度不一致视为不相关");
        assertEquals(-1.0, QaService.cosine(new float[]{0, 0}, new float[]{1, 0}), 1e-9,
                "零向量视为不相关");
    }

    // ---- 思考失控防护（摘要模型覆盖 + 空正文守卫） ----

    @Test
    void 摘要模型覆盖透传到网关调用() {
        // 全局配置摘要模型后，生成调用应带上 model 覆盖（glm 思考失控的老问题）
        GlobalConfig cfg = globalConfigStore.get();
        cfg.setAiSummaryModel("doubao-seed-2.1-lite");
        globalConfigStore.save(cfg);

        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        service.ask(USER, s, "随便问问");

        assertEquals("doubao-seed-2.1-lite", ai.extraBodies.get(0).get("model"),
                "extraBody 应透传摘要模型覆盖");
    }

    @Test
    void 空正文时落守卫提示_不落空回答() {
        QaService service = newService();
        ai.emptyAnswer = true; // 模拟 glm 思考失控返回空正文
        long s = chatStore.createSession(USER, null);

        Map<String, Object> answer = service.ask(USER, s, "随便问问");

        String md = String.valueOf(answer.get("content_md"));
        assertTrue(md.contains("空正文") && md.contains("摘要模型"), "应落明确的守卫提示");
        List<Map<String, Object>> messages = chatStore.messages(s);
        assertTrue(String.valueOf(messages.get(1).get("content_md")).contains("空正文"),
                "持久化的 assistant 消息也应含守卫提示，不能是空正文");
    }

    @Test
    void 系统提示词约束语料截图非用户发送() {
        QaService service = newService();
        long s = chatStore.createSession(USER, null);
        service.ask(USER, s, "随便问问");

        assertTrue(ai.systems.get(0).contains("[image]") && ai.systems.get(0).contains("工单内的附件"),
                "系统提示词应说明 [image] 是工单附件、禁止说「您的截图」");
    }
}
