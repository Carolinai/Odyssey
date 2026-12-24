package org.odyssey.store.kb;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 知识库文件夹存储（AI 知识库 B1 Task 4）：kb_folder 表
 * （DDL 见 KbSchemaInitializer，构造器内幂等建表）。
 *
 * <p>口径（PRD 5.1）：
 * <ul>
 *   <li>名称 1-50 字、不含 / \ : * ? " &lt; &gt; |、同一父级下不重名，
 *       违反抛 IllegalArgumentException（中文消息，接口层转 400）；</li>
 *   <li>层级上限 3 层：根层（parent_id 空）= 第 1 层，第 3 层下再建子级拒绝；</li>
 *   <li>删除 = 级联：整个子树（含子文件夹）连同其全部文档元数据与切片元数据一并删除，
 *       返回被删 docId 列表——物理文件与 Qdrant 向量删除由调用方按该列表执行
 *       （拆分原因：Store 层不碰文件系统与外部向量库）；</li>
 *   <li>doc_count 字段由 KbDocumentStore 在文档增删时实时维护，本表只读不写该列。</li>
 * </ul>
 */
@Repository
public class KbFolderStore {

    /** 文件夹名称最大长度（PRD 5.1：1-50 字符） */
    public static final int MAX_NAME_LENGTH = 50;

    /** 名称非法字符（PRD 5.1：/ \ : * ? " < > |） */
    private static final Pattern INVALID_NAME = Pattern.compile("[\\\\/:*?\"<>|]");

    /** 层级上限（PRD 5.1 建议值 3 层） */
    public static final int MAX_DEPTH = 3;

    /** id 生成重试上限（撞主键概率可忽略，仅防御性兜底） */
    private static final int MAX_ID_RETRY = 5;

    private final JdbcTemplate jdbc;
    /** 级联删除复用文档删除（含 chunk_meta 级联与 doc_count 维护） */
    private final KbDocumentStore docStore;
    /** 编程式事务：子树级联删除多写操作原子封装（项目模式，见 RoleStore 类注释） */
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public KbFolderStore(JdbcTemplate jdbc, KbDocumentStore docStore, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.docStore = docStore;
        this.tx = tx;
        // 构造器内幂等建表：测试与生产两侧统一走这一条路
        new KbSchemaInitializer(jdbc).ensureTables();
    }

    // ========== 新建 ==========

    /**
     * 建文件夹：校验名称（非空 1-50 字、无非法字符）、上级存在、层级 ≤3、同级不重名，
     * 任一违反抛 IllegalArgumentException（中文消息）。返回生成的 folder_id。
     *
     * @param parentId 上级文件夹 id，null 或空串表示建在根层
     * @param ownerId  创建者账号（当前登录人）
     */
    public String create(String name, String parentId, String ownerId) {
        String trimmed = validateName(name);
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("创建人不能为空");
        }
        boolean hasParent = parentId != null && !parentId.trim().isEmpty();
        if (hasParent) {
            Map<String, Object> parent = get(parentId);
            if (parent == null) {
                throw new IllegalArgumentException("上级文件夹不存在：" + parentId);
            }
            // 层级校验：上级链深已达 3 层时，再建子级就是第 4 层，拒绝
            if (depthOf(parentId) >= MAX_DEPTH) {
                throw new IllegalArgumentException("文件夹层级不能超过 " + MAX_DEPTH + " 层");
            }
        }
        if (sameNameExists(trimmed, hasParent ? parentId : null, null)) {
            throw new IllegalArgumentException("同级文件夹名称已存在：" + trimmed);
        }
        String folderId = generateId();
        String now = now();
        jdbc.update("INSERT INTO kb_folder(folder_id, name, parent_id, owner_id, doc_count,"
                        + " created_at, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                folderId, trimmed, hasParent ? parentId : null, ownerId.trim(), now, now);
        return folderId;
    }

    // ========== 改名 ==========

