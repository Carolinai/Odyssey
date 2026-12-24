package org.odyssey.api;

import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AuthService;
import org.odyssey.service.kb.KbParseTaskHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.odyssey.service.kb.QdrantClient;
import org.odyssey.store.kb.KbDocumentStore;
import org.odyssey.store.kb.KbFolderStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.MultipartConfigElement;
import javax.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.DigestInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 知识库 REST 接口（AI 知识库 B1 Task 7）：文件夹增删改查 / 多文件上传 / 文档列表 / 删除 / 重试。
 * B1 期间登录即可访问（不登记权限点，权限收紧在 B4 统一做）。
 *
 * <p>上传口径（PRD 4.1 / EX-03/04/12/13）：
 * <ul>
 *   <li>逐文件校验：扩展名白名单（EX-03）→ 大小上限（EX-04，沿用 multipart 200MB 配置）→
 *       文件名合法（防路径穿越）；单个文件被拒不拖累其余文件（PRD EX-03：其余正常入库），
 *       全部文件都被拒时整体 400；</li>
 *   <li>SHA-256 内容查重（EX-13）：同文件夹 hash 命中且未确认 → 返回 duplicated 标记不入库；
 *       同名不同内容且未确认 → 返回 same_name 标记供前端确认；</li>
 *   <li>replaceSameName=true（前端确认「仍导入」）→ 走替换语义：旧文档级联下线，
 *       新文档入库且 version +1（同名替换计数口径，PRD 5.2）；</li>
 *   <li>通过的文件：建记录（待解析）→ 写文件到 data/kb/{folderId}/{docId}/ → 提交 kb_parse 任务；
 *       写文件失败清理半成品（EX-12：不残留文档记录与半成品目录）。</li>
 * </ul>
 *
 * <p>删除口径：级联 = SQLite 记录删（store）+ 原文件目录删 + Qdrant 向量删（PRD 第 9 章物理删除）。
 * 响应字段名 snake_case，与全站一致。
 */
