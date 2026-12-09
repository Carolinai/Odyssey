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
 * 智能支持存储层测试（spec-smart-support-m1）：
 * - ChatStore kind 隔离（support 会话与 qa 会话互不可见）与 attachments_json 往返
 * - SupportAskStore insert/update/mark/get 往返
 * - SupportPlaybookStore upsert 幂等（同 scope 同 key 只有一行，内容为后值）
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
