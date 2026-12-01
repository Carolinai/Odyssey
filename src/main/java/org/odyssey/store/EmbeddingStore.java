package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工单语义检索向量存储（issue 27）：ticket_embedding 表 + 内存缓存。
 * 量级小（数千条 × 1536 维 float），检索时全量载入内存暴力余弦即可，不引入向量库；
 * upsert 使缓存失效，下次访问懒加载。
 */
public class EmbeddingStore {

    private final JdbcTemplate jdbc;
    /** uuid → 向量的内存缓存（null = 未加载/已失效） */
    private volatile Map<String, float[]> cache;

    public EmbeddingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 写入/更新工单向量（覆盖既有行） */
    public void upsert(String ticketUuid, String model, float[] vector) {
        jdbc.update("INSERT INTO ticket_embedding(ticket_uuid, model, dims, vector, embedded_at)"
                        + " VALUES (?, ?, ?, ?, ?)"
                        + " ON CONFLICT(ticket_uuid) DO UPDATE SET model = excluded.model,"
                        + " dims = excluded.dims, vector = excluded.vector, embedded_at = excluded.embedded_at",
                ticketUuid, model, vector.length, toBlob(vector), System.currentTimeMillis());
        cache = null; // 失效，下次检索重新加载
    }

    /** 指定工单已存的嵌入模型（无向量时返回 null；判断模型变更重嵌用） */
    public String modelOf(String ticketUuid) {
        List<String> models = jdbc.queryForList(
                "SELECT model FROM ticket_embedding WHERE ticket_uuid = ?", String.class, ticketUuid);
        return models.isEmpty() ? null : models.get(0);
    }

    /** 全量 uuid → 向量（懒加载缓存；空库返回空 map） */
    public Map<String, float[]> all() {
        Map<String, float[]> snapshot = cache;
        if (snapshot != null) {
            return snapshot;
        }
        Map<String, float[]> loaded = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT ticket_uuid, vector FROM ticket_embedding")) {
            loaded.put(String.valueOf(row.get("ticket_uuid")), fromBlob((byte[]) row.get("vector")));
        }
        cache = loaded;
        return loaded;
    }

    /**
     * 待嵌入工单：无向量、嵌入模型不一致、或工单更新时间晚于嵌入时间的
     * （server_update_stamp 与 embedded_at 同为毫秒）。已删除工单的孤儿向量不在此列（不影响检索正确性）。
     */
    public List<String> outdatedUuids(String model) {
        return jdbc.queryForList("SELECT t.uuid FROM ticket t"
                + " LEFT JOIN ticket_embedding e ON e.ticket_uuid = t.uuid"
                + " WHERE e.ticket_uuid IS NULL OR e.model <> ? OR e.embedded_at < t.server_update_stamp"
                + " ORDER BY t.create_time DESC", String.class, model);
    }

    public int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ticket_embedding", Integer.class);
    }

    /** float[] → BLOB（小端 float 序列） */
    private static byte[] toBlob(float[] vector) {
        ByteBuffer buf = ByteBuffer.allocate(vector.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vector) {
            buf.putFloat(v);
        }
        return buf.array();
    }

    /** BLOB → float[] */
    private static float[] fromBlob(byte[] blob) {
        ByteBuffer buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        float[] vector = new float[blob.length / 4];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = buf.getFloat();
        }
        return vector;
    }
}
