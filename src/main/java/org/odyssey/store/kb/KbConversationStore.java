package org.odyssey.store.kb;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库问答会话存储（AI 知识库 B2 Task 11）：kb_conversation 表
 * （DDL 见 KbChatSchemaInitializer，构造器内幂等建表）。
 *
 * <p>口径（PRD 5.4）：
 * <ul>
 *   <li>conversation_id 生成 UUID（前缀 conv_ 便于一眼区分表来源，同 KbFolderStore 的
 *       fld_ 模式）；scope_folder_id 传固定标识 "ALL" 表示「全部知识库」模式（F-011），普通值为 folder_id；</li>
 *   <li>title 默认语义 = 首条提问前 30 字符：create 不带 title，由调用方在首轮提问后
 *       调 {@link #setTitle} 落库（静态 {@link #deriveTitle} 提供统一的截取口径）；</li>
 *   <li>删除 = 软删（deleted_at 置当前时间）：listByOwner 排除、get 仍可查
 *       （B6「已删会话下钻」语义预留）；重复软删幂等（不抛错）；</li>
 *   <li>置顶字段（is_pinned/pinned_at）现建齐并提供 {@link #setPinned}，
 *       置顶 UI 与上限（10 个）是 B6；列表排序规则现在就实现：</li>
 *   <li>listByOwner 排序 = 置顶区（is_pinned=1，按 pinned_at 倒序）在前
 *       + 未置顶区按 last_ask_at 倒序在后。</li>
 * </ul>
 */
@Repository
public class KbConversationStore {

    /** title 截取长度（PRD 5.4：默认取首条提问前 30 字符） */
    public static final int TITLE_MAX_LENGTH = 30;

    /** id 生成重试上限（撞主键概率可忽略，仅防御性兜底） */
    private static final int MAX_ID_RETRY = 5;

    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public KbConversationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // 构造器内幂等建表：测试与生产两侧统一走这一条路
        new KbChatSchemaInitializer(jdbc).ensureTables();
    }

    // ========== 新建 ==========

    /**
     * 新会话：生成 conversation_id，title 置空（首轮提问后由调用方 setTitle 落库，
     * 截取口径见 {@link #deriveTitle}），last_ask_at 随创建时间落值（会话因提问而生）。
     *
     * @param ownerId       归属人账号（当前登录人）
     * @param scopeFolderId 检索范围：固定标识 "ALL" = 全部知识库（F-011），其余为 folder_id
     */
    public String create(String ownerId, String scopeFolderId) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("会话归属人不能为空");
        }
        String conversationId = generateId();
        String now = now();
        jdbc.update("INSERT INTO kb_conversation(conversation_id, scope_folder_id, owner_id,"
                        + " title, is_pinned, pinned_at, deleted_at, last_ask_at, created_at)"
                        + " VALUES (?, ?, ?, NULL, 0, NULL, NULL, ?, ?)",
                conversationId,
                scopeFolderId == null || scopeFolderId.trim().isEmpty() ? null : scopeFolderId,
                ownerId.trim(), now, now);
        return conversationId;
    }

    // ========== 改标题 / 触达 / 置顶 / 软删 ==========

    /**
     * 会话标题：首轮提问后由调用方落「首条提问前 30 字符」
     * （建议配合 {@link #deriveTitle} 使用，此处不做长度强校验——标题语义归调用方管）。
     * 会话不存在抛 IAE。
     */
    public void setTitle(String conversationId, String title) {
        requireExists(conversationId);
        jdbc.update("UPDATE kb_conversation SET title = ? WHERE conversation_id = ?",
                title == null || title.trim().isEmpty() ? null : title.trim(), conversationId);
    }

    /** 触达：更新 last_ask_at 为当前时间（每次提问调用一次，未置顶区排序键）。会话不存在抛 IAE。 */
    public void touch(String conversationId) {
        requireExists(conversationId);
        jdbc.update("UPDATE kb_conversation SET last_ask_at = ? WHERE conversation_id = ?",
                now(), conversationId);
    }

    /** 置顶 / 取消置顶（置顶 UI 与 10 个上限是 B6，Store 先提供能力）。会话不存在抛 IAE。 */
    public void setPinned(String conversationId, boolean pinned) {
        requireExists(conversationId);
        jdbc.update("UPDATE kb_conversation SET is_pinned = ?, pinned_at = ? WHERE conversation_id = ?",
                pinned ? 1 : 0, pinned ? now() : null, conversationId);
    }

    /**
     * 删除会话 = 软删（deleted_at 置当前时间）：列表排除、get 仍可查（B6 下钻预留）。
     * 会话不存在抛 IAE；已软删的重复删除幂等（保持首次删除时间不覆盖）。
     */
    public void delete(String conversationId) {
        requireExists(conversationId);
        jdbc.update("UPDATE kb_conversation SET deleted_at = ?"
                        + " WHERE conversation_id = ? AND deleted_at IS NULL",
                now(), conversationId);
    }

    // ========== 查询 ==========

    /**
     * 按 id 定位（不存在返回 null）。软删会话仍可查——B6 需要支持「已删会话下钻」，
     * 是否可见由调用方按场景决定。
     */
    public Map<String, Object> get(String conversationId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT conversation_id, scope_folder_id, owner_id, title, is_pinned, pinned_at,"
                        + " deleted_at, last_ask_at, created_at"
                        + " FROM kb_conversation WHERE conversation_id = ?", conversationId);
        return rows.isEmpty() ? null : toConversation(rows.get(0));
    }

    /**
     * 某归属人的会话列表（排除软删），排序 = 置顶区在前（pinned_at 倒序）
     * + 未置顶区按 last_ask_at 倒序在后（置顶功能 UI 是 B6，排序逻辑现在实现）。
     */
    public List<Map<String, Object>> listByOwner(String ownerId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT conversation_id, scope_folder_id, owner_id, title, is_pinned, pinned_at,"
                        + " deleted_at, last_ask_at, created_at"
                        + " FROM kb_conversation WHERE owner_id = ? AND deleted_at IS NULL"
                        + " ORDER BY is_pinned DESC,"
                        + " CASE WHEN is_pinned = 1 THEN pinned_at ELSE last_ask_at END DESC,"
                        + " created_at DESC, conversation_id",
                ownerId)) {
            result.add(toConversation(row));
        }
        return result;
    }

    // ========== 内部 ==========

    /** 首条提问的标题截取口径：trim 后取前 30 字符，空提问返回 null（供调用方 setTitle 用） */
    public static String deriveTitle(String firstQuestion) {
        if (firstQuestion == null) {
            return null;
        }
        String trimmed = firstQuestion.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= TITLE_MAX_LENGTH ? trimmed
                : trimmed.substring(0, TITLE_MAX_LENGTH);
    }

    /** 会话存在性校验（软删也算存在），不存在抛 IAE 中文消息 */
    private void requireExists(String conversationId) {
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

    /** snake_case 行 → camelCase Map（接口层统一口径） */
    private static Map<String, Object> toConversation(Map<String, Object> row) {
        Map<String, Object> conv = new LinkedHashMap<>();
        conv.put("conversationId", row.get("conversation_id"));
        conv.put("scopeFolderId", row.get("scope_folder_id"));
        conv.put("ownerId", row.get("owner_id"));
        conv.put("title", row.get("title"));
        conv.put("isPinned", ((Number) row.get("is_pinned")).intValue());
        conv.put("pinnedAt", row.get("pinned_at"));
        conv.put("deletedAt", row.get("deleted_at"));
        conv.put("lastAskAt", row.get("last_ask_at"));
        conv.put("createdAt", row.get("created_at"));
        return conv;
    }

    /** 生成 conversation_id：conv_ 前缀 + 8 位随机 hex，撞主键重试（参照 KbFolderStore 模式） */
    private String generateId() {
        String chars = "0123456789abcdef";
        for (int i = 0; i < MAX_ID_RETRY; i++) {
            StringBuilder sb = new StringBuilder("conv_");
            for (int j = 0; j < 8; j++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            String id = sb.toString();
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_conversation WHERE conversation_id = ?", Integer.class, id);
            if (count == null || count == 0) {
                return id;
            }
        }
        throw new IllegalStateException("生成会话 id 失败，请重试");
    }

    /** 当前时间（yyyy-MM-dd HH:mm，与知识库其他表一致） */
    private static String now() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now());
    }
}
