package org.odyssey.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工单问答会话存储测试（spec-phase2 §4.3）：真实 SQLite，
 * 覆盖会话增删查、消息持久化（refs_json）、按更新时间排序。
 */
class ChatStoreTest {

    @TempDir
    Path tempDir;

    private ChatStore store;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        store = new ChatStore(jdbc);
    }

    @Test
    void 创建会话并按更新时间倒序列出() {
        long s1 = store.createSession("tester", "第一个问题");
        long s2 = store.createSession("tester", "第二个问题");
        long s3 = store.createSession("other", "别人的会话");

        List<Map<String, Object>> sessions = store.listSessions("tester");
        assertEquals(2, sessions.size(), "只列自己的会话");
        assertEquals(s2, ((Number) sessions.get(0).get("id")).longValue(), "新的在前");
        assertEquals("第二个问题", sessions.get(0).get("title"));
        assertEquals(s1, ((Number) sessions.get(1).get("id")).longValue());

        Map<String, Object> found = store.findSession(s3);
        assertNotNull(found);
        assertEquals("other", found.get("created_by"));
    }

    @Test
    void touch推进更新时间_改变列表排序() throws Exception {
        long s1 = store.createSession("tester", "旧会话");
        long s2 = store.createSession("tester", "新会话");
        Thread.sleep(5);
        store.touch(s1);

        assertEquals(s1, ((Number) store.listSessions("tester").get(0).get("id")).longValue(),
                "被继续对话的会话应排到最前");
        assertNotNull(store.findSession(s1).get("updated_at"));
    }

    @Test
    void 消息持久化_含refs_json() throws Exception {
        long s = store.createSession("tester", "t");
        store.insertMessage(s, "user", "工单380933什么问题？", null);
        store.insertMessage(s, "assistant", "该工单是打印格式问题", Arrays.asList("t1", "t2"));

        List<Map<String, Object>> messages = store.messages(s);
        assertEquals(2, messages.size());
        assertEquals("user", messages.get(0).get("role"));
        assertEquals("工单380933什么问题？", messages.get(0).get("content_md"));
        assertEquals("assistant", messages.get(1).get("role"));
        assertEquals("[\"t1\",\"t2\"]", messages.get(1).get("refs_json"));
        assertNotNull(messages.get(0).get("created_at"));
        assertEquals(2, store.messageCount(s));
    }

    @Test
    void 删除会话级联删除消息() {
        long s = store.createSession("tester", "t");
        store.insertMessage(s, "user", "q", null);
        store.insertMessage(s, "assistant", "a", Collections.singletonList("t1"));

        store.deleteSession(s);

        assertNull(store.findSession(s));
        assertTrue(store.messages(s).isEmpty(), "删除会话应连带删除消息");
        assertEquals(0, store.messageCount(s));
        assertTrue(store.listSessions("tester").isEmpty());
    }
}
