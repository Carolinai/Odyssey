package org.odyssey.store.kb;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档存储（AI 知识库 B1 Task 4）：kb_document / kb_chunk_meta 两表
 * （DDL 见 KbSchemaInitializer，构造器内幂等建表）。
 *
 * <p>口径（PRD 5.2/5.3）：
 * <ul>
 *   <li>新建文档默认 version=1、parse_status=待解析、chunk_count=0、source_type=manual；</li>
 *   <li>解析状态机：待解析 → 解析中 → 可检索 / 解析失败（带 parse_error）/ 低质量解析，
 *       由解析任务经 markStatus 推进；</li>
 *   <li>content_hash 为文件内容 SHA-256（计算在上传链路），findByContentHash 做同文件夹查重；</li>
 *   <li>同名替换语义：旧文档下线、新文档入库时 version 在旧值上 +1（incrementVersion，
 *       原子性由调用方按业务口径编排，本方法只负责版本号推进）；</li>
 *   <li>删除 = 级联删 kb_chunk_meta，返回原始文件相对路径（kb/{folderId}/{docId}/，
 *       设计文档 §「原始文件与提取文本」目录约定）供调用方删物理文件，
 *       Qdrant 向量删除也由调用方做（按 doc_id 过滤删除）。</li>
 * </ul>
 */
@Repository
public class KbDocumentStore {

    // ========== 解析状态枚举（PRD 5.2，中文字面量直接落库）==========
    public static final String STATUS_PENDING = "待解析";
    public static final String STATUS_PARSING = "解析中";
    public static final String STATUS_READY = "可检索";
    public static final String STATUS_FAILED = "解析失败";
    public static final String STATUS_LOW_QUALITY = "低质量解析";

    /** 全部合法解析状态（markStatus 校验用） */
    public static final List<String> ALL_STATUS = Arrays.asList(
            STATUS_PENDING, STATUS_PARSING, STATUS_READY, STATUS_FAILED, STATUS_LOW_QUALITY);

    /** 原始文件的存储相对路径前缀（相对数据目录，目录约定见设计文档） */
    public static final String FILE_PATH_PREFIX = "kb";

    /** id 生成重试上限（撞主键概率可忽略，仅防御性兜底） */
    private static final int MAX_ID_RETRY = 5;

    private final JdbcTemplate jdbc;
    /** 编程式事务：级联删除 / 切片全量替换等多写操作原子封装（项目模式，见 RoleStore 类注释） */
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public KbDocumentStore(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
        // 构造器内幂等建表：测试与生产两侧统一走这一条路
        new KbSchemaInitializer(jdbc).ensureTables();
    }

    // ========== 新建 ==========

    /**
     * 手动上传建文档（source_type=manual）：默认 version=1、待解析、chunk_count=0。
     * 返回生成的 doc_id。文件夹不存在抛 IAE「文件夹不存在」。
     */
    public String create(String folderId, String fileName, String fileType,
                         long fileSize, String contentHash, String uploadedBy) {
        return create(folderId, fileName, fileType, fileSize, contentHash, uploadedBy,
                "manual", null, null);
    }

