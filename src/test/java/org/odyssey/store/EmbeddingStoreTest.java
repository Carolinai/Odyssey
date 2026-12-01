package org.odyssey.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工单语义检索向量存储测试（issue 27）：真实 SQLite，
 * 覆盖 upsert 往返（float[] ↔ BLOB）、模型记录、待嵌入清单（无向量/模型变更/内容更新）。
 */
class EmbeddingStoreTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private EmbeddingStore store;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        store = new EmbeddingStore(jdbc);
    }

    /** 插入一张测试工单（server_update_stamp 可控，供过期判断） */
    private void insertTicket(String uuid, long updateStamp) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES (?, 1, '标题', '描述', 'done', '已解决', '中', 'c', '客户',"
                        + " 1, ?, 1)", uuid, updateStamp);
    }

    @Test
    void upsert后all往返_模型与计数正确() {
        store.upsert("t1", "text-embedding-3-small", new float[]{0.5f, -1.25f, 3f});
        store.upsert("t2", "text-embedding-3-small", new float[]{1f});

        Map<String, float[]> all = store.all();
        assertEquals(2, all.size());
        assertArrayEquals(new float[]{0.5f, -1.25f, 3f}, all.get("t1"), "BLOB 往返应无损");
        assertArrayEquals(new float[]{1f}, all.get("t2"));
        assertEquals(2, store.count());
        assertEquals("text-embedding-3-small", store.modelOf("t1"));
        assertNull(store.modelOf("t-none"), "无向量工单模型为 null");

        // 同一工单重复 upsert 覆盖旧行（不撞主键）
        store.upsert("t1", "other-model", new float[]{9f});
        assertEquals(2, store.count());
        assertEquals("other-model", store.modelOf("t1"));
    }

    @Test
    void outdatedUuids_无向量_模型变更_内容更新都算过期() {
        insertTicket("t1", 100);
        insertTicket("t2", 200);

        // 初始：两张都无向量 → 都过期
        assertEquals(2, store.outdatedUuids("text-embedding-3-small").size());

        // 嵌入 t1（embedded_at = 当前时间 > updateStamp=100）→ 不再过期
        store.upsert("t1", "text-embedding-3-small", new float[]{1f});
        java.util.List<String> outdated = store.outdatedUuids("text-embedding-3-small");
        assertEquals(1, outdated.size());
        assertEquals("t2", outdated.get(0));

        // 模型变更 → t1 重新过期
        assertEquals(2, store.outdatedUuids("other-model").size());

        // 工单在嵌入后又更新（updateStamp 晚于 embedded_at）→ 重新过期
        jdbc.update("UPDATE ticket SET server_update_stamp = ? WHERE uuid = 't1'",
                System.currentTimeMillis() + 10_000);
        outdated = store.outdatedUuids("text-embedding-3-small");
        assertEquals(2, outdated.size());
        assertTrue(outdated.contains("t1"), "内容更新过的工单应重新嵌入");
    }
}
