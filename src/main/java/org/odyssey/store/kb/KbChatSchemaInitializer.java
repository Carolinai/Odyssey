package org.odyssey.store.kb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * AI 知识库问答侧建表初始化（B2 Task 11）：kb_conversation / kb_message / kb_usage_log
 * 三张表，DDL 全部 CREATE TABLE IF NOT EXISTS（幂等，跑两遍不炸不重建）。
 *
 * <p>与 B1 的 {@link KbSchemaInitializer} 并列、互不引用（本文件独立 ensureTables），
 * 避免改动 Task 4 既有文件。调用时机：三个 kb 问答 Store 的构造器里执行 ensureTables()
 * （测试用 TempDir 真实 SQLite 直接 new Store 即得全套表结构，生产随 Spring 装配建表）。
 *
 * <p>口径（PRD 5.4/5.5）：
 * <ul>
 *   <li>时间字段统一存字符串 yyyy-MM-dd HH:mm（stat_date 为 yyyy-MM-dd），
 *       与 B1 知识库表一致，不走工单表的 Unix 毫秒整数；</li>
 *   <li>kb_message.message_id 用 INTEGER 自增主键——时间粒度为分钟，
 *       同一分钟内多条消息必须靠自增 id 保住插入顺序；</li>
 *   <li>citations/images/cited_doc_ids 用 JSON 文本列存（Jackson 序列化，
 *       参照 chat_message 的 refs_json 模式），暂未启用的列存空数组 "[]"；</li>
 *   <li>会话删除 = 软删（deleted_at 置当前时间），列表排除、get 仍可查
 *       （B6 会话下钻语义预留）；置顶字段现建齐（is_pinned 默认 0），置顶 UI 是 B6。</li>
 * </ul>
 */
public class KbChatSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(KbChatSchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public KbChatSchemaInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 幂等执行三表与索引的 DDL */
    public void ensureTables() {
        for (String ddl : DDL) {
            jdbc.execute(ddl);
        }
        log.info("知识库问答表就绪：kb_conversation / kb_message / kb_usage_log");
    }

    private static final String[] DDL = {
            // ========== 会话（PRD 5.4）==========
            // conversation_id 由调用方生成 UUID；scope_folder_id 传固定标识 "ALL" 表示「全部知识库」（F-011），普通值为 folder_id；
            // 删除为软删（deleted_at 置时间），列表查询排除、按 id 直查保留（B6 下钻预留）
            "CREATE TABLE IF NOT EXISTS kb_conversation (" +
                    "conversation_id TEXT PRIMARY KEY," +
                    "scope_folder_id TEXT," +           // "ALL" = 全部知识库（F-011），其余为 folder_id
                    "owner_id TEXT NOT NULL," +          // 归属人账号
                    "title TEXT," +                      // 默认取首条提问前 30 字符
                    "is_pinned INTEGER DEFAULT 0," +     // 置顶标记（置顶 UI 在 B6，字段先建齐）
                    "pinned_at TEXT," +                  // 置顶时间（置顶区排序键）
                    "deleted_at TEXT," +                 // 软删时间，null = 未删
                    "last_ask_at TEXT," +                // 最近一次提问时间（未置顶区排序键）
                    "created_at TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_kb_conversation_owner ON kb_conversation(owner_id)",

            // ========== 消息（PRD 5.4）==========
            // 时间粒度为分钟，同一分钟多条消息靠自增 message_id 保住插入顺序；
            // citations_json 为引用出处数组 JSON（元素含 doc_id/locator/text_snippet 等），
            // images_json 暂存空数组（图片问答 B5 启用）；feedback 为 空/有用/无用
            "CREATE TABLE IF NOT EXISTS kb_message (" +
                    "message_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "conversation_id TEXT NOT NULL," +
                    "role TEXT NOT NULL," +              // user / assistant
                    "content TEXT," +                    // 消息正文
                    "citations_json TEXT DEFAULT '[]'," + // 引用出处数组 JSON
                    "images_json TEXT DEFAULT '[]'," +   // 图片数组 JSON（B5 前恒为 []）
                    "feedback TEXT," +                   // 空 / 有用 / 无用
                    "feedback_note TEXT," +              // 反馈补充说明（「无用」时的文字反馈）
                    "created_at TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_kb_message_conversation ON kb_message(conversation_id)",

            // ========== 使用记录（PRD 5.5）==========
            // log_id 由调用方生成 UUID（至少一次写入 + 幂等去重的去重键）；
            // stat_date = ask_at 的日期部分（yyyy-MM-dd），供 B3 统计按日聚合；
            // is_new_conversation 标记会话首轮提问
            "CREATE TABLE IF NOT EXISTS kb_usage_log (" +
                    "log_id TEXT PRIMARY KEY," +
                    "user_id TEXT," +
                    "ask_at TEXT," +                     // 提问时间 yyyy-MM-dd HH:mm
                    "stat_date TEXT," +                  // 统计日期 yyyy-MM-dd
                    "conversation_id TEXT," +
                    "is_new_conversation INTEGER DEFAULT 0," +
                    "scope_folder_id TEXT," +            // "ALL" = 全部知识库（F-011），其余为 folder_id
                    "result_type TEXT," +                // answered / refused / error
                    "cited_doc_ids TEXT," +              // 命中文档 id 数组 JSON
                    "model_used TEXT," +
                    "has_image INTEGER DEFAULT 0," +
                    "skill_used INTEGER DEFAULT 0," +
                    "duration_ms INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_kb_usage_log_stat_date ON kb_usage_log(stat_date)",
            "CREATE INDEX IF NOT EXISTS idx_kb_usage_log_user ON kb_usage_log(user_id)"
    };
}
