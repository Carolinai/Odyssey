package org.odyssey.store.kb;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库问答消息存储（AI 知识库 B2 Task 11）：kb_message 表
 * （DDL 见 KbChatSchemaInitializer，构造器内幂等建表）。
 *
 * <p>口径（PRD 5.4）：
 * <ul>
 *   <li>message_id 用 INTEGER 自增主键——created_at 粒度为分钟，同一分钟内多条消息
 *       （典型场景：一次 append 落 user+assistant 两条）必须靠自增 id 保住插入顺序；</li>
 *   <li>citations/images 用 JSON 文本列存（Jackson 序列化，参照 chat_message 的
 *       refs_json 模式）；未启用/为空统一存 "[]"，读出还原为 List（空集合不落 null）；</li>
 *   <li>feedback 取值：空（null/空串）/ 有用 / 无用，其他值拒绝；
 *       feedback_note 为「无用」时的补充文字反馈，setFeedback 一并回写；</li>
 *   <li>append 支持一次落多条（同批同分钟内按入参顺序自增 id），整体在同一事务
 *       （中途失败不落一半）。</li>
 * </ul>
 */
@Repository
public class KbMessageStore {

    /** 反馈：有用（PRD 5.4） */
    public static final String FEEDBACK_USEFUL = "有用";
    /** 反馈：无用（PRD 5.4） */
    public static final String FEEDBACK_USELESS = "无用";

    private final JdbcTemplate jdbc;
    /** 编程式事务：批量 append 多条消息原子封装（项目模式，见 RoleStore 类注释） */
    private final TransactionTemplate tx;
    private final ObjectMapper mapper = new ObjectMapper();

    public KbMessageStore(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
        // 构造器内幂等建表：测试与生产两侧统一走这一条路
        new KbChatSchemaInitializer(jdbc).ensureTables();
    }

    // ========== 追加 ==========

    /**
     * 追加消息（支持一次落同轮 user+assistant 多条）：按入参顺序落库，
     * created_at 统一取当前时间，同分钟内靠自增 message_id 保序；
     * 整批在同一事务，中途失败不落一半。校验：会话须存在、role 限 user/assistant。
     */
    public void append(String conversationId, List<KbChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("追加消息不能为空");
        }
        for (KbChatMessage m : messages) {
            if (m.getRole() == null
                    || (!KbChatMessage.ROLE_USER.equals(m.getRole())
                    && !KbChatMessage.ROLE_ASSISTANT.equals(m.getRole()))) {
                throw new IllegalArgumentException("消息角色只能是 user 或 assistant：" + m.getRole());
            }
        }
        requireConversationExists(conversationId);
        String now = now();
        // 整批同事务：中途失败不落一半
        tx.executeWithoutResult(status -> {
            for (KbChatMessage m : messages) {
                jdbc.update("INSERT INTO kb_message(conversation_id, role, content,"
                                + " citations_json, images_json, feedback, feedback_note, created_at)"
                                + " VALUES (?, ?, ?, ?, ?, NULL, NULL, ?)",
                        conversationId, m.getRole(), m.getContent(),
                        toJson(m.getCitations()), toJson(m.getImages()), now);
            }
        });
    }

    // ========== 查询 ==========

    /** 会话内消息（created_at 正序；同分钟内按 message_id 自增序，即插入顺序），返回 camelCase 字段 Map */
    public List<Map<String, Object>> listByConversation(String conversationId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT message_id, conversation_id, role, content, citations_json, images_json,"
                        + " feedback, feedback_note, created_at"
                        + " FROM kb_message WHERE conversation_id = ?"
                        + " ORDER BY created_at ASC, message_id ASC", conversationId)) {
            result.add(toMessage(row));
        }
        return result;
    }

    // ========== 反馈 ==========

    /**
     * 答案反馈回写（PRD F-013）：feedback 为「有用/无用」（null/空串 = 清空反馈），
     * note 为「无用」时的补充文字反馈（可空），一并回写。消息不存在或取值非法抛 IAE。
     */
    public void setFeedback(long messageId, String feedback, String note) {
        String value = feedback == null || feedback.trim().isEmpty() ? null : feedback.trim();
        if (value != null && !FEEDBACK_USEFUL.equals(value) && !FEEDBACK_USELESS.equals(value)) {
            throw new IllegalArgumentException("反馈只能是「有用」或「无用」：" + value);
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_message WHERE message_id = ?", Integer.class, messageId);
        if (count == null || count == 0) {
            throw new IllegalArgumentException("消息不存在：" + messageId);
        }
        jdbc.update("UPDATE kb_message SET feedback = ?, feedback_note = ? WHERE message_id = ?",
                value, note, messageId);
    }

    // ========== 内部 ==========

    /** 会话存在性校验（软删会话也允许补写消息——软删只是列表语义，不存在抛 IAE） */
    private void requireConversationExists(String conversationId) {
        if (conversationId == null || conversationId.trim().isEmpty()) {
            throw new IllegalArgumentException("会话 id 不能为空");
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_conversation WHERE conversation_id = ?",
                Integer.class, conversationId);
        if (count == null || count == 0) {
            throw new IllegalArgumentException("会话不存在：" + conversationId);
        }
    }

    /** 集合 → JSON 文本（null/空统一 "[]"，读侧恒得集合不落 null）；序列化失败抛 IllegalStateException */
    private String toJson(List<?> list) {
        try {
            return mapper.writeValueAsString(list == null ? Collections.emptyList() : list);
        } catch (IOException e) {
            throw new IllegalStateException("集合序列化 JSON 失败", e);
        }
    }

    /** JSON 文本 → List（空/坏数据统一还原为空集合，不抛错阻断读路径） */
    private List<Object> fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<>();
        }
        try {
            return mapper.readValue(json, new TypeReference<List<Object>>() {
            });
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    /** 当前时间（yyyy-MM-dd HH:mm，与知识库其他表一致） */
    private static String now() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now());
    }

    /** snake_case 行 → camelCase Map；citations/images 还原为 List（接口层直接可用） */
    private Map<String, Object> toMessage(Map<String, Object> row) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("messageId", row.get("message_id"));
        msg.put("conversationId", row.get("conversation_id"));
        msg.put("role", row.get("role"));
        msg.put("content", row.get("content"));
        msg.put("citations", fromJson((String) row.get("citations_json")));
        msg.put("images", fromJson((String) row.get("images_json")));
        msg.put("feedback", row.get("feedback"));
        msg.put("feedbackNote", row.get("feedback_note"));
        msg.put("createdAt", row.get("created_at"));
        return msg;
    }
}
