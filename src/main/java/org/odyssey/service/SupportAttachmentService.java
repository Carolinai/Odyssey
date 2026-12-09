package org.odyssey.service;

import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.ArchiveException;
import org.apache.commons.compress.archivers.ArchiveInputStream;
import org.apache.commons.compress.archivers.ArchiveStreamFactory;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.apache.poi.xslf.extractor.XSLFPowerPointExtractor;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.extractor.XSSFExcelExtractor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.odyssey.config.OdysseyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.file.DirectoryStream;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 智能支持附件上传服务（spec-smart-support-m1 Task 3）。
 *
 * 存储布局（相对 data-dir）：
 *   data/support/{sessionId}/{uuid}/原始文件名          —— 原始上传文件
 *   data/support/{sessionId}/{uuid}/{uuid}-files/...    —— 归档解包产物
 *   data/support/{sessionId}/{uuid}/{uuid}.txt          —— office 提取文本
 *
 * 安全点：
 * - zip-slip：归档逐条目校验，规范化后必须仍落在解包根内，违例抛 IllegalArgumentException 拒绝整个包；
 * - 解包条目总数 ≤2000、总解压字节 ≤1GB，超限同样拒绝整个包（archive bomb 靠总字节上限兜底）；
 * - 上传文件名只取基名，杜绝原始文件名携带路径。
 */
@Service
public class SupportAttachmentService {

    private static final Logger log = LoggerFactory.getLogger(SupportAttachmentService.class);

    /** 单个附件上传大小上限（multipart 全局已配 200MB，这里按业务再收口到 100MB） */
    private static final long MAX_UPLOAD_SIZE = 100L * 1024 * 1024;

    /** 归档解包条目总数上限 */
    private static final int MAX_ARCHIVE_ENTRIES = 2000;

    /** 归档解压总字节上限（1GB），archive bomb 靠它兜底 */
    private static final long MAX_EXTRACT_BYTES = 1L << 30;

    /** manifest head 预览的最大字符数 */
    private static final int HEAD_CHARS = 200;

    /** search 命中行文本的最大字符数（超长截断） */
    private static final int SEARCH_LINE_MAX = 300;

    /** kind 取值 */
    public static final String KIND_ARCHIVE = "archive";
    public static final String KIND_OFFICE = "office";
    public static final String KIND_TEXT = "text";
    public static final String KIND_IMAGE = "image";

    /** 归档扩展名（tar.gz/tgz/tar.bz2/tar.xz 按 compound 后缀整体判断） */
    private static final String[] ARCHIVE_SUFFIXES = {
            ".zip", ".7z", ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tar.xz"};

    /** 只支持 OOXML（docx/pptx/xlsx）；doc/ppt/xls 旧格式拒收 */
    private static final String[] OFFICE_SUFFIXES = {".docx", ".pptx", ".xlsx"};

    /** 旧版 office 扩展名：单独提示 */
    private static final Set<String> OLD_OFFICE_EXTS = new HashSet<>(Arrays.asList("doc", "ppt", "xls"));

    /** 图片扩展名：拒收并提示走 /api/images */
    private static final Set<String> IMAGE_EXTS = new HashSet<>(Arrays.asList(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "ico"));

    /** 纯文本白名单：直接落盘供 agent 按行读取 */
    private static final Set<String> TEXT_EXTS = new HashSet<>(Arrays.asList(
            "txt", "log", "md", "json", "xml", "yaml", "yml", "csv", "properties",
            "conf", "ini", "sh", "bat", "sql", "java", "py", "html", "htm"));

    private final OdysseyProperties properties;

    public SupportAttachmentService(OdysseyProperties properties) {
        this.properties = properties;
    }

    /**
     * 存储上传附件并按类型处理。
     *
     * @return {name, uuid, kind, files}
     *         name=原始文件名；uuid=本次落盘目录名；kind=archive/office/text；
     *         files=归档解包产物相对路径列表（相对 {uuid}-files/）或 office 提取文本文件名 ["{uuid}.txt"]，纯文本为空列表
     * @throws IllegalArgumentException 文件为空 / 超限 / 类型不支持 / 归档含越界条目或超解包上限
     */
    public Map<String, Object> store(long sessionId, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件为空");
        }
        if (file.getSize() > MAX_UPLOAD_SIZE) {
            throw new IllegalArgumentException("附件不能超过 100MB");
        }
        String original = sanitizeName(file.getOriginalFilename());
        String lower = original.toLowerCase(Locale.ROOT);
        String kind = classifyKind(lower);

        // 本次附件的独立工作目录：data/support/{sessionId}/{uuid}
        Path workDir = sessionDir(sessionId).resolve(UUID.randomUUID().toString());
        Files.createDirectories(workDir);
        try {
            // 原始文件落盘
            Path saved = workDir.resolve(original);
            file.transferTo(saved.toAbsolutePath().toFile());

            List<String> files;
            if (KIND_ARCHIVE.equals(kind)) {
                files = extractArchive(saved, lower, workDir);
            } else if (KIND_OFFICE.equals(kind)) {
                files = extractOffice(saved, lower, workDir);
            } else {
                // 纯文本：原文件即可读，无派生产物
                files = new ArrayList<>();
            }

            Map<String, Object> result = new HashMap<>();
            result.put("name", original);
            result.put("uuid", workDir.getFileName().toString());
            result.put("kind", kind);
            result.put("files", files);
            return result;
        } catch (IOException | RuntimeException e) {
            // 校验/解包/解析失败：拒绝整个包，清理已产生的半成品目录
            deleteRecursively(workDir);
            throw e;
        }
    }

