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
 * 智能支持存储层测试（spec-smart-support-m1 / m2 Task 1）：
 * - ChatStore kind 隔离（support 会话与 qa 会话互不可见）与 attachments_json 往返
 * - SupportAskStore insert/update/mark/get 往返
 * - SupportPlaybookStore upsert 幂等（同 scope 同 key 只有一行，内容为后值）
 * - m2：chat_session 状态列（status/claimed_by/ticket_number）与原子认领、
 *   chat_message.ask_id 六参 insertMessage 往返、SupportKnowledgeStore 增删改查与检索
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

    /** m2：会话状态列默认值、findSession 透出新列、原子认领（仅 escalated 态成功一次）与工单号回填 */
    @Test
    void chatSession状态列_原子认领与工单号回填() {
        // 用独立用户，避免干扰既有用例对 tester 会话列表条数的断言
        long id = chatStore.createSession("m2tester", "状态机会话", "support");

        // 新会话默认 open；findSession 透出新列
        Map<String, Object> session = chatStore.findSession(id);
        assertEquals("open", session.get("status"), "新会话默认 open");
        assertNull(session.get("claimed_by"));
        assertNull(session.get("ticket_number"));

        // open 态直接认领：原子条件（status='escalated'）不满足，0 行
        assertEquals(0, chatStore.setClaimedBy(id, "dev1"), "open 态不允许认领");

        // setStatus → escalated 后认领成功；二次认领被原子条件拦下
        chatStore.setStatus(id, "escalated");
        assertEquals(1, chatStore.setClaimedBy(id, "dev1"), "escalated 态认领成功");
        session = chatStore.findSession(id);
        assertEquals("claimed", session.get("status"), "认领后状态为 claimed");
        assertEquals("dev1", session.get("claimed_by"));
        assertEquals(0, chatStore.setClaimedBy(id, "dev2"), "claimed 态不允许再次认领");

        // 工单号回填
        chatStore.setTicketNumber(id, "380933");
        assertEquals("380933", chatStore.findSession(id).get("ticket_number"));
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