@RestController
@RequestMapping("/api/kb")
public class KnowledgeBaseController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseController.class);


    /** 上传扩展名白名单（PRD 5.2 file_type 枚举 + 兼容性章节的 webp；doc/ppt 旧格式允许上传，解析失败单独呈现） */
    private static final Set<String> ALLOWED_EXTS = new HashSet<>(Arrays.asList(
            "pdf", "docx", "doc", "txt", "md", "xlsx", "xls", "csv", "pptx", "ppt",
            "png", "jpg", "jpeg", "webp"));

    private final KbFolderStore folderStore;

    private final KbDocumentStore docStore;

    private final KbParseTaskHandler parseHandler;

    private final QdrantClient qdrant;

    private final AuthService authService;

    /** 知识库文件根目录：<dataDir>/kb/ */
    private final Path kbRoot;

    /** 数据根目录（store 返回的相对路径以此为基准解析） */
    private final Path dataDir;

    /** 单文件大小上限字节数（沿用 multipart 配置，EX-04 默认 200MB；-1 = 未限制） */
    private final long maxFileSizeBytes;

    public KnowledgeBaseController(KbFolderStore folderStore, KbDocumentStore docStore,
                                   KbParseTaskHandler parseHandler, QdrantClient qdrant,
                                   AuthService authService, OdysseyProperties properties,
                                   MultipartConfigElement multipartConfig) {
        this.folderStore = folderStore;
        this.docStore = docStore;
        this.parseHandler = parseHandler;
        this.qdrant = qdrant;
        this.authService = authService;
        this.dataDir = Paths.get(properties.getDataDir());
        this.kbRoot = dataDir.resolve("kb");
        this.maxFileSizeBytes = multipartConfig == null ? -1 : multipartConfig.getMaxFileSize();
    }

    // ========== 文件夹 ==========

    /** 新建文件夹：{name, parentId?}（parentId 空为根层），校验失败 400 */
    @PostMapping("/folders")
    public Map<String, Object> createFolder(@RequestBody Map<String, Object> body,
                                            HttpServletRequest request) {
        String name = str(body.get("name"));
        String parentId = str(body.get("parentId"));
        String folderId = folderStore.create(name, parentId.isEmpty() ? null : parentId,
                authService.currentUser(request));
        return toSnake(folderStore.get(folderId));
    }

    /** 文件夹重命名：{name}，校验失败 400 */
    @PutMapping("/folders/{id}")
    public Map<String, Object> renameFolder(@PathVariable String id,
                                            @RequestBody Map<String, Object> body) {
        folderStore.rename(id, str(body.get("name")));
        return toSnake(folderStore.get(id));
    }

    /**
     * 删除文件夹（级联整个子树）：SQLite 记录由 store 事务删（返回被删文档的 folderId/docId 定位），
     * 之后逐文档删 Qdrant 向量与物理文件目录（按文档所属 folderId 定位，子文件夹文档不残留）。
     * 收尾再尽力清空整个文件夹目录（清空壳目录）。向量/文件清理失败不回滚、不掩盖删除结果：
     * 记 log.warn 并把失败 docId 放入 cleanup_failed_doc_ids 供人工核查。
     */
    @DeleteMapping("/folders/{id}")
    public Map<String, Object> deleteFolder(@PathVariable String id) {
        List<KbFolderStore.DeletedDoc> deleted = folderStore.delete(id);
        List<String> deletedDocIds = new ArrayList<>();
        List<String> cleanupFailed = new ArrayList<>();
        for (KbFolderStore.DeletedDoc doc : deleted) {
            deletedDocIds.add(doc.getDocId());
            try {
                qdrant.deleteByDoc(doc.getDocId());
                deleteRecursively(kbRoot.resolve(doc.getFolderId()).resolve(doc.getDocId()));
            } catch (RuntimeException e) {
                // 级联尽力而为：store 已删成功，外围清理失败只留痕，不掩盖删除结果
                log.warn("文档 {} 级联清理失败（文件夹删除）", doc.getDocId(), e);
                cleanupFailed.add(doc.getDocId());
            }
        }
        // 壳目录兜底清理（文档目录已在上面逐个删除；失败不另行上报）
        try {
            deleteRecursively(kbRoot.resolve(id));
        } catch (RuntimeException e) {
            log.warn("文件夹 {} 壳目录清理失败", id, e);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted_doc_ids", deletedDocIds);
        result.put("cleanup_failed_doc_ids", cleanupFailed);
        return result;
    }

    /** 全量文件夹列表（含 doc_count，前端组树） */
    @GetMapping("/folders")
    public List<Map<String, Object>> listFolders() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> folder : folderStore.list()) {
            result.add(toSnake(folder));
        }
        return result;
    }

    // ========== 文档 ==========

    /** 文件夹下的文档列表（含解析状态/切片数/parse_error/version；文件夹不存在 400） */
    @GetMapping("/folders/{id}/documents")
    public List<Map<String, Object>> listDocuments(@PathVariable String id) {
        requireFolder(id);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> doc : docStore.listByFolder(id)) {
            result.add(toSnake(doc));
        }
        return result;
    }

    /**
     * 多文件上传：multipart files[] + 可选 replaceSameName。
     * 返回逐文件结果列表（snake_case）：accepted / duplicated / same_name / rejected 四种形态，
     * 单文件被拒不拖累其余文件（PRD EX-03）；全部被拒时整体 400。
     */
    @PostMapping("/folders/{id}/documents")
    public List<Map<String, Object>> uploadDocuments(@PathVariable String id,
                                                     @RequestParam("files") List<MultipartFile> files,
                                                     @RequestParam(value = "replaceSameName",
                                                             required = false, defaultValue = "false")
                                                             boolean replaceSameName,
                                                     HttpServletRequest request) throws IOException {
        requireFolder(id);
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("上传文件列表为空");
        }
        String uploadedBy = authService.currentUser(request);
        List<Map<String, Object>> results = new ArrayList<>(files.size());
        List<String> rejectedMessages = new ArrayList<>();
        int businessRejected = 0;
        for (MultipartFile file : files) {
            Map<String, Object> item;
            try {
                item = handleOneFile(id, file, replaceSameName, uploadedBy);
            } catch (RuntimeException e) {
                // 单文件处理失败（如写盘异常）不拖累整批：半成品已在内层回收，这里标 io_error 计入逐文件结果
                String failedName = baseName(file == null ? null : file.getOriginalFilename());
                log.warn("文件 {} 上传处理失败", failedName, e);
                item = new LinkedHashMap<>();
                item.put("file_name", failedName);
                item.put("rejected", true);
                item.put("io_error", true);
                item.put("message", "文件处理失败：" + failedName);
            }
            results.add(item);
            Object rejectedMsg = item.get("message");
            boolean rejected = Boolean.TRUE.equals(item.get("rejected"));
            boolean ioError = Boolean.TRUE.equals(item.get("io_error"));
            if (rejected && rejectedMsg != null) {
                rejectedMessages.add((String) rejectedMsg);
                // io_error 属服务端处理故障（逐文件结果里可见），不计入「无可入库文件」的整体 400 判定
                if (!ioError) {
                    businessRejected++;
                }
            }
        }
        if (results.size() == businessRejected) {
            // 全部被业务校验拒绝：没有可入库的文件，整体 400（含 io_error 或部分入库时不在此列）
            throw new IllegalArgumentException(String.join("；", rejectedMessages));
        }
        return results;
    }

    /**
     * 删除文档：级联 = SQLite 记录删（先删，事务内）+ 原文件目录删 + Qdrant 向量删（PRD 第 9 章
     * 物理删除）。store 删成功后外围清理尽力而为：失败记 log.warn 并在响应带
     * cleanup_failed=true，不掩盖删除结果、不误报 500。
     */
    @DeleteMapping("/documents/{id}")
    public Map<String, Object> deleteDocument(@PathVariable String id) {
        String relPath = docStore.delete(id); // 文档不存在在此抛 IAE → 400
        boolean cleanupFailed = false;
        try {
            qdrant.deleteByDoc(id);
            deleteRecursively(dataDir.resolve(relPath));
        } catch (RuntimeException e) {
            log.warn("文档 {} 级联清理失败（向量/文件）", id, e);
            cleanupFailed = true;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("doc_id", id);
        result.put("deleted", true);
        result.put("cleanup_failed", cleanupFailed);
        return result;
    }

    /**
     * 解析重试：状态复位待解析后重新入队 kb_parse（断点续跑粒度 = 整文档重跑，Task 6 口径）。
     * 原始文件已缺失时 400（无文件可解析）。
     */
    @PostMapping("/documents/{id}/retry")
    public Map<String, Object> retryDocument(@PathVariable String id,
                                             HttpServletRequest request) {
        Map<String, Object> doc = docStore.get(id);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在：" + id);
        }
        String folderId = str(doc.get("folderId"));
        String fileName = str(doc.get("fileName"));
        Path filePath = kbRoot.resolve(folderId).resolve(id).resolve(fileName);
        if (!Files.exists(filePath)) {
            throw new IllegalArgumentException("原始文件缺失，无法重新解析：" + fileName);
        }
        // 状态复位待解析（清掉旧失败原因），随后重新入队
        docStore.markStatus(id, KbDocumentStore.STATUS_PENDING, null, 0);
        long taskId = parseHandler.submit(id, filePath.toAbsolutePath().toString(),
                fileName, null, authService.currentUser(request));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("doc_id", id);
        result.put("task_id", taskId);
        result.put("parse_status", KbDocumentStore.STATUS_PENDING);
        return result;
    }

    // ========== 单文件处理（上传口径的实现主体） ==========

    /**
     * 逐文件校验与入库：返回该文件的结果条目。
     * rejected=true 时只带 file_name/message；duplicated / same_name 命中且未确认时
     * 只带标记与已存在文档 id；通过时建记录 → 写文件 → 提交解析任务。
     */
    private Map<String, Object> handleOneFile(String folderId, MultipartFile file,
                                              boolean replaceSameName, String uploadedBy)
            throws IOException {
        Map<String, Object> item = new LinkedHashMap<>();
        String name = baseName(file == null ? null : file.getOriginalFilename());

        // 1. 基础校验：空文件 / 文件名合法 / 扩展名白名单（EX-03）/ 大小上限（EX-04）
        if (file == null || file.isEmpty()) {
            return rejected(item, name, "上传文件为空");
        }
        if (name.isEmpty()) {
            return rejected(item, name, "文件名不能为空");
        }
        if (name.contains("..")) {
            return rejected(item, name, "文件名非法（禁止路径穿越）：" + name);
        }
        String ext = extensionOf(name);
        if (!ALLOWED_EXTS.contains(ext)) {
            return rejected(item, name, "以下文件格式不支持：" + name
                    + "（支持 PDF、Word、TXT、Markdown、Excel、CSV、PPT、图片）");
        }
        if (exceedsMaxSize(file.getSize())) {
            return rejected(item, name, "文件超过大小上限（" + sizeLimitText() + "）：" + name);
        }

        // 2. 内容 SHA-256 → 同文件夹查重（EX-13）
        String hash = sha256(file);
        String dupId = docStore.findByContentHash(folderId, hash);
        String sameNameId = docStore.findSameName(folderId, name, null);
        boolean replacing = dupId != null || sameNameId != null;
        if (replacing) {
            if (!replaceSameName) {
                // 未确认：不入库，返回标记供前端弹「跳过 / 仍导入」
                item.put("file_name", name);
                if (dupId != null) {
                    item.put("duplicated", true);
                }
                if (sameNameId != null) {
                    item.put("same_name", true);
                }
                item.put("existing_doc_id", sameNameId != null ? sameNameId : dupId);
                return item;
            }
        }
        String oldDocId = replacing ? (sameNameId != null ? sameNameId : dupId) : null;

        // 3. 建记录（待解析）→ 写文件（失败清理半成品，EX-12；替换场景此时旧文档未动，失败无数据丢失）
        String docId = docStore.create(folderId, name, ext, file.getSize(), hash, uploadedBy);
        Path dir = kbRoot.resolve(folderId).resolve(docId);
        try {
            Files.createDirectories(dir);
            // transferTo 对相对路径会解析到临时目录，这里转绝对路径（与附件上传同口径）
            file.transferTo(dir.resolve(name).toAbsolutePath().toFile());
        } catch (IOException | RuntimeException e) {
            // 半成品清理尽力而为（记录可能尚不可回收），失败详情由外层统一落日志
            deleteRecursively(dir);
            try {
                docStore.delete(docId); // 半成品记录回收，doc_count 同步回退
            } catch (RuntimeException ignore) {
                // 回收失败留给对账，不掩盖原写入异常
            }
            throw new UncheckedIOException("文件写入失败：" + name,
                    e instanceof IOException ? (IOException) e : new IOException(e));
        }
        long taskId = parseHandler.submit(docId, dir.resolve(name).toAbsolutePath().toString(),
                name, null, uploadedBy);
        if (replacing) {
            // 同名替换版本口径（PRD 5.2）：新文档 version 在旧值基础上 +1（create 默认 1 → 替换后 2）
            docStore.incrementVersion(docId);
            // 新文档已入库可用，此时才级联下线旧文档（先删旧后写新会造成替换失败时的数据丢失窗口）；
            // 旧文档清理尽力而为，失败留痕不掩盖入库结果
            try {
                cascadeDeleteDocument(oldDocId);
            } catch (RuntimeException e) {
                log.warn("替换后旧文档 {} 清理失败", oldDocId, e);
                item.put("cleanup_failed_doc_id", oldDocId);
            }
        }
        item.put("file_name", name);
        item.put("doc_id", docId);
        item.put("task_id", taskId);
        item.put("parse_status", KbDocumentStore.STATUS_PENDING);
        return item;
    }

    /** 拒绝条目：带 file_name / rejected / message */
    private static Map<String, Object> rejected(Map<String, Object> item, String name, String message) {
        item.put("file_name", name);
        item.put("rejected", true);
        item.put("message", message);
        return item;
    }

    /**
     * 文档级联删除（上传替换 / 删除接口共用）：SQLite 记录与切片删（store.delete 返回相对路径）→
     * Qdrant 按 doc_id 删向量 → 原文件目录删。文档不存在抛 IAE（接口层转 400）。
     */
    private void cascadeDeleteDocument(String docId) {
        String relPath = docStore.delete(docId);
        qdrant.deleteByDoc(docId);
        deleteRecursively(dataDir.resolve(relPath));
    }

    // ========== 内部辅助 ==========

    /** 文件夹必须存在，否则抛 IAE（接口层转 400） */
    private void requireFolder(String folderId) {
        if (folderStore.get(folderId) == null) {
            throw new IllegalArgumentException("文件夹不存在：" + folderId);
        }
    }

    /** 单文件是否超大小上限（EX-04；未配置上限时不限制） */
    private boolean exceedsMaxSize(long size) {
        return maxFileSizeBytes >= 0 && size > maxFileSizeBytes;
    }

    /** 上限文案（400 提示用） */
    private String sizeLimitText() {
        if (maxFileSizeBytes < 0) {
            return "未限制";
        }
        long mb = maxFileSizeBytes / (1024 * 1024);
        return mb > 0 ? mb + " MB" : (maxFileSizeBytes / 1024) + " KB";
    }

    /** 文件内容 SHA-256（流式读取，避免大文件整载内存） */
    private static String sha256(MultipartFile file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
        try (InputStream in = file.getInputStream();
             DigestInputStream din = new DigestInputStream(in, digest)) {
            byte[] buf = new byte[8192];
            while (din.read(buf) != -1) {
                // 只为推进流，摘要由 DigestInputStream 累积
            }
        }
        StringBuilder sb = new StringBuilder(digest.getDigestLength() * 2);
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** 递归删除目录（不存在时静默跳过；与附件清理同口径） */
    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            throw new UncheckedIOException("目录删除失败：" + dir, e);
        }
    }

    /** 原始文件名的最后一段（剥掉客户端可能带的路径部分） */
    private static String baseName(String originalName) {
        if (originalName == null) {
            return "";
        }
        String name = originalName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    /** 文件名小写扩展名（无扩展名返回空串，必被白名单拒绝） */
    private static String extensionOf(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot >= 0 ? lower.substring(dot + 1) : "";
    }

    /** Map 取值转字符串（null → 空串） */
    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** store 的 camelCase Map → snake_case（响应字段名与全站一致） */
    private static Map<String, Object> toSnake(Map<String, Object> camel) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : camel.entrySet()) {
            result.put(snakeKey(e.getKey()), e.getValue());
        }
        return result;
    }

    /** camelCase → snake_case 键名转换 */
    private static String snakeKey(String key) {
        StringBuilder sb = new StringBuilder(key.length() + 4);
        for (char c : key.toCharArray()) {
            if (Character.isUpperCase(c)) {
                sb.append('_').append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