    /**
     * 会话附件清单：遍历 data/support/{sessionId}/ 下所有常规文件。
     *
     * @return 每个文件 {path（相对会话附件根，'/' 分隔）, sizeBytes, head（前 200 字符）}，按 path 排序
     */
    public List<Map<String, Object>> manifest(long sessionId) throws IOException {
        Path root = sessionDir(sessionId);
        if (!Files.isDirectory(root)) {
            return new ArrayList<>();
        }
        List<Path> files = new ArrayList<>();
        Files.walk(root).filter(Files::isRegularFile).forEach(files::add);
        // 按 path 排序，保证输出稳定
        files.sort(Comparator.comparing(root::relativize));
        List<Map<String, Object>> result = new ArrayList<>();
        for (Path file : files) {
            Map<String, Object> item = new HashMap<>();
            item.put("path", toSlash(root.relativize(file)));
            item.put("sizeBytes", Files.size(file));
            item.put("head", head(file));
            result.add(item);
        }
        return result;
    }

    /**
     * 按行读取会话附件根内的文本文件，返回 1-based 行号文本（格式 "行号: 内容"）。
     * 流式按行读取，不整读大文件。
     *
     * @throws IllegalArgumentException path 为空、越界（../ 或绝对路径）或文件不存在
     */
    public String read(long sessionId, String path, int startLine, int maxLines) throws IOException {
        Path target = resolveWithin(sessionDir(sessionId), path);
        if (!Files.isRegularFile(target)) {
            throw new IllegalArgumentException("文件不存在：" + path);
        }
        if (startLine < 1) {
            startLine = 1;
        }
        if (maxLines < 1) {
            maxLines = 500;
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = Files.newBufferedReader(target, StandardCharsets.UTF_8)) {
            String line;
            int no = 0;
            while ((line = reader.readLine()) != null) {
                no++;
                if (no < startLine) {
                    continue;
                }
                if (no >= startLine + maxLines) {
                    break;
                }
                sb.append(no).append(": ").append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 在会话附件根内的文本文件中按关键词逐行搜索（支持工具 read_attachment 的 search 用）。
     * 流式 BufferedReader 逐行扫描，单遍顺序 IO，大文件不整读入内存。
     *
     * @return 最多 maxHits 条「行号:行文本」（行文本超长截断到 300 字符）
     * @throws IllegalArgumentException path 为空、越界、文件不存在，或 keyword 为空
     */
    public List<String> search(long sessionId, String path, String keyword, int maxHits) throws IOException {
        Path target = resolveWithin(sessionDir(sessionId), path);
        if (!Files.isRegularFile(target)) {
            throw new IllegalArgumentException("文件不存在：" + path);
        }
        if (keyword == null || keyword.trim().isEmpty()) {
            throw new IllegalArgumentException("keyword 不能为空");
        }
        if (maxHits < 1) {
            maxHits = 50;
        }
        List<String> hits = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(target, StandardCharsets.UTF_8)) {
            String line;
            int no = 0;
            // 命中数到上限即停，不必扫完剩余行
            while (hits.size() < maxHits && (line = reader.readLine()) != null) {
                no++;
                if (line.contains(keyword)) {
                    String text = line.length() > SEARCH_LINE_MAX ? line.substring(0, SEARCH_LINE_MAX) : line;
                    hits.add(no + ":" + text);
                }
            }
        }
        return hits;
    }

    /**
     * 按 uuid（可只给前缀）定位单个附件目录，返回其元数据。
     *
     * @return {name, uuid, kind, files, relPath}
     *         name=原始文件名；uuid=附件目录名（补全后的完整 uuid）；
     *         kind=image/archive/office/text；files=与 store 返回同语义的派生产物列表；
     *         relPath=附件目录相对会话附件根的路径（即目录名本身，作为读文件路径前缀）
     * @throws IllegalArgumentException uuid 为空或会话附件根下无匹配目录
     */
    public Map<String, Object> lookup(long sessionId, String uuid) throws IOException {
        if (uuid == null || uuid.trim().isEmpty()) {
            throw new IllegalArgumentException("附件 uuid 不能为空");
        }
        Path root = sessionDir(sessionId);
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("附件不存在：" + uuid);
        }
        // 前缀匹配定位附件目录（同一会话内 uuid 前缀唯一，取首个命中）
        Path found = null;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path p : stream) {
                if (Files.isDirectory(p) && p.getFileName().toString().startsWith(uuid)) {
                    found = p;
                    break;
                }
            }
        }
        if (found == null) {
            throw new IllegalArgumentException("附件不存在：" + uuid);
        }
        // 后续 lambda 要引用，取一个不再变更的引用（满足有效 final）
        final Path dir = found;
        String dirName = dir.getFileName().toString();

