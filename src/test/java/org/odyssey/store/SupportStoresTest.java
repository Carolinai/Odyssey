package org.odyssey.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能支持存储层测试（spec-smart-support-m1 / m2 Task 1 / 优化轮 Task 1）：
 * - ChatStore kind 隔离（support 会话与 qa 会话互不可见）与 attachments_json 往返
 * - SupportAskStore insert/update/mark/get 往返
 * - SupportPlaybookStore upsert 幂等（同 scope 同 key 只有一行，内容为后值）
 * - 优化轮：chat_session 归属列（owner/group_id）读写、listSessions 单归属人语义、
 *   listByStatusFor 红点查询、存量归属/状态迁移映射（owner = claimed_by ?? created_by、
 *   escalated/claimed 统一归 forwarded）
 * - 三期转派追踪：session_forward_log 读写/参与人去重、listSessions 含转派链历史参与人
 * 全量上下文加载（@SpringBootTest），由 TicketSchemaInitializer 在启动阶段建表迁移。
 */
@SpringBootTest
class SupportStoresTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private ChatStore chatStore;

    @Autowired
    private SupportAskStore askStore;

    @Autowired
    private SupportPlaybookStore playbookStore;

    @Autowired
    private SupportKnowledgeStore knowledgeStore;

    @Autowired
    private TicketSchemaInitializer initializer;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void support会话与qa会话按kind隔离() {
        long supportId = chatStore.createSession("tester", "支持会话", "support");
        long qaId = chatStore.createSession("tester", "问答会话", "qa");

        List<Map<String, Object>> supportList = chatStore.listSessions("tester", "support");
        List<Map<String, Object>> qaList = chatStore.listSessions("tester", "qa");

        assertEquals(1, supportList.size(), "support 列表只含 support 会话");
        assertEquals(supportId, ((Number) supportList.get(0).get("id")).longValue());
        assertEquals(1, qaList.size(), "qa 列表只含 qa 会话");
        assertEquals(qaId, ((Number) qaList.get(0).get("id")).longValue());
        assertFalse(containsId(qaList, supportId), "support 会话不应出现在 qa 列表");
        assertFalse(containsId(supportList, qaId), "qa 会话不应出现在 support 列表");
    }

    /** 列表中是否包含指定会话 id */
    private boolean containsId(List<Map<String, Object>> sessions, long id) {
        for (Map<String, Object> s : sessions) {
            if (((Number) s.get("id")).longValue() == id) {
                return true;
            }
        }
        return false;
    }

    @Test
    void 五参insertMessage后messages取回attachments_json() {
        long s = chatStore.createSession("tester", "附件会话", "support");
        String attachments = "[{\"name\":\"报错截图.png\",\"storedName\":\"uuid-1\",\"size\":1024}]";
        chatStore.insertMessage(s, "user", "看下这个报错截图",
                Arrays.asList("t1"), attachments);
        chatStore.insertMessage(s, "assistant", "这是参数校验失败", null);

        List<Map<String, Object>> messages = chatStore.messages(s);
        assertEquals(2, messages.size());
        assertEquals(attachments, messages.get(0).get("attachments_json"), "附件 JSON 原样往返");
        assertNull(messages.get(1).get("attachments_json"), "无附件消息该列为 NULL");
    }

    @Test
    void supportAsk插入更新标记往返() {
        // 1) 插入 pending 行：answer 空、ok=0
        long sessionId = chatStore.createSession("tester", "ask 会话", "support");
        long id = askStore.insert(sessionId, "tester", "如何重启采集服务？");

        Map<String, Object> pending = askStore.get(id);
        assertNotNull(pending);
        assertEquals(sessionId, ((Number) pending.get("session_id")).longValue());
        assertEquals("tester", pending.get("user"));
        assertEquals("如何重启采集服务？", pending.get("question"));
        assertNull(pending.get("answer"), "pending 行 answer 为空");
        assertEquals(0, ((Number) pending.get("ok")).intValue(), "pending 行 ok=0");
        assertNull(pending.get("mark"));

        // 2) agent 循环结束回填
        String trace = "[{\"tool\":\"env_get\",\"elapsedMs\":12}]";
        askStore.update(id, "先停服务再执行 restart.sh", 2, trace, 3456L, true, "已按手册执行");
        Map<String, Object> done = askStore.get(id);
        assertEquals("先停服务再执行 restart.sh", done.get("answer"));
        assertEquals("2", String.valueOf(done.get("tool_calls")));
        assertEquals(trace, done.get("tool_trace_json"));
        assertEquals(3456L, ((Number) done.get("elapsed_ms")).longValue());
        assertEquals(1, ((Number) done.get("ok")).intValue());
        assertEquals("已按手册执行", done.get("note"));

        // 3) 用户标记
        askStore.mark(id, "resolved");
        assertEquals("resolved", askStore.get(id).get("mark"));

        // 4) bySession 只列本会话记录
        List<Map<String, Object>> rows = askStore.bySession(sessionId);
        assertEquals(1, rows.size());
        assertEquals(id, ((Number) rows.get(0).get("id")).longValue());
        assertTrue(askStore.bySession(-1).isEmpty(), "不存在会话无记录");

        // get 不存在的 id 返回 null
        assertNull(askStore.get(-1));

        // 5) 四参 insert 落本次实际使用的模型名（优化轮 Task 4）；三参重载（兼容既有调用方）model 为 NULL
        long withModel = askStore.insert(sessionId, "tester", "指定模型的提问", "deepseek-v4.1-flash");
        assertEquals("deepseek-v4.1-flash", askStore.get(withModel).get("model"));
        assertNull(askStore.get(id).get("model"), "三参重载插入的行 model 应为 NULL");
    }

    /** m3 统计看板地基：6 参 insert 落客户/产品线，updateUsage 回填用量统计，产品线子表逐行可查 */
    @Test
    void insert带客户产品线并回填用量统计() {
        long sid = chatStore.createSession("m3tester", "统计会话", "support");
        long askId = askStore.insert(sid, "m3tester", "金斯瑞环境登录失败", "glm-5.3-flash", "金斯瑞",
                Arrays.asList("workorder", "env"));
        askStore.updateUsage(askId, 7, 1, 5230L, 812L);

        Map<String, Object> row = askStore.get(askId);
        assertEquals("金斯瑞", row.get("customer"));
        assertEquals("glm-5.3-flash", row.get("model"));   // model 列 M2.1 已有，insert 落值即可
        assertEquals(7, ((Number) row.get("ai_rounds")).intValue());
        assertEquals(1, ((Number) row.get("ai_failed")).intValue());
        assertEquals(5230L, ((Number) row.get("input_tokens")).longValue());

        // 产品线子表逐行可查
        List<Map<String, Object>> ps = jdbc.queryForList(
                "SELECT product FROM support_ask_product WHERE ask_id = ? ORDER BY product", askId);
        assertEquals(Arrays.asList("env", "workorder"), 产品线列表(ps));
    }

    /** 从查询结果行取 product 列值组成列表 */
    private List<String> 产品线列表(List<Map<String, Object>> rows) {
        List<String> products = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            products.add((String) r.get("product"));
        }
        return products;
    }

    @Test
    void 并发insert返回id互不串号() throws Exception {
        long sessionId = chatStore.createSession("tester", "并发 ask 会话", "support");
        int n = 20;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Long>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> askStore.insert(sessionId, "tester", "并发提问" + idx)));
            }
            Set<Long> ids = new HashSet<>();
            for (int i = 0; i < n; i++) {
                long id = futures.get(i).get(10, TimeUnit.SECONDS);
                assertTrue(ids.add(id), "并发 insert 返回的 id 应互不相同，出现重复：" + id);
                // 每个返回 id 必须对应自己那行（question 对得上才证明没串号）
                Map<String, Object> row = askStore.get(id);
                assertNotNull(row, "返回的 id 应能查到行：" + id);
                assertEquals("并发提问" + i, row.get("question"), "id 不得串到别人的行：" + id);
            }
            assertEquals(n, ids.size());
        } finally {
            pool.shutdownNow();
        }
    }

    /** 优化轮：会话归属列默认值（创建即归属 owner=created_by）、setOwner/setGroupId 读写与工单号回填 */
    @Test
    void chatSession归属列_转派字段与工单号回填() {
        // 用独立用户，避免干扰既有用例对 tester 会话列表条数的断言
        long id = chatStore.createSession("m2tester", "归属会话", "support");

        // 新会话默认 open 且创建即归属；findSession 透出新列
        Map<String, Object> session = chatStore.findSession(id);
        assertEquals("open", session.get("status"), "新会话默认 open");
        assertEquals("m2tester", session.get("owner"), "创建即归属：owner = created_by");
        assertNull(session.get("group_id"));
        assertNull(session.get("ticket_number"));

        // 转派：owner 变更 + 记录项目组 id + 状态归 forwarded（流转校验在服务层，这里只验存储往返）
        chatStore.setOwner(id, "dev1");
        chatStore.setGroupId(id, 3L);
        chatStore.setStatus(id, "forwarded");
        session = chatStore.findSession(id);
        assertEquals("dev1", session.get("owner"), "转派后 owner 指向新归属人");
        // group_id 列为 TEXT，SQLite JDBC 以 String 返回：按实际类型断言，不做 (Number) 强转
        assertEquals("3", String.valueOf(session.get("group_id")), "组转派记录 group_id");
        assertEquals("forwarded", session.get("status"));

        // 个人转派清除组关联（group_id 置 NULL）
        chatStore.setGroupId(id, null);
        assertNull(chatStore.findSession(id).get("group_id"), "个人转派应清除 group_id");

        // 工单号回填
        chatStore.setTicketNumber(id, "380933");
        assertEquals("380933", chatStore.findSession(id).get("ticket_number"));
    }

    /** 优化轮：listSessions 语义改「owner=me 或 created_by=me」；listByStatusFor 红点查询（owner=me 且 forwarded） */
    @Test
    void listSessions单归属人语义与转派红点查询() {
        // 用独立用户组，避免干扰既有用例
        long ownId = chatStore.createSession("optowner", "本人归属会话", "support");
        long createdId = chatStore.createSession("optcreator", "本人创建已转派会话", "support");
        chatStore.setOwner(createdId, "optdev");
        chatStore.setStatus(createdId, "forwarded");

        // 归属人视角：owner=me 的会话可见，他人创建且已转出的不可见
        List<Map<String, Object>> ownerList = chatStore.listSessions("optowner", "support");
        assertTrue(containsId(ownerList, ownId), "owner=me 的会话应在列表中");
        assertFalse(containsId(ownerList, createdId), "他人创建且已转出的会话不在归属人列表");

        // 原提问人视角：created_by=me（即使已转派 owner=他人）的会话仍可见（只读）
        List<Map<String, Object>> creatorList = chatStore.listSessions("optcreator", "support");
        assertTrue(containsId(creatorList, createdId), "created_by=me 的会话应在列表中（原提问人只读可见）");
        assertFalse(containsId(creatorList, ownId), "归属人是他人的会话不在创建人列表（除非 resolved）");

        // 红点查询：owner=me 且 status='forwarded'
        List<Map<String, Object>> devPool = chatStore.listByStatusFor("optdev");
        assertTrue(containsId(devPool, createdId), "转派给 optdev 的会话应出现在红点查询");
        assertFalse(chatStore.listByStatusFor("optowner").stream()
                        .anyMatch(s -> ((Number) s.get("id")).longValue() == ownId),
                "open 态且 owner=自己创建的会话不算转派红点");
        assertFalse(containsId(devPool, ownId), "他人 open 会话不在 optdev 红点查询");
    }

    /** 优化轮：存量归属/状态迁移映射——owner = claimed_by ?? created_by，escalated/claimed 统一归 forwarded */
    @Test
    void 存量归属与状态迁移映射() {
        // 直接造两条 M2 遗留形态的存量行（owner 为空 + 旧状态机值），再触发幂等迁移
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at, kind,"
                        + " status, claimed_by) VALUES ('遗留转研发会话', 'legacyA', 1, 1, 'support',"
                        + " 'escalated', NULL)");
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at, kind,"
                        + " status, claimed_by) VALUES ('遗留已认领会话', 'legacyB', 1, 1, 'support',"
                        + " 'claimed', 'legacyDev')");

        initializer.remapOwnership();

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT title, owner, status FROM chat_session WHERE title IN"
                        + " ('遗留转研发会话', '遗留已认领会话')");
        assertEquals(2, rows.size());
        for (Map<String, Object> row : rows) {
            assertEquals("forwarded", row.get("status"), "escalated/claimed 存量统一归 forwarded");
            if ("遗留转研发会话".equals(row.get("title"))) {
                assertEquals("legacyA", row.get("owner"), "未认领存量 owner = created_by");
            } else {
                assertEquals("legacyDev", row.get("owner"), "已认领存量 owner = claimed_by");
            }
        }

        // 幂等：重复执行不改变结果
        initializer.remapOwnership();
        rows = jdbc.queryForList("SELECT owner, status FROM chat_session WHERE title = '遗留已认领会话'");
        assertEquals("forwarded", rows.get(0).get("status"));
        assertEquals("legacyDev", rows.get(0).get("owner"));
    }

    /** m2：六参 insertMessage 落 ask_id，messages 取回；user 消息与五参重载该列为 NULL */
    @Test
    void 六参insertMessage落askId且messages取回() {
        long s = chatStore.createSession("m2tester", "askId 会话", "support");
        long askId = askStore.insert(s, "m2tester", "带 askId 的提问");
        chatStore.insertMessage(s, "user", "带 askId 的提问", null);
        chatStore.insertMessage(s, "assistant", "回答正文", null, null, askId);
        chatStore.insertMessage(s, "assistant", "旧消息（五参重载）", null);

        List<Map<String, Object>> messages = chatStore.messages(s);
        assertEquals(3, messages.size());
        assertNull(messages.get(0).get("ask_id"), "user 消息 ask_id 为 NULL");
        assertEquals(askId, ((Number) messages.get(1).get("ask_id")).longValue(),
                "assistant 消息应带上收口时的 askId");
        assertNull(messages.get(2).get("ask_id"), "五参重载 ask_id 为 NULL");
    }

    /**
     * 转派追踪存储层（三期 forward-trace Task 1）：session_forward_log 写入与时间正序读取、
     * 字段往返（组转派 to_user 与 to_group_id 同时存）、forwardParticipants from+to 合并去重、
     * listSessions 可见性扩展——转派链历史参与人（既非 owner 也非 created_by）仍可见，
     * 局外人不可见。
     */
    @Test
    void 转派链日志读写与历史参与人可见性() {
        long id = chatStore.createSession("ftcreator", "转派链会话", "support");
        // 模拟转派链：creator → devA（个人）→ devB（组转派，组 id 7）→ 转回 creator
        chatStore.addForwardLog(id, "ftcreator", "ftdevA", null);
        chatStore.addForwardLog(id, "ftdevA", "ftdevB", 7L);
        chatStore.addForwardLog(id, "ftdevB", "ftcreator", null);

        // 时间正序读取 + 字段往返
        List<Map<String, Object>> logs = chatStore.forwardLog(id);
        assertEquals(3, logs.size());
        assertEquals("ftcreator", logs.get(0).get("from_user"));
        assertEquals("ftdevA", logs.get(0).get("to_user"));
        assertNull(logs.get(0).get("to_group_id"), "个人转派不记组 id");
        assertNotNull(logs.get(0).get("created_at"), "应记录转派时间");
        assertEquals("ftdevA", logs.get(1).get("from_user"));
        assertEquals("ftdevB", logs.get(1).get("to_user"));
        assertEquals(7, ((Number) logs.get(1).get("to_group_id")).intValue(),
                "组转派 to_group_id 落库");
        assertEquals("ftdevB", logs.get(2).get("from_user"));
        assertEquals("ftcreator", logs.get(2).get("to_user"));

        // 参与人合并去重：from_user + to_user（ftcreator 出现两次只算一次）
        Set<String> participants = new HashSet<>(chatStore.forwardParticipants(id));
        Set<String> expected = new HashSet<>(Arrays.asList("ftcreator", "ftdevA", "ftdevB"));
        assertEquals(expected, participants);

        // 无转派记录的会话：日志为空、参与人为空
        long emptyId = chatStore.createSession("ftempty", "无转派会话", "support");
        assertTrue(chatStore.forwardLog(emptyId).isEmpty());
        assertTrue(chatStore.forwardParticipants(emptyId).isEmpty());

        // 可见性扩展：devB 转回后既非 owner 也非 created_by，列表仍可见；局外人不可见
        chatStore.setOwner(id, "ftcreator");
        assertTrue(containsId(chatStore.listSessions("ftdevB", "support"), id),
                "转派链历史参与人列表应仍含该会话");
        assertFalse(containsId(chatStore.listSessions("ftoutsider", "support"), id),
                "未参与转派链的局外人不可见");
    }

    /** m2：知识库增删改查与关键词检索（命中 title 或 content_md；空关键词等同全量） */
    @Test
    void knowledge增删改查与关键词检索() {
        long sessionId = chatStore.createSession("m2tester", "知识来源会话", "support");
        long id1 = knowledgeStore.create(sessionId, "采集服务重启步骤",
                "先停采集进程，再执行 restart.sh", "session", "m2tester");
        long id2 = knowledgeStore.create(null, "部署卡住处置",
                "部署卡住先查目标机磁盘水位与 agent 日志", "manual", "m2tester");

        // get 往返
        Map<String, Object> row = knowledgeStore.get(id1);
        assertEquals(sessionId, ((Number) row.get("session_id")).longValue());
        assertEquals("采集服务重启步骤", row.get("title"));
        assertEquals("先停采集进程，再执行 restart.sh", row.get("content_md"));
        assertEquals("session", row.get("source"));
        assertEquals("m2tester", row.get("created_by"));
        assertNotNull(row.get("created_at"));
        assertNotNull(row.get("updated_at"));
        assertNull(knowledgeStore.get(-1), "不存在的知识条目返回 null");

        // list：全量与关键词过滤
        List<Map<String, Object>> all = knowledgeStore.list();
        assertTrue(countById(all, id1) == 1 && countById(all, id2) == 1, "全量列表含两条新条目");
        List<Map<String, Object>> byTitle = knowledgeStore.list("重启步骤");
        assertEquals(1, byTitle.size());
        assertEquals(id1, ((Number) byTitle.get(0).get("id")).longValue(), "命中 title");
        List<Map<String, Object>> byContent = knowledgeStore.list("磁盘水位");
        assertEquals(1, byContent.size());
        assertEquals(id2, ((Number) byContent.get(0).get("id")).longValue(), "命中 content_md");
        List<Map<String, Object>> byNone = knowledgeStore.list("不存在的关键词XYZ");
        assertTrue(byNone.isEmpty(), "无命中返回空列表");
        assertEquals(all.size(), knowledgeStore.list("   ").size(), "空白关键词等同全量");

        // update：只改 title/content_md 并推进 updated_at，source/created_by 不动
        knowledgeStore.update(id1, "采集服务重启步骤（修订）", "补充：重启前先 dump jstack");
        Map<String, Object> updated = knowledgeStore.get(id1);
        assertEquals("采集服务重启步骤（修订）", updated.get("title"));
        assertEquals("补充：重启前先 dump jstack", updated.get("content_md"));
        assertEquals("session", updated.get("source"));
        assertEquals("m2tester", updated.get("created_by"));
        assertEquals(((Number) row.get("created_at")).longValue(),
                ((Number) updated.get("created_at")).longValue(), "created_at 不变");

        // delete：删后 get 为 null
        knowledgeStore.delete(id2);
        assertNull(knowledgeStore.get(id2));
    }

    /** 统计列表中指定 id 的行数 */
    private int countById(List<Map<String, Object>> rows, long id) {
        int n = 0;
        for (Map<String, Object> r : rows) {
            if (((Number) r.get("id")).longValue() == id) {
                n++;
            }
        }
        return n;
    }

    @Test
    void playbook同scope同key两次upsert只一行且内容为后值() {
        playbookStore.upsert("product", "vp_controller", "第一版手册", "tester");
        playbookStore.upsert("product", "vp_controller", "第二版手册：补充重启步骤", "tester");

        List<Map<String, Object>> all = playbookStore.list();
        assertEquals(1, countRows(all, "product", "vp_controller"), "同 scope 同 key 只保留一行");
        assertEquals("第二版手册：补充重启步骤", findContent(all, "product", "vp_controller"),
                "内容应为后写入的值");

        // 不同 key 各自一行；global 的 scope_key 存 NULL
        playbookStore.upsert("product", "vp_gate", "另一产品手册", "tester");
        playbookStore.upsert("global", null, "全局手册", "tester");
        all = playbookStore.list();
        assertEquals(3, all.size());
        assertEquals("全局手册", findContent(all, "global", null));
        assertNull(findScopeKey(all, "global"), "global 级 scope_key 应为 NULL");
    }

    /** 统计列表中指定 scope_type + scope_key 的行数 */
    private int countRows(List<Map<String, Object>> rows, String scopeType, String scopeKey) {
        int n = 0;
        for (Map<String, Object> r : rows) {
            if (scopeType.equals(r.get("scope_type")) && sameKey(r.get("scope_key"), scopeKey)) {
                n++;
            }
        }
        return n;
    }

    /** 找指定 scope 的 content，找不到返回 null */
    private String findContent(List<Map<String, Object>> rows, String scopeType, String scopeKey) {
        for (Map<String, Object> r : rows) {
            if (scopeType.equals(r.get("scope_type")) && sameKey(r.get("scope_key"), scopeKey)) {
                return (String) r.get("content");
            }
        }
        return null;
    }

    /** 找指定 scope 的 scope_key 原值 */
    private Object findScopeKey(List<Map<String, Object>> rows, String scopeType) {
        for (Map<String, Object> r : rows) {
            if (scopeType.equals(r.get("scope_type"))) {
                return r.get("scope_key");
            }
        }
        return null;
    }

    /** scope_key 比较：两侧可能为 null */
    private boolean sameKey(Object actual, String expected) {
        return expected == null ? actual == null : expected.equals(actual);
    }
}
