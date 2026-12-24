package org.odyssey.store.kb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * AI 知识库 SQLite 建表初始化（B1 Task 4）：kb_folder / kb_document / kb_chunk_meta
 * 三张元数据表，DDL 全部 CREATE TABLE IF NOT EXISTS（幂等，跑两遍不炸不重建）。
 *
 * <p>调用时机：两个 kb Store 的构造器里执行 ensureTables()（测试用 TempDir 真实 SQLite
 * 直接 new Store 即得全套表结构，生产环境随 Spring 装配建表），无需注册独立启动器。
 *
 * <p>口径（PRD 5.1/5.2/5.3 + 设计裁定）：
 * <ul>
 *   <li>时间字段统一存字符串，格式 yyyy-MM-dd HH:mm（与 Environment 一致），
 *       不走工单表的 Unix 毫秒整数——知识库页面直接展示该格式，避免二次转换；</li>
 *   <li>切片向量不入 SQLite，在 Qdrant collection kb_chunks；kb_chunk_meta 仅存
 *       引用核对所需的 locator 与 text（设计裁定：text 双写 SQLite 与 Qdrant payload，
 *       两侧一致）；</li>
 *   <li>PRD 的 chunk_id 全局唯一在本库用 (doc_id, seq) 组合主键替代，
 *       chunk_id 生成规则 = doc_id + ":" + seq（见 {@link KbChunkMeta#chunkId}）。</li>
 * </ul>
 */
public class KbSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(KbSchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public KbSchemaInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 幂等执行三表与索引的 DDL */
    public void ensureTables() {
        for (String ddl : DDL) {
            jdbc.execute(ddl);
        }
        log.info("知识库元数据表就绪：kb_folder / kb_document / kb_chunk_meta");
    }

    private static final String[] DDL = {
            // ========== 文件夹（PRD 5.1）==========
            // parent_id 为空表示根级；层级上限 3 层（校验在 KbFolderStore，链上无外键约束）
            "CREATE TABLE IF NOT EXISTS kb_folder (" +
                    "folder_id TEXT PRIMARY KEY," +
                    "name TEXT NOT NULL," +             // 1-50 字，同父级下不重名，不含 /\\:*?\"<>|
                    "parent_id TEXT," +                 // 空 = 根级
                    "owner_id TEXT," +                  // 创建者账号
                    "doc_count INTEGER DEFAULT 0," +    // 文档数，随文档增删实时维护
                    "created_at TEXT," +
                    "updated_at TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_kb_folder_parent ON kb_folder(parent_id)",

            // ========== 文档（PRD 5.2）==========
            // parse_status 状态机：待解析 → 解析中 → 可检索 / 解析失败 / 低质量解析
            // version：同名替换语义下 +1；source_type 区分手动上传与问答图片自动入库（F-024）
            "CREATE TABLE IF NOT EXISTS kb_document (" +
                    "doc_id TEXT PRIMARY KEY," +
                    "folder_id TEXT NOT NULL," +
                    "file_name TEXT NOT NULL," +        // 保留原名，含扩展名
                    "file_type TEXT," +                 // pdf/docx/... 按扩展名判定
                    "file_size INTEGER," +              // 字节
                    "content_hash TEXT," +              // 文件内容 SHA-256，同文件夹查重用
                    "parse_status TEXT DEFAULT '待解析'," +
                    "parse_error TEXT," +               // 解析失败时的原因码与摘要
                    "chunk_count INTEGER DEFAULT 0," +  // 解析完成后写入，失败为 0
                    "uploaded_by TEXT," +
                    "version INTEGER DEFAULT 1," +
                    "source_type TEXT DEFAULT 'manual'," + // manual / chat_image
                    "source_message_id TEXT," +         // chat_image 时指向触发的用户消息
                    "vision_summary TEXT," +            // 图片视觉摘要（非图片为 NULL）
                    "created_at TEXT," +
                    "updated_at TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_kb_document_folder ON kb_document(folder_id)",
            "CREATE INDEX IF NOT EXISTS idx_kb_document_hash ON kb_document(folder_id, content_hash)",

            // ========== 切片元数据（PRD 5.3）==========
            // 向量在 Qdrant（collection kb_chunks）；本表存引用核对所需字段。
            // PRD 的 chunk_id 全局唯一以 (doc_id, seq) 组合主键替代，chunk_id = doc_id + ":" + seq
            "CREATE TABLE IF NOT EXISTS kb_chunk_meta (" +
                    "doc_id TEXT NOT NULL," +
                    "seq INTEGER NOT NULL," +           // 文档内从 1 连续递增
                    "locator_type TEXT," +              // page / paragraph / sheet_row / ocr_block
                    "locator TEXT," +                   // 定位（超长块二次切分带 -片k 子序号）
                    "text TEXT," +                      // 切片正文（设计裁定：与 Qdrant payload 双写）
                    "ocr_flag INTEGER DEFAULT 0," +     // 是否来自 OCR
                    "PRIMARY KEY (doc_id, seq))"
    };
}