        // 收集目录内全部常规文件的相对路径（'/' 分隔，相对附件目录本身）
        List<String> allFiles = new ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile)
                    .forEach(p -> allFiles.add(toSlash(dir.relativize(p))));
        }

        // 原始文件：附件目录根下、不等于 {uuid}.txt 提取文本的第一个文件
        String name = null;
        for (String f : allFiles) {
            if (!f.contains("/") && !f.equals(dirName + ".txt")) {
                name = f;
                break;
            }
        }

        // kind 判定：与 store 的落盘产物一一对应（图片目录为保留形态，store 当前不产出）
        String kind;
        if (name != null && IMAGE_EXTS.contains(extOf(name.toLowerCase(Locale.ROOT)))) {
            kind = KIND_IMAGE;
        } else if (allFiles.contains(dirName + ".txt")) {
            kind = KIND_OFFICE;
        } else if (Files.isDirectory(dir.resolve(dirName + "-files"))) {
            kind = KIND_ARCHIVE;
        } else {
            kind = KIND_TEXT;
        }

        // files 按 store 返回语义：office 为提取文本文件名，archive 为解包产物（带 -files/ 前缀），其余为空
        List<String> files = new ArrayList<>();
        if (KIND_OFFICE.equals(kind)) {
            files.add(dirName + ".txt");
        } else if (KIND_ARCHIVE.equals(kind)) {
            String prefix = dirName + "-files/";
            for (String f : allFiles) {
                if (f.startsWith(prefix)) {
                    files.add(f);
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("uuid", dirName);
        result.put("kind", kind);
        result.put("files", files);
        result.put("relPath", dirName);
        return result;
    }

    /**
     * 读取会话附件根内文件的原始字节（图片附件转 base64 传 AI 用）。
     *
     * @throws IllegalArgumentException path 越界或文件不存在
     */
    public byte[] readFile(long sessionId, String path) throws IOException {
        Path target = resolveWithin(sessionDir(sessionId), path);
        if (!Files.isRegularFile(target)) {
            throw new IllegalArgumentException("文件不存在：" + path);
        }
        return Files.readAllBytes(target);
    }

    /** 删除整个会话附件目录（删除会话时用，尽力而为，失败不影响主流程） */
    public void deleteAll(long sessionId) {
        deleteRecursively(sessionDir(sessionId));
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 会话附件根目录：{data-dir}/data/support/{sessionId} */
    private Path sessionDir(long sessionId) {
        return Paths.get(properties.getDataDir(), "data", "support", String.valueOf(sessionId))
                .toAbsolutePath().normalize();
    }

    /** 文件名白名单分类，不支持的类型抛 IllegalArgumentException（含图片/旧 office 的专属提示） */
    private String classifyKind(String lowerName) {
        for (String suffix : ARCHIVE_SUFFIXES) {
            if (lowerName.endsWith(suffix)) {
                return KIND_ARCHIVE;
            }
        }
        for (String suffix : OFFICE_SUFFIXES) {
            if (lowerName.endsWith(suffix)) {
                return KIND_OFFICE;
            }
        }
        String ext = extOf(lowerName);
        if (IMAGE_EXTS.contains(ext)) {
            throw new IllegalArgumentException("图片请通过 /api/images 上传");
        }
        if (OLD_OFFICE_EXTS.contains(ext)) {
            throw new IllegalArgumentException("旧版 office 格式（doc/ppt/xls）暂不支持，请另存为 docx/pptx/xlsx 后上传");
        }
        if (TEXT_EXTS.contains(ext)) {
            return KIND_TEXT;
        }
        throw new IllegalArgumentException("不支持的附件类型：." + ext);
    }

    /** 原始文件名清洗：只取基名，去空、去 ".."/"."，防原始文件名携带路径 */
    private String sanitizeName(String original) {
        if (original == null || original.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少原始文件名");
        }
        // 统一两种分隔符后取基名
        int slash = Math.max(original.lastIndexOf('/'), original.lastIndexOf('\\'));
        String base = slash >= 0 ? original.substring(slash + 1) : original;
        base = base.trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base) || base.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法的文件名：" + original);
        }
        return base;
    }

    /** 取最后一个 '.' 后的扩展名（已小写），无扩展名返回空串 */
    private String extOf(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        return dot < 0 ? "" : lowerName.substring(dot + 1);
    }

    // ------------------------------------------------------------------
    // 归档解包
    // ------------------------------------------------------------------

    /**
     * 解包归档到 {workDir}/{uuid}-files/ 下，返回解包产物相对路径列表（相对 {uuid} 工作目录，
     * 带 "{uuid}-files/" 前缀，'/' 分隔，与 manifest 路径的 "{uuid}/" 前缀衔接一致）。
     * zip-slip：逐条目规范化校验必须仍落在解包根内，违例抛 IllegalArgumentException 拒绝整个包。
     */
    private List<String> extractArchive(Path archive, String lowerName, Path workDir) throws IOException {
        Path extractRoot = workDir.resolve(workDir.getFileName().toString() + "-files");
        Files.createDirectories(extractRoot);
        List<String> files = new ArrayList<>();
        // 可变计数器（Java 8 无原子 Integer 容器简化写法，用单元素数组）
        long[] totalBytes = {0};
        int[] entryCount = {0};

        if (lowerName.endsWith(".7z")) {
            // 7z 不支持流式输入，只能走随机访问的 SevenZFile
            try (SevenZFile sevenZ = new SevenZFile(archive.toFile())) {
                SevenZArchiveEntry entry;
                while ((entry = sevenZ.getNextEntry()) != null) {
                    extractEntry(sevenZ.getInputStream(entry), entry.getName(), entry.isDirectory(),
                            extractRoot, files, totalBytes, entryCount);
                }
            }
        } else {
            try (ArchiveInputStream in = openArchive(archive, lowerName)) {
                ArchiveEntry entry;
                while ((entry = in.getNextEntry()) != null) {
                    extractEntry(in, entry.getName(), entry.isDirectory(),
                            extractRoot, files, totalBytes, entryCount);
                }
            }
        }
        return files;
    }

    /**
     * 按扩展名打开归档流；tar.{gz,bz2,xz} 先过解压器再进 tar 流。
     * commons-compress 的 CompressorException/ArchiveException 是受检异常，
     * 在此包装为 IllegalArgumentException（→400），损坏/伪装归档不产生 500。
     */
    private ArchiveInputStream openArchive(Path archive, String lowerName) throws IOException {
        InputStream raw = new BufferedInputStream(Files.newInputStream(archive));
        try {
            if (lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")) {
                raw = new CompressorStreamFactory().createCompressorInputStream(CompressorStreamFactory.GZIP, raw);
            } else if (lowerName.endsWith(".tar.bz2")) {
                raw = new CompressorStreamFactory().createCompressorInputStream(CompressorStreamFactory.BZIP2, raw);
            } else if (lowerName.endsWith(".tar.xz")) {
                raw = new CompressorStreamFactory().createCompressorInputStream(CompressorStreamFactory.XZ, raw);
            }
            // zip 用流式 ZipArchiveInputStream：名称校验由本服务自己做，不依赖中央目录
            return new ArchiveStreamFactory().createArchiveInputStream(raw);
        } catch (CompressorException | ArchiveException e) {
            // 解压器/归档器无法识别：按 400 业务错误返回
            log.info("归档流打开失败：{}", archive.getFileName(), e);
            throw new IllegalArgumentException("归档文件无法识别或已损坏：" + e.getMessage());
        }
    }

    /**
     * 提取单个归档条目：zip-slip 校验 + 条目数/总字节上限校验，全部通过才落盘。
     *
     * @param in 条目内容流（7z 时为 sevenZ.getInputStream(entry)，其余为归档流本身）
     */
    private void extractEntry(InputStream in, String entryName, boolean isDirectory,
                              Path extractRoot, List<String> files,
                              long[] totalBytes, int[] entryCount) throws IOException {
        // 统一分隔符，Windows 反斜杠条目名同样按路径处理
        String name = entryName.replace('\\', '/');
        Path target = extractRoot.resolve(name).normalize();
        // zip-slip 核心校验：规范化后必须仍在解包根内（绝对路径条目 resolve 后同样越界）
        if (!target.startsWith(extractRoot)) {
            throw new IllegalArgumentException("压缩包含路径越界条目，已拒绝整个包：" + entryName);
        }
        if (++entryCount[0] > MAX_ARCHIVE_ENTRIES) {
            throw new IllegalArgumentException("归档解包条目数超过 " + MAX_ARCHIVE_ENTRIES + "，已拒绝整个包");
        }
        if (isDirectory) {
            Files.createDirectories(target);
            return;
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(target))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                totalBytes[0] += n;
                if (totalBytes[0] > MAX_EXTRACT_BYTES) {
                    throw new IllegalArgumentException("归档解压总字节超过 1GB 上限，已拒绝整个包");
                }
                out.write(buf, 0, n);
            }
        }
        // 相对 {uuid} 工作目录（解包根的父目录），即带 "{uuid}-files/" 前缀
        files.add(toSlash(extractRoot.getParent().relativize(target)));
    }

    // ------------------------------------------------------------------
    // office 文本提取
    // ------------------------------------------------------------------

    /**
     * 提取 OOXML 文档纯文本写入 {workDir}/{uuid}.txt，返回该文件名列表。
     * 只支持 docx/pptx/xlsx；解析失败按 IllegalArgumentException（400）返回。
     */
    private List<String> extractOffice(Path file, String lowerName, Path workDir) throws IOException {
        String text;
        try {
            if (lowerName.endsWith(".docx")) {
                try (XWPFDocument doc = new XWPFDocument(new BufferedInputStream(Files.newInputStream(file)));
                     XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
                    text = extractor.getText();
                }
            } else if (lowerName.endsWith(".pptx")) {
                try (XMLSlideShow ppt = new XMLSlideShow(new BufferedInputStream(Files.newInputStream(file)));
                     XSLFPowerPointExtractor extractor = new XSLFPowerPointExtractor(ppt)) {
                    text = extractor.getText();
                }
            } else {
                try (XSSFWorkbook workbook = new XSSFWorkbook(new BufferedInputStream(Files.newInputStream(file)));
                     XSSFExcelExtractor extractor = new XSSFExcelExtractor(workbook)) {
                    text = extractor.getText();
                }
            }
        } catch (IOException | RuntimeException e) {
            // POI 对损坏/伪装文件抛各种异常，统一按 400 业务错误返回
            log.info("office 文件解析失败：{}", file.getFileName(), e);
            throw new IllegalArgumentException("office 文件解析失败：" + e.getMessage());
        }
        Path txtPath = workDir.resolve(workDir.getFileName().toString() + ".txt");
        Files.write(txtPath, (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
        return Collections.singletonList(txtPath.getFileName().toString());
    }

    // ------------------------------------------------------------------
    // manifest / read 辅助
    // ------------------------------------------------------------------

    /** head 预览：读前若干字节（UTF-8 每字符最多 4 字节），非法字节替换，截到 200 字符 */
    private String head(Path file) throws IOException {
        int maxBytes = HEAD_CHARS * 4;
        byte[] buf;
        try (InputStream in = Files.newInputStream(file)) {
            buf = new byte[maxBytes];
            int read = 0;
            int n;
            while (read < maxBytes && (n = in.read(buf, read, maxBytes - read)) != -1) {
                read += n;
            }
            if (read < buf.length) {
                buf = Arrays.copyOf(buf, read);
            }
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        String text = decoder.decode(ByteBuffer.wrap(buf)).toString();
        return text.length() <= HEAD_CHARS ? text : text.substring(0, HEAD_CHARS);
    }

    /** 把 path 限定在 root 内：越界（../、绝对路径、NUL）抛 IllegalArgumentException */
    private Path resolveWithin(Path root, String path) {
        if (path == null || path.trim().isEmpty()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        if (path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法路径：" + path);
        }
        // 绝对路径 resolve 后会整体替换 root，normalize 后 startsWith 校验统一兜住
        Path target = root.resolve(path).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("非法路径（越界）：" + path);
        }
        return target;
    }

    /** 相对路径统一 '/' 分隔，保证 Windows/Linux 输出一致 */
    private String toSlash(Path path) {
        String s = path.toString();
        return s.replace('\\', '/');
    }

    /** 递归删除目录（失败静默，只用于半成品清理） */
    private void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                    // 清理失败不影响主流程
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }
}