    /**
     * 建文档全参入口：问答图片自动入库（F-024）传 sourceType=chat_image + sourceMessageId
     * + visionSummary；手动上传走两参重载。sourceType 仅允许 manual / chat_image。
     */
    public String create(String folderId, String fileName, String fileType,
                         long fileSize, String contentHash, String uploadedBy,
                         String sourceType, String sourceMessageId, String visionSummary) {
        if (folderId == null || folderId.trim().isEmpty()) {
            throw new IllegalArgumentException("文件夹不能为空");
        }
        if (fileName == null || fileName.trim().isEmpty()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        Integer folderCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_folder WHERE folder_id = ?", Integer.class, folderId);
        if (folderCount == null || folderCount == 0) {
            throw new IllegalArgumentException("文件夹不存在：" + folderId);
        }
        if (!"manual".equals(sourceType) && !"chat_image".equals(sourceType)) {
            throw new IllegalArgumentException("非法来源类型：" + sourceType);
        }
        // PRD 5.2：source_type=chat_image 时 source_message_id 必填（追溯"这张图是谁在哪个会话里传的"）
        if ("chat_image".equals(sourceType)
                && (sourceMessageId == null || sourceMessageId.trim().isEmpty())) {
            throw new IllegalArgumentException("图片自动入库必须提供来源消息 id（source_message_id）");
        }
        String docId = generateId("doc_");
        String now = now();
        // 文档记录 + 文件夹 doc_count 维护包在同一事务（计数与行同生共死）
        tx.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO kb_document(doc_id, folder_id, file_name, file_type, file_size,"
                            + " content_hash, parse_status, chunk_count, uploaded_by, version,"
                            + " source_type, source_message_id, vision_summary, created_at, updated_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 1, ?, ?, ?, ?, ?)",
                    docId, folderId, fileName.trim(), fileType, fileSize, contentHash,
                    STATUS_PENDING, uploadedBy, sourceType, sourceMessageId, visionSummary, now, now);
            jdbc.update("UPDATE kb_folder SET doc_count = doc_count + 1, updated_at = ? WHERE folder_id = ?",
                    now, folderId);
        });
        return docId;
    }

    // ========== 查询 ==========

    /** 按文档 id 定位（不存在返回 null），返回 camelCase 字段 Map */
    public Map<String, Object> get(String docId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT doc_id, folder_id, file_name, file_type, file_size, content_hash,"
                        + " parse_status, parse_error, chunk_count, uploaded_by, version,"
                        + " source_type, source_message_id, vision_summary, created_at, updated_at"
                        + " FROM kb_document WHERE doc_id = ?", docId);
        return rows.isEmpty() ? null : toDoc(rows.get(0));
    }

    /** 文件夹下的文档列表（新上传的在前；B1 不做 ACL 过滤，可见性 B4 统一收紧） */
    public List<Map<String, Object>> listByFolder(String folderId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT doc_id, folder_id, file_name, file_type, file_size, content_hash,"
                        + " parse_status, parse_error, chunk_count, uploaded_by, version,"
                        + " source_type, source_message_id, vision_summary, created_at, updated_at"
                        + " FROM kb_document WHERE folder_id = ? ORDER BY created_at DESC, doc_id",
                folderId)) {
            result.add(toDoc(row));
        }
        return result;
    }

    /** 同文件夹内按内容哈希查重：命中返回 doc_id（EX-13 重复内容口径），未命中返回 null */
    public String findByContentHash(String folderId, String contentHash) {
        List<String> ids = jdbc.queryForList(
                "SELECT doc_id FROM kb_document WHERE folder_id = ? AND content_hash = ? LIMIT 1",
                String.class, folderId, contentHash);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 同文件夹同名文档查找（替换/重名校验用）：excludeDocId 非空时排除该文档自身
     *（「同名替换」流程里旧文档自己不算同名冲突）。命中返回 doc_id，否则 null。
     */
    public String findSameName(String folderId, String fileName, String excludeDocId) {
        String sql = "SELECT doc_id FROM kb_document WHERE folder_id = ? AND file_name = ?"
                + (excludeDocId == null ? "" : " AND doc_id != ?") + " LIMIT 1";
        List<String> ids = excludeDocId == null
                ? jdbc.queryForList(sql, String.class, folderId, fileName)
                : jdbc.queryForList(sql, String.class, folderId, fileName, excludeDocId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 文件夹下的文档数（列表页徽标/删除前提示用） */
    public int countByFolder(String folderId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_document WHERE folder_id = ?", Integer.class, folderId);
        return count == null ? 0 : count;
    }

    // ========== 状态与版本 ==========

    /**
     * 推进解析状态（解析任务专用）：status 必须是五状态之一；解析失败时 parseError
     * 必填（PRD 5.2，写原因码与摘要）；成功时传 null 并写入 chunk_count。
     * 文档不存在抛 IAE。
     */
    public void markStatus(String docId, String status, String parseError, int chunkCount) {
        if (!ALL_STATUS.contains(status)) {
            throw new IllegalArgumentException("未知解析状态：" + status);
        }
        if (STATUS_FAILED.equals(status)
                && (parseError == null || parseError.trim().isEmpty())) {
            throw new IllegalArgumentException("解析失败必须提供失败原因");
        }
        requireExists(docId);
        jdbc.update("UPDATE kb_document SET parse_status = ?, parse_error = ?, chunk_count = ?,"
                        + " updated_at = ? WHERE doc_id = ?",
                status, parseError, chunkCount, now(), docId);
    }

    /**
     * 同名替换版本推进（PRD 5.2：同名替换时 version +1，旧版本切片下线由调用方处理）。
     * 返回推进后的版本号。文档不存在抛 IAE。
     */
    public int incrementVersion(String docId) {
        requireExists(docId);
        Integer current = jdbc.queryForObject(
                "SELECT version FROM kb_document WHERE doc_id = ?", Integer.class, docId);
        int next = (current == null ? 0 : current) + 1;
        jdbc.update("UPDATE kb_document SET version = ?, updated_at = ? WHERE doc_id = ?",
                next, now(), docId);
        return next;
    }

    // ========== 切片元数据（双写 Qdrant 的 SQLite 侧）==========

    /**
     * 全量替换文档切片元数据（解析成功后落引用核对字段）：先删后插包在同一事务，
     * 中途失败整体回滚不留半态。文本与 locator 与 Qdrant payload 双写一致（设计裁定）。
     */
    public void replaceChunkMeta(String docId, List<KbChunkMeta> chunks) {
        requireExists(docId);
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM kb_chunk_meta WHERE doc_id = ?", docId);
            if (chunks != null) {
                for (KbChunkMeta chunk : chunks) {
                    jdbc.update("INSERT INTO kb_chunk_meta(doc_id, seq, locator_type, locator, text, ocr_flag)"
                                    + " VALUES (?, ?, ?, ?, ?, ?)",
                            docId, chunk.getSeq(), chunk.getLocatorType(), chunk.getLocator(),
                            chunk.getText(), chunk.isOcrFlag() ? 1 : 0);
                }
            }
        });
    }

    /** 文档的切片元数据列表（按 seq 升序；引用逐字核对的数据源之一） */
    public List<KbChunkMeta> listChunkMeta(String docId) {
        List<KbChunkMeta> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT seq, locator_type, locator, text, ocr_flag FROM kb_chunk_meta"
                        + " WHERE doc_id = ? ORDER BY seq", docId)) {
            result.add(new KbChunkMeta(
                    ((Number) row.get("seq")).intValue(),
                    (String) row.get("text"),
                    (String) row.get("locator_type"),
                    (String) row.get("locator"),
                    row.get("ocr_flag") != null && ((Number) row.get("ocr_flag")).intValue() != 0));
        }
        return result;
    }

    // ========== 删除 ==========

    /**
     * 删除文档并级联删切片元数据，返回原始文件相对路径（kb/{folderId}/{docId}/）
     * 供调用方删物理文件；Qdrant 向量删除同样由调用方按 doc_id 执行。
     * 文档不存在抛 IAE「文档不存在」。
     */
    public String delete(String docId) {
        Map<String, Object> doc = get(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在：" + docId);
        }
        String folderId = (String) doc.get("folderId");
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM kb_chunk_meta WHERE doc_id = ?", docId);
            jdbc.update("DELETE FROM kb_document WHERE doc_id = ?", docId);
            jdbc.update("UPDATE kb_folder SET doc_count ="
                    + " CASE WHEN doc_count > 0 THEN doc_count - 1 ELSE 0 END,"
                    + " updated_at = ? WHERE folder_id = ?", now(), folderId);
        });
        return FILE_PATH_PREFIX + "/" + folderId + "/" + docId + "/";
    }

    // ========== 内部 ==========

    /** 文档必须存在，否则抛 IAE（统一中文消息） */
    private void requireExists(String docId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_document WHERE doc_id = ?", Integer.class, docId);
        if (count == null || count == 0) {
            throw new IllegalArgumentException("文档不存在：" + docId);
        }
    }

    /** snake_case 行 → camelCase Map（列表/详情接口统一口径） */
    private static Map<String, Object> toDoc(Map<String, Object> row) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("docId", row.get("doc_id"));
        doc.put("folderId", row.get("folder_id"));
        doc.put("fileName", row.get("file_name"));
        doc.put("fileType", row.get("file_type"));
        doc.put("fileSize", row.get("file_size"));
        doc.put("contentHash", row.get("content_hash"));
        doc.put("parseStatus", row.get("parse_status"));
        doc.put("parseError", row.get("parse_error"));
        doc.put("chunkCount", row.get("chunk_count"));
        doc.put("uploadedBy", row.get("uploaded_by"));
        doc.put("version", row.get("version"));
        doc.put("sourceType", row.get("source_type"));
        doc.put("sourceMessageId", row.get("source_message_id"));
        doc.put("visionSummary", row.get("vision_summary"));
        doc.put("createdAt", row.get("created_at"));
        doc.put("updatedAt", row.get("updated_at"));
        return doc;
    }

    /** 生成 doc_id：doc_ 前缀 + 8 位随机 hex，撞主键重试（参照 RoleStore 模式） */
    private String generateId(String prefix) {
        String chars = "0123456789abcdef";
        for (int i = 0; i < MAX_ID_RETRY; i++) {
            StringBuilder sb = new StringBuilder(prefix);
            for (int j = 0; j < 8; j++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            String id = sb.toString();
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_document WHERE doc_id = ?", Integer.class, id);
            if (count == null || count == 0) {
                return id;
            }
        }
        throw new IllegalStateException("生成文档 id 失败，请重试");
    }

    /** 当前时间（yyyy-MM-dd HH:mm，与 Environment 一致） */
    private static String now() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now());
    }
}