    /**
     * 重命名：校验规则与创建一致（同级重名校验排除自身）；文件夹不存在抛 IAE。
     */
    public void rename(String folderId, String newName) {
        Map<String, Object> folder = get(folderId);
        if (folder == null) {
            throw new IllegalArgumentException("文件夹不存在：" + folderId);
        }
        String trimmed = validateName(newName);
        String parentId = (String) folder.get("parentId");
        if (sameNameExists(trimmed, parentId, folderId)) {
            throw new IllegalArgumentException("同级文件夹名称已存在：" + trimmed);
        }
        jdbc.update("UPDATE kb_folder SET name = ?, updated_at = ? WHERE folder_id = ?",
                trimmed, now(), folderId);
    }

    // ========== 查询 ==========

    /** 按 id 定位（不存在返回 null），返回 camelCase 字段 Map */
    public Map<String, Object> get(String folderId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT folder_id, name, parent_id, owner_id, doc_count, created_at, updated_at"
                        + " FROM kb_folder WHERE folder_id = ?", folderId);
        return rows.isEmpty() ? null : toFolder(rows.get(0));
    }

    /** 全量文件夹列表（B1 无 ACL 过滤；前端组树） */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT folder_id, name, parent_id, owner_id, doc_count, created_at, updated_at"
                        + " FROM kb_folder ORDER BY created_at ASC, folder_id")) {
            result.add(toFolder(row));
        }
        return result;
    }

    /** 某父级的直接子文件夹；parentId 为 null 时返回根级文件夹 */
    public List<Map<String, Object>> listChildren(String parentId) {
        String sql = "SELECT folder_id, name, parent_id, owner_id, doc_count, created_at, updated_at"
                + " FROM kb_folder WHERE " + (parentId == null ? "parent_id IS NULL" : "parent_id = ?")
                + " ORDER BY created_at ASC, folder_id";
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : parentId == null
                ? jdbc.queryForList(sql) : jdbc.queryForList(sql, parentId)) {
            result.add(toFolder(row));
        }
        return result;
    }

    /** 文件夹下的文档数（kb_document 实时计数，非快照字段） */
    public int countDocs(String folderId) {
        return docStore.countByFolder(folderId);
    }

    // ========== 删除 ==========

    /**
     * 被级联删除的文档定位：docId 供调用方删 Qdrant 向量与回显，
     * folderId 供调用方删物理文件目录（kb/{folderId}/{docId}/）——
     * 子树级联删除时文档分属不同子文件夹，只返回 docId 无法定位落盘目录。
     */
    public static final class DeletedDoc {
        private final String folderId;
        private final String docId;

        DeletedDoc(String folderId, String docId) {
            this.folderId = folderId;
            this.docId = docId;
        }

        public String getFolderId() {
            return folderId;
        }

        public String getDocId() {
            return docId;
        }
    }

    /**
     * 删除文件夹（级联整个子树）：子文件夹、全部文档元数据与切片元数据一并删除，
     * 返回被删文档的 (folderId, docId) 定位列表——调用方凭该列表删物理文件
     * （kb/{folderId}/{docId}/）与 Qdrant 向量（按 doc_id 过滤删除）。文件夹不存在抛 IAE。
     */
    public List<DeletedDoc> delete(String folderId) {
        Map<String, Object> folder = get(folderId);
        if (folder == null) {
            throw new IllegalArgumentException("文件夹不存在：" + folderId);
        }
        // 子树文件夹（含自身），逐层下探收集
        List<String> folderIds = new ArrayList<>();
        collectSubtree(folderId, folderIds);
        // 被删文档清单（连同所属 folderId 返回，供调用方清文件与向量）
        List<DeletedDoc> docs = new ArrayList<>();
        List<String> docIds = new ArrayList<>();
        for (String fid : folderIds) {
            for (Map<String, Object> doc : docStore.listByFolder(fid)) {
                String docId = (String) doc.get("docId");
                docs.add(new DeletedDoc(fid, docId));
                docIds.add(docId);
            }
        }
        // 级联删除包在同一事务（中途失败不删一半）
        tx.executeWithoutResult(status -> {
            for (String docId : docIds) {
                jdbc.update("DELETE FROM kb_chunk_meta WHERE doc_id = ?", docId);
                jdbc.update("DELETE FROM kb_document WHERE doc_id = ?", docId);
            }
            for (String fid : folderIds) {
                jdbc.update("DELETE FROM kb_folder WHERE folder_id = ?", fid);
            }
        });
        return docs;
    }

    // ========== 内部 ==========

    /** 名称校验：非空、≤50 字、无非法字符，返回 trim 后的名称（违反抛 IAE 中文消息） */
    private static String validateName(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("文件夹名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("文件夹名称不能超过 " + MAX_NAME_LENGTH
                    + " 字（当前 " + trimmed.length() + " 字）");
        }
        if (INVALID_NAME.matcher(trimmed).find()) {
            throw new IllegalArgumentException("文件夹名称含有非法字符：" + trimmed);
        }
        return trimmed;
    }

    /** 同级重名检查：parentId 为 null 表示根级；excludeFolderId 非空时排除自身（改名用） */
    private boolean sameNameExists(String name, String parentId, String excludeFolderId) {
        Integer count = parentId == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM kb_folder WHERE name = ?"
                        + " AND parent_id IS NULL" + (excludeFolderId == null ? "" : " AND folder_id != ?"),
                        Integer.class, excludeFolderId == null
                                ? new Object[]{name} : new Object[]{name, excludeFolderId})
                : jdbc.queryForObject("SELECT COUNT(*) FROM kb_folder WHERE name = ? AND parent_id = ?"
                        + (excludeFolderId == null ? "" : " AND folder_id != ?"),
                        Integer.class, excludeFolderId == null
                                ? new Object[]{name, parentId} : new Object[]{name, parentId, excludeFolderId});
        return count != null && count > 0;
    }

    /** 文件夹链深（根层 = 1）：沿 parent_id 上溯计数，孤儿链（父级缺失）按当前层算 */
    private int depthOf(String folderId) {
        int depth = 1;
        String cur = folderId;
        while (depth < MAX_DEPTH + 10) { // 防御性上限，环链不至于死循环
            Map<String, Object> node = get(cur);
            if (node == null) {
                break;
            }
            String parent = (String) node.get("parentId");
            if (parent == null) {
                break;
            }
            depth++;
            cur = parent;
        }
        return depth;
    }

    /** 递归收集子树文件夹 id（含自身，先父后子） */
    private void collectSubtree(String folderId, List<String> out) {
        out.add(folderId);
        for (Map<String, Object> child : listChildren(folderId)) {
            collectSubtree((String) child.get("folderId"), out);
        }
    }

    /** snake_case 行 → camelCase Map（列表/树接口统一口径） */
    private static Map<String, Object> toFolder(Map<String, Object> row) {
        Map<String, Object> folder = new LinkedHashMap<>();
        folder.put("folderId", row.get("folder_id"));
        folder.put("name", row.get("name"));
        folder.put("parentId", row.get("parent_id"));
        folder.put("ownerId", row.get("owner_id"));
        folder.put("docCount", row.get("doc_count"));
        folder.put("createdAt", row.get("created_at"));
        folder.put("updatedAt", row.get("updated_at"));
        return folder;
    }

    /** 生成 folder_id：fld_ 前缀 + 8 位随机 hex，撞主键重试（参照 RoleStore 模式） */
    private String generateId() {
        String chars = "0123456789abcdef";
        for (int i = 0; i < MAX_ID_RETRY; i++) {
            StringBuilder sb = new StringBuilder("fld_");
            for (int j = 0; j < 8; j++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            String id = sb.toString();
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_folder WHERE folder_id = ?", Integer.class, id);
            if (count == null || count == 0) {
                return id;
            }
        }
        throw new IllegalStateException("生成文件夹 id 失败，请重试");
    }

    /** 当前时间（yyyy-MM-dd HH:mm，与 Environment 一致） */
    private static String now() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now());
    }
}
