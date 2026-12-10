package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * 智能支持问答记录存储（spec-smart-support-m1）：
 * 一次问答一条 support_ask 行——插入时为 pending（answer 空、ok=0），
 * agent 循环结束后 update 回填答案/工具调用/耗时/成败，
 * 用户可对结果做标记（mark：resolved / unresolved / not_issue）。
 */
@Repository
public class SupportAskStore {

    private final JdbcTemplate jdbc;

    public SupportAskStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 插入一条 pending 问答记录，返回 id（answer 空、ok=0，等 agent 循环回填）；不指定模型（model 为 NULL，兼容既有调用方/测试） */
    public long insert(long sessionId, String user, String question) {
        return insert(sessionId, user, question, null, null, null);
    }

    /**
     * 插入一条 pending 问答记录并落本次实际使用的模型名（优化轮 Task 4：per-ask 模型切换，
     * 缺省时由调用方解析为全局主模型名传入），供 messages 端点标注 assistant 消息所用模型。
     * 不带客户/产品线（M3 统计口径之外的旧链路兼容）。
     */
    public long insert(long sessionId, String user, String question, String model) {
        return insert(sessionId, user, question, model, null, null);
    }

    /**
     * 插入一条 pending 问答记录并落 M3 统计看板维度（智能支持 m3 task 1）：
     * model = 本次实际使用的模型名（messages 端点标注用），
     * customer = 本次提问锁定的客户名（按客户聚合用），
     * products = 命中的产品线列表（逐行落 support_ask_product，空/为 null 则不落）。
     * 用量统计（轮数/token）由 agent 循环结束后 updateUsage 回填。
     */
    public long insert(long sessionId, String user, String question, String model,
                       String customer, List<String> products) {
        // KeyHolder 在同一连接上取自增 id：SQLiteDataSource 每次 jdbc 调用开新连接，
        // 事后 SELECT MAX(id) 在并发提问时会拿到别人的行号（askId 是 events/mark/update
        // 的主键，串号=事件串台+他人行被覆盖），照 BuildInfoScanStore 先例用自增主键回填
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO support_ask(session_id, user, question, model, customer, ok, created_at)"
                            + " VALUES (?, ?, ?, ?, ?, 0, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setObject(1, sessionId);
            ps.setString(2, user);
            ps.setString(3, question);
            ps.setString(4, model);
            ps.setString(5, customer);
            ps.setLong(6, System.currentTimeMillis());
            return ps;
        }, keyHolder);
        long askId = keyHolder.getKey().longValue();
        // 产品线子表在同一 askId 上逐行落库（此处 askId 已由 KeyHolder 拿到，直接落）
        recordProducts(askId, products);
        return askId;
    }

    /** 提问命中产品线逐行落 support_ask_product（M3 统计看板：供 SQL GROUP BY 分布聚合）；products 空/为 null 则不落 */
    public void recordProducts(long askId, List<String> products) {
        if (products == null || products.isEmpty()) {
            return;
        }
        for (String product : products) {
            jdbc.update("INSERT INTO support_ask_product(ask_id, product) VALUES (?, ?)", askId, product);
        }
    }

    /** 回填 agent 循环用量统计（M3 统计看板）：工具调用轮数、失败轮数与输入/输出 token 消耗（model 已由 insert 落库，不再入参） */
    public void updateUsage(long id, int aiRounds, int aiFailed, long inputTokens, long outputTokens) {
        jdbc.update("UPDATE support_ask SET ai_rounds = ?, ai_failed = ?,"
                        + " input_tokens = ?, output_tokens = ? WHERE id = ?",
                aiRounds, aiFailed, inputTokens, outputTokens, id);
    }

    /** 回填 agent 循环结果：答案、工具调用数、工具执行追踪 JSON、耗时与成败及备注 */
    public void update(long id, String answer, int toolCalls, String toolTraceJson,
                       long elapsedMs, boolean ok, String note) {
        jdbc.update("UPDATE support_ask SET answer = ?, tool_calls = ?, tool_trace_json = ?,"
                        + " elapsed_ms = ?, ok = ?, note = ? WHERE id = ?",
                answer, String.valueOf(toolCalls), toolTraceJson, elapsedMs, ok ? 1 : 0, note, id);
    }

    /** 用户标记问答结果：mark ∈ resolved / unresolved / not_issue */
    public void mark(long id, String mark) {
        jdbc.update("UPDATE support_ask SET mark = ? WHERE id = ?", mark, id);
    }

    /** 某会话下的问答记录（按创建顺序）；M3 统计列随行透出供列表侧展示 */
    public List<Map<String, Object>> bySession(long sessionId) {
        return jdbc.queryForList("SELECT id, session_id, user, question, model, customer, answer,"
                + " tool_calls, tool_trace_json, elapsed_ms, ok, note, mark, created_at,"
                + " ai_rounds, ai_failed, input_tokens, output_tokens"
                + " FROM support_ask WHERE session_id = ? ORDER BY id", sessionId);
    }

    /** 单条问答记录（不存在返回 null）；M3 统计列随行透出 */
    public Map<String, Object> get(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_id, user, question, model, customer, answer,"
                        + " tool_calls, tool_trace_json, elapsed_ms, ok, note, mark, created_at,"
                        + " ai_rounds, ai_failed, input_tokens, output_tokens"
                        + " FROM support_ask WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
