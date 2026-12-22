package com.wms.analyzer.service;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.Attachment;
import com.wms.analyzer.repository.AttachmentRepository;
import com.wms.analyzer.util.FileTextUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 日志附件的落盘与读取。附件按会话隔离存放在 {@code data/attachments/{sessionId}/}，
 * 与代码空间完全分开，且只读不执行。
 *
 * <p><b>例外是不清理的那一类</b>：一旦某份日志真的进过某次提问的上下文，它就会被
 * {@link #pin(List)} 钉住 —— 审计行里永久挂着它的下载入口，所以 TTL 清理、删会话、删项目都绕开它。
 * 目前"不会无限增长"这条口径对这部分日志不成立，取舍见 {@code AuditService} 的附件字段注释。
 */
@Service
public class AttachmentService {

    private static final Logger log = LoggerFactory.getLogger(AttachmentService.class);

    /** 单个附件落盘上限，超过直接拒绝（避免把磁盘写满）。 */
    private static final long MAX_FILE_BYTES = 100L * 1024L * 1024L;

    /** 小于这个体积的日志直接整份读；更大的只读首尾窗口（见 {@link #textForPrompt(Attachment, int)}）。 */
    private static final long WINDOW_READ_THRESHOLD_BYTES = 512L * 1024L;

    /** 解码正文缓存最多留几条、总共多少字符（1 个字符约占 2 字节堆，1200 万字符 ≈ 24MB）。 */
    private static final int MAX_CACHED_TEXTS = 3;
    private static final long MAX_CACHED_CHARS = 12_000_000L;

    /** 编码探测结果的缓存条数上限（一条就是一个枚举引用，够用就行）。 */
    private static final int MAX_CACHED_CHARSETS = 256;

    /**
     * 一次提问的附件在审计行里最多记多少个 id。
     *
     * <p>正常一次带 1~3 个日志；这个上限只是防止"一次挂几百个附件"把审计行撑长
     * （审计行仍然是一行一条，页面按 id 回查名字）。
     */
    private static final int MAX_AUDIT_IDS = 200;

    /**
     * 已解码正文的 LRU 缓存。
     *
     * <p>为什么值得缓存：一次提问里同一份日志常被读很多遍 —— 提示词注入 1 遍，之后每次
     * {@code search_log} / {@code read_log} 又要整份读 + 拆行一遍。20MB 的日志每遍都是
     * "读盘 + 解码 + 拆成 30 万个字符串"，重复十次就是十几秒和上百 MB 的临时对象。
     * 附件落盘后<b>不再修改</b>，所以缓存永远不需要失效；上限按字符数卡住，避免把堆吃光。
     *
     * <p>只服务小日志：大日志（超过 {@link #WINDOW_READ_THRESHOLD_BYTES}）根本不是"整份读"的用法，
     * 见 {@link #forEachLine}。
     */
    private final java.util.LinkedHashMap<Long, String> textCache =
            new java.util.LinkedHashMap<Long, String>(8, 0.75f, true);

    private long cachedChars = 0L;

    /**
     * 附件编码（UTF-8 / GBK）的缓存，键是附件 id。
     *
     * <p>大日志按行扫描前必须先知道编码：{@code scan} 要顺序扫一遍才能确定，所以探到就记住。
     * 附件落盘后不再改动，缓存永不失效；上限只为别无限涨。
     */
    private final java.util.LinkedHashMap<Long, java.nio.charset.Charset> charsetCache =
            new java.util.LinkedHashMap<Long, java.nio.charset.Charset>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<Long, java.nio.charset.Charset> eldest) {
                    return size() > MAX_CACHED_CHARSETS;
                }
            };

    /** 允许的日志文本类型（按扩展名判断，未在列表中的一律拒绝）。 */
    private static final String[] ALLOWED_EXT = {
            ".log", ".txt", ".out", ".err", ".json", ".xml", ".csv", ".trace",
            ".stack", ".dump", ".md", ".yaml", ".yml", ".properties", ".sql"
    };

    /**
     * 允许上传的压缩包类型。上传时<b>当场解包</b>，把里面像日志的文本落成附件（见 {@link #extract}）。
     *
     * <p>这份名单要与前端的两处对上（`app.js` 的 `archiveExt` 与 `index.html` 的 `accept`）——
     * 前端只做体验，认不认还是以这里和 {@link #magicKind} 为准。
     *
     * <p>{@code .rar} 写在这里只是为了给出明确的拒绝理由，见 {@link #upload} —— 宁可说清"不支持"，
     * 也不要让用户拿到一句看不懂的报错：RAR5 没有可靠的纯 Java 实现（junrar 只认老的 RAR4）。
     */
    private static final String[] ARCHIVE_EXT = {
            ".zip", ".7z", ".tar", ".gz", ".tgz", ".taz", ".bz2", ".tbz", ".tbz2", ".xz", ".txz", ".rar"
    };

    /** 一个压缩包最多解出几个日志文件。 */
    private static final int MAX_ARCHIVE_FILES = 20;

    /**
     * 一个压缩包最多看多少个条目。
     *
     * <p>条目数本身也要有闸：不然一个"几百万条空条目"的包能让循环空转，
     * 而空条目不花字节预算、{@link ExtractStat#full()} 永远不为真。
     * 20 个日志的包远远用不到这个数，它只是给"恶意/异常构造的包"设个上限。
     */
    private static final int MAX_ARCHIVE_ENTRIES = 2000;

    /**
     * 从一个压缩包里读出来的总字节上限。
     *
     * <p>防的是<b>压缩炸弹</b>：100MB 的 zip 能解出上百 GB 的零字节，磁盘几分钟就满了。
     * 单文件另有 {@link #MAX_FILE_BYTES} 兜着 —— 一个管个体、一个管总量，两条都要
     * （总量按"读出来"算，连被丢掉的超限条目一起算，见 {@link ExtractStat#attemptedBytes}）。
     */
    private static final long MAX_EXTRACTED_BYTES = 200L * 1024L * 1024L;

    /**
     * 压缩包最多解两层（包里套包）。
     *
     * <p>现场非常常见的一种包是 {@code logs.zip} 里放一堆 {@code app.log.1.gz} ——
     * 允许再解一层才能拿到真正的日志；再深就只是套娃炸弹了。
     */
    private static final int MAX_ARCHIVE_DEPTH = 2;

    /** 判断解出来的条目是不是文本时看开头这么多字节（有 0x00 或大量控制字符就当二进制丢掉）。 */
    private static final int ENTRY_SNIFF_BYTES = 4096;

    /**
     * 归档里的轮转日志：{@code app.log.1} / {@code app.log.2024-10-01}。
     *
     * <p>直接上传时不受理这种名字（口径见 README：让人自己改成 .log），但**压缩包里到处都是**，
     * 从包里解出来时放行 —— 否则用户最想看的那份日志正好被跳过。
     */
    private static final java.util.regex.Pattern ROTATED_LOG =
            java.util.regex.Pattern.compile("(?i)^.+\\.log[-._]?\\d[\\d._-]*$");

    /** 支持的压缩类型；{@code RAR} 只用于给出"暂不支持"的提示。 */
    private enum ArchiveKind {
        ZIP, SEVEN_Z, TAR, GZIP, BZIP2, XZ, RAR
    }

    private final AppProperties props;
    private final AttachmentRepository attachmentRepository;
    private final GitService gitService;

    public AttachmentService(AppProperties props, AttachmentRepository attachmentRepository, GitService gitService) {
        this.props = props;
        this.attachmentRepository = attachmentRepository;
        this.gitService = gitService;
    }

    /**
     * 上传一个附件。
     *
     * <p>两条路：普通日志直接落盘；<b>压缩包当场解包</b>（zip / 7z / tar / gz / bz2 / xz），
     * 把里面像日志的文本一条条落成附件 —— 一个包可能变成好几条。压缩包本身不留：
     * 进模型上下文、被审计下载的是解出来的那份日志原文，留着包只是白占一份磁盘。
     *
     * <p>认包先看文件头（magic）、再退回扩展名：把 {@code xxx.zip} 改名成 {@code xxx.log} 也认得出来；
     * 反过来"扩展名是 .zip、内容其实是别的"由解析库报错，这里翻成人话。
     */
    public UploadResult upload(Long sessionId, Long userId, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传的文件为空");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("文件过大（" + TextUtil.humanSize(file.getSize())
                    + "），单个文件请控制在 100MB 以内");
        }
        String original = cleanName(file.getOriginalFilename());
        ArchiveKind kind = archiveKind(original, file);
        if (kind == null) {
            requireLogName(original);
            Path dir = sessionDir(sessionId);
            Path target = targetPath(dir, original);
            try {
                try (java.io.InputStream in = file.getInputStream()) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                List<Attachment> one = new ArrayList<Attachment>();
                one.add(register(sessionId, userId, target, original));
                return new UploadResult(one, "");
            } catch (IOException e) {
                // 落库失败就把刚写下的文件删掉，别在磁盘上留一份谁也指不到的日志
                deleteQuietly(target);
                throw e;
            }
        }
        if (kind == ArchiveKind.RAR) {
            throw new IllegalArgumentException("RAR 暂不支持（RAR5 格式没有可靠的纯 Java 实现）："
                    + "请用 7-Zip 解压后直接传日志，或转存成 zip / 7z / tar.gz 再上传");
        }
        Path dir = sessionDir(sessionId);
        // zip / 7z 都要能随机访问，所以先把包落到临时文件里；解完（无论成败）就删掉
        Path temp = dir.resolve(".upload-" + System.nanoTime() + ".tmp");
        try {
            try (java.io.InputStream in = file.getInputStream()) {
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            return extract(sessionId, userId, temp, original, kind, dir);
        } finally {
            deleteQuietly(temp);
        }
    }

    /** 只允许上传日志文本或压缩包：扩展名不在两个名单里就直接拒绝（不去猜内容）。 */
    private static void requireLogName(String name) {
        String lower = name.toLowerCase();
        if (!hasAllowedExt(lower)) {
            throw new IllegalArgumentException("只允许上传日志/文本文件或压缩包（"
                    + String.join(" ", ALLOWED_EXT) + "；压缩包支持 " + String.join(" ", ARCHIVE_EXT)
                    + "，rar 请先用 7-Zip 转成 zip）");
        }
    }

    /** 去掉浏览器可能带上来的路径，只留文件名。 */
    private static String cleanName(String raw) {
        String original = raw == null ? "log.txt" : raw;
        original = original.replace('\\', '/');
        if (original.contains("/")) {
            original = original.substring(original.lastIndexOf('/') + 1);
        }
        if (original.trim().isEmpty()) {
            original = "log.txt";
        }
        return original;
    }

    /** 会话的附件目录：{@code data/attachments/{sessionId}/}。 */
    private Path sessionDir(Long sessionId) throws IOException {
        Path dir = gitService.attachmentsDir().resolve(String.valueOf(sessionId)).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        return dir;
    }

    /**
     * 落盘文件名：时间戳 + 净化过的原名，并确认没被 {@code ../} 带出目录。
     *
     * <p>同一毫秒里传两份同名文件（连点两次、或多选里同名）时毫秒戳会撞上，
     * 那样后一份会覆盖前一份、两条附件记录指向同一个文件 —— 撞上就再叠一个 {@code nanoTime}。
     * 磁盘名只是内部标识（页面与下载用的都是库里的 {@code fileName}），叫什么不影响展示。
     */
    private static Path targetPath(Path dir, String displayName) {
        String safe = TextUtil.safeName(displayName, "log.txt");
        long stamp = System.currentTimeMillis();
        Path target = dir.resolve(stamp + "_" + safe).normalize();
        if (Files.exists(target)) {
            target = dir.resolve(stamp + "_" + System.nanoTime() + "_" + safe).normalize();
        }
        if (!target.startsWith(dir)) {
            throw new IllegalArgumentException("非法文件名");
        }
        return target;
    }

    /** 认这个上传是不是压缩包：先看文件头，再看扩展名；{@code null} = 不是压缩包（按普通日志处理）。 */
    private ArchiveKind archiveKind(String fileName, MultipartFile file) throws IOException {
        byte[] head;
        try (java.io.InputStream in = file.getInputStream()) {
            head = readUpTo(in, 512);
        }
        ArchiveKind byMagic = magicKind(head, head.length);
        return byMagic != null ? byMagic : archiveKindOfName(fileName);
    }

    /** 按扩展名认压缩包（也用于识别"包里的包"）。 */
    private static ArchiveKind archiveKindOfName(String name) {
        if (name == null) {
            return null;
        }
        String n = name.toLowerCase();
        if (n.endsWith(".zip")) {
            return ArchiveKind.ZIP;
        }
        if (n.endsWith(".7z")) {
            return ArchiveKind.SEVEN_Z;
        }
        if (n.endsWith(".tar")) {
            return ArchiveKind.TAR;
        }
        if (n.endsWith(".rar")) {
            return ArchiveKind.RAR;
        }
        if (n.endsWith(".gz") || n.endsWith(".tgz") || n.endsWith(".taz")) {
            return ArchiveKind.GZIP;
        }
        if (n.endsWith(".bz2") || n.endsWith(".tbz2") || n.endsWith(".tbz")) {
            return ArchiveKind.BZIP2;
        }
        if (n.endsWith(".xz") || n.endsWith(".txz")) {
            return ArchiveKind.XZ;
        }
        return null;
    }

    /** 按文件头认压缩包。tar 的判据是偏移 257 处的 {@code ustar}（老式 tar 没有它，由扩展名兜底）。 */
    private static ArchiveKind magicKind(byte[] b, int n) {
        // 只认"本地文件头 PK\x03\x04"与"空包目录结束 PK\x05\x06"这两个精确签名：
        // 把 PK\x03\x06 / PK\x05\x04 这类交叉组合也算成 zip 的话，一份碰巧长这样的文本文件
        // 会被送去 zip 解析器、整个上传失败（扩展名那条路仍然兜着"内容认不出但名字是 .zip"）
        if (n >= 4 && b[0] == 'P' && b[1] == 'K'
                && ((b[2] == 3 && b[3] == 4) || (b[2] == 5 && b[3] == 6))) {
            return ArchiveKind.ZIP;
        }
        if (n >= 6 && b[0] == 0x37 && b[1] == 0x7A && b[2] == (byte) 0xBC && b[3] == (byte) 0xAF
                && b[4] == 0x27 && b[5] == 0x1C) {
            return ArchiveKind.SEVEN_Z;
        }
        if (n >= 2 && (b[0] & 0xFF) == 0x1F && (b[1] & 0xFF) == 0x8B) {
            return ArchiveKind.GZIP;
        }
        if (n >= 3 && b[0] == 'B' && b[1] == 'Z' && b[2] == 'h') {
            return ArchiveKind.BZIP2;
        }
        if (n >= 6 && (b[0] & 0xFF) == 0xFD && b[1] == 0x37 && b[2] == 0x7A && b[3] == 0x58
                && b[4] == 0x5A && b[5] == 0x00) {
            return ArchiveKind.XZ;
        }
        if (n >= 7 && b[0] == 'R' && b[1] == 'a' && b[2] == 'r' && b[3] == '!' && b[4] == 0x1A && b[5] == 0x07) {
            return ArchiveKind.RAR;
        }
        if (n >= 262 && b[257] == 'u' && b[258] == 's' && b[259] == 't' && b[260] == 'a' && b[261] == 'r') {
            return ArchiveKind.TAR;
        }
        return null;
    }

    /** 扩展名是不是在白名单里（调用方负责转小写）。 */
    private static boolean hasAllowedExt(String lowerName) {
        for (String ext : ALLOWED_EXT) {
            if (lowerName.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 落成一条附件记录：数大小、数字符数、探编码、进缓存。
     *
     * <p>普通上传与压缩包解出来的文件走同一条路 —— 这几个字段是列表、提示词、工具读日志
     * 与审计回查共用的口径，不能在两个地方各写一遍。
     */
    private Attachment register(Long sessionId, Long userId, Path target, String displayName) throws IOException {
        Attachment a = new Attachment();
        a.setSessionId(sessionId);
        a.setUserId(userId);
        a.setFileName(displayName.length() > 512 ? displayName.substring(0, 512) : displayName);
        a.setStoredPath(target.toString());
        // 数一遍字符数（列表和提示词里要显示"共 N 字符"）。
        // 小文件整份读，顺手把正文放进缓存：第一次提问就不用再读一遍；
        // 大文件只用流式扫一遍 —— 100MB 的日志整份解出来是上亿个 char（几百 MB 堆），
        // 为了一个数字和"按哪种编码读"把堆顶上去不值得。顺带把编码记下来，
        // 后面 search_log / read_log 按行扫描时不用再探一次。
        long size = Files.size(target);
        a.setSizeBytes(size);
        String text = "";
        java.nio.charset.Charset charset = null;
        if (size <= WINDOW_READ_THRESHOLD_BYTES) {
            text = readText(target, Integer.MAX_VALUE);
            a.setChars((long) text.length());
        } else {
            try {
                FileTextUtil.ScanResult scan = FileTextUtil.scan(target);
                a.setChars(scan.getChars());
                charset = scan.getCharset();
            } catch (IOException e) {
                // 数不出字符数不该让上传失败（文件已经落盘了，抛出去还会留下一个没有库记录的孤儿文件）：
                // 字符数退化成 0，检索那边会因为拿不到编码而退回"整份读"
                log.warn("统计附件字符数失败 {}: {}", displayName, e.getMessage());
                a.setChars(0L);
            }
        }
        a.setCreatedAt(new Date());
        Attachment saved = attachmentRepository.save(a);
        if (saved.getId() != null) {
            if (!text.isEmpty()) {
                synchronized (textCache) {
                    textCache.put(saved.getId(), text);
                    cachedChars += text.length();
                    evictOverflow(saved.getId());
                }
            }
            if (charset != null) {
                synchronized (charsetCache) {
                    charsetCache.put(saved.getId(), charset);
                }
            }
        }
        return saved;
    }

    // ------------------------------------------------------------ 压缩包解包

    /** 一次上传的结果：普通日志一条，压缩包可能多条；{@code note} 是给页面看的解包说明（普通日志为空串）。 */
    public static final class UploadResult {

        private final List<Attachment> attachments;
        private final String note;

        UploadResult(List<Attachment> attachments, String note) {
            this.attachments = attachments;
            this.note = note;
        }

        public List<Attachment> getAttachments() {
            return attachments;
        }

        public String getNote() {
            return note;
        }
    }

    /** 一次解包的计数：既用来拼给用户看的说明，也用来卡住那几道上限。 */
    private static final class ExtractStat {

        final List<Attachment> attachments = new ArrayList<Attachment>();
        int skippedOther;
        int skippedBinary;
        int skippedNested;
        int skippedTooBig;
        boolean truncated;
        boolean outOfBudget;
        String failed;

        /** 已经看过多少个条目（不是"解出几个"，跳过的也算），用来卡 {@link #MAX_ARCHIVE_ENTRIES}。 */
        int entryCount;

        /**
         * 从这个包里读出来的总字节数（<b>含</b>中途放弃的条目）。
         *
         * <p>为什么按"读出来"算而不是"落成附件"算：压缩炸弹的解压代价花在读出那一刻，
         * 如果只在成功落盘时计数，一串声明大小造假、每个都写到 100MB 才被丢掉的条目
         * 就能让我们白解压一遍又一遍 —— 闸门要卡在流上。
         *
         * <p>三条路都要喂这个数：真写下去的（{@link #copyCapped}）、被丢掉前嗅过的（{@link #metered}）、
         * tar 跳过时读掉的（{@link #drain}）。漏掉任何一条，闸门就有一个绕过去的入口。
         */
        long attemptedBytes;

        boolean full() {
            return attachments.size() >= MAX_ARCHIVE_FILES
                    || attemptedBytes >= MAX_EXTRACTED_BYTES
                    || outOfBudget
                    || entryCount > MAX_ARCHIVE_ENTRIES;
        }

        String note(String archiveName) {
            StringBuilder sb = new StringBuilder();
            sb.append(archiveName).append("：解出 ").append(attachments.size()).append(" 个日志文件");
            List<String> bits = new ArrayList<String>();
            if (skippedOther > 0) {
                bits.add("跳过 " + skippedOther + " 个非日志条目");
            }
            if (skippedBinary > 0) {
                bits.add("跳过 " + skippedBinary + " 个二进制文件");
            }
            if (skippedNested > 0) {
                bits.add("跳过 " + skippedNested + " 个嵌套压缩包");
            }
            if (skippedTooBig > 0) {
                bits.add("跳过 " + skippedTooBig + " 个超限文件");
            }
            if (truncated) {
                bits.add("已到上限（一次最多 " + MAX_ARCHIVE_FILES + " 个文件 / "
                        + TextUtil.humanSize(MAX_EXTRACTED_BYTES) + " / " + MAX_ARCHIVE_ENTRIES
                        + " 个条目），剩下的没解出来");
            }
            if (failed != null) {
                bits.add("读取中断：" + failed);
            }
            if (!bits.isEmpty()) {
                sb.append("（").append(String.join("，", bits)).append("）");
            }
            return sb.toString();
        }
    }

    /**
     * 解一个压缩包：只把「像日志的文本」落成附件，其余条目跳过并如实说明跳了多少。
     *
     * <p>四道闸都是刻意的，别放宽：
     * <ol>
     *   <li><b>条目名只取文件名</b>（丢掉目录部分）—— 模型与工具都按文件名认附件，
     *       而且 {@code ../../x} 这类 zip slip 路径在这里就被丢掉，压根没有可拼的落盘路径；</li>
     *   <li><b>条数 20 / 单文件 100MB / 总量 200MB</b> —— 防的是压缩炸弹（见 {@link #MAX_EXTRACTED_BYTES}）；</li>
     *   <li><b>先按名字筛、再嗅开头 4KB 是不是文本</b> —— 不把二进制、可执行文件搬进来；</li>
     *   <li><b>包里的包最多再解一层</b>（{@link #MAX_ARCHIVE_DEPTH}）：现场常见
     *       {@code logs.zip} 里放一堆 {@code app.log.1.gz}，再深就只是套娃。</li>
     * </ol>
     *
     * @param archive     已经落到磁盘上的压缩包（zip / 7z 要随机访问）
     * @param archiveName 用户看到的包名，用来拼提示，也是嵌套解包时的"包名"
     */
    private UploadResult extract(Long sessionId, Long userId, Path archive, String archiveName,
                                 ArchiveKind kind, Path dir) throws IOException {
        ExtractStat stat = new ExtractStat();
        // 显示名去重：一个包里有两份 app.log、或者会话里已经有一份同名日志，都别让列表里出现两个一样的名字
        Set<String> used = new HashSet<String>();
        for (Attachment a : listBySession(sessionId)) {
            used.add(String.valueOf(a.getFileName()).toLowerCase());
        }
        try {
            extractInto(stat, used, sessionId, userId, archive, archiveName, kind, dir, 1);
        } catch (IOException e) {
            // 读坏了：已经解出来的留着（用户至少拿到一部分），一个都没有就整体失败
            if (stat.attachments.isEmpty()) {
                throw new IllegalArgumentException("这个压缩包读不了（" + brief(e) + "）："
                        + "加密包请先解密，或者解压后直接把要分析的日志传上来", e);
            }
            stat.failed = brief(e);
            log.warn("压缩包 {} 只解出了一部分：{}", archiveName, e.getMessage());
        } catch (RuntimeException e) {
            // 解析库对"恶意/损坏的包头"不只用 IOException 报错：7z 就是个例子
            // （SevenZFile 读到一个负数 unpackSize 直接抛 IllegalArgumentException("negative unpackSize")）。
            // 不接住它，用户看到的是一句英文 400/500，而不是下面这句话。
            // 带上异常本身打日志：这一段也可能接住我们自己的 bug（NPE 之类），
            // 只有这里留着堆栈，才不至于把"代码写错了"伪装成"包读不了"。
            log.warn("压缩包 {} 解析失败：{}", archiveName, brief(e), e);
            if (stat.attachments.isEmpty()) {
                throw new IllegalArgumentException("这个压缩包读不了（" + brief(e) + "）："
                        + "加密包请先解密，或者解压后直接把要分析的日志传上来", e);
            }
            stat.failed = brief(e);
        }
        if (stat.attachments.isEmpty()) {
            throw new IllegalArgumentException("「" + archiveName + "」里没有找到日志文件："
                    + "支持 " + String.join(" ", ALLOWED_EXT)
                    + "；也可以解压后把要分析的那份日志单独传上来");
        }
        String note = stat.note(archiveName);
        log.info("上传解包：{}", note);
        return new UploadResult(stat.attachments, note);
    }

    /**
     * 按类型把包里的条目逐个交给 {@link #handleEntry}。
     *
     * <p>zip 与 7z 都走<b>随机访问</b>（{@link ZipFile} / {@link SevenZFile}），只有 tar 是顺序流。
     * 这不是口味问题：顺序读的 {@code ZipArchiveInputStream} 在"条目带数据描述符"时
     * <b>没法按压缩字节跳过</b>，只能把整条解压出来才知道到哪儿结束 —— 于是"这条不是日志、跳过"
     * 反而成了最贵的动作，而且那部分字节压根不经过我们的计数器。随机访问按目录里的偏移定长跳，
     * 跳过就是 seek。tar 没有目录，只能顺序读，所以那边改成"跳过的条目也自己读掉并计入预算"。
     */
    private void extractInto(ExtractStat stat, Set<String> used, Long sessionId, Long userId,
                             Path archive, String archiveName, ArchiveKind kind, Path dir, int depth) throws IOException {
        if (kind == ArchiveKind.SEVEN_Z) {
            readSevenZ(stat, used, sessionId, userId, archive, dir, depth);
            return;
        }
        if (kind == ArchiveKind.ZIP) {
            readZip(stat, used, sessionId, userId, archive, dir, depth);
            return;
        }
        try (java.io.InputStream raw = new BufferedInputStream(Files.newInputStream(archive), 64 * 1024)) {
            if (kind == ArchiveKind.TAR) {
                try (TarArchiveInputStream in = new TarArchiveInputStream(raw)) {
                    readTar(in, stat, used, sessionId, userId, dir, depth);
                }
            } else {
                // gz / bz2 / xz：里面要么是一份文件，要么是 tar.<x>
                BufferedInputStream dec = new BufferedInputStream(decompress(kind, raw), 64 * 1024);
                if (isTarName(archiveName) || looksLikeTar(dec)) {
                    try (TarArchiveInputStream in = new TarArchiveInputStream(dec)) {
                        readTar(in, stat, used, sessionId, userId, dir, depth);
                    }
                } else {
                    try {
                        handleEntry(stat, used, sessionId, userId, dec, innerName(archiveName), -1L, dir, depth);
                    } finally {
                        dec.close();
                    }
                }
            }
        }
    }

    /** zip 那条路：{@code ZipFile} 按中央目录随机读，跳过一个条目就是一次 seek（不花解压）。 */
    private void readZip(ExtractStat stat, Set<String> used, Long sessionId, Long userId,
                         Path archive, Path dir, int depth) throws IOException {
        // 编码给 GBK 兜底：国内工具打的包经常不写 UTF-8 标志位，按 UTF-8 解出来是乱码文件名；
        // 写了标志位的包仍按 UTF-8 解（库自己认那个标志），两边都照顾到
        try (ZipFile zip = new ZipFile(archive.toFile(), "GBK")) {
            java.util.Enumeration<ZipArchiveEntry> entries = zip.getEntries();
            while (entries.hasMoreElements() && !stat.full()) {
                if (++stat.entryCount > MAX_ARCHIVE_ENTRIES) {
                    stat.truncated = true;
                    break;
                }
                ZipArchiveEntry e = entries.nextElement();
                if (e.isDirectory()) {
                    stat.skippedOther++;
                    continue;
                }
                // 关掉条目流 = 跳到下一条，不会把没读的部分解压出来
                try (java.io.InputStream entryIn = zip.getInputStream(e)) {
                    handleEntry(stat, used, sessionId, userId, entryIn, e.getName(), e.getSize(), dir, depth);
                }
            }
            // 到上限时还有没有条目：中央目录已经读在内存里了，这里只是看一眼游标，不会真去读数据
            if (stat.full() && entries.hasMoreElements()) {
                stat.truncated = true;
            }
        }
    }

    /**
     * tar（含 {@code tar.gz} / {@code tar.bz2} / {@code tar.xz}）那条路。
     *
     * <p>顺序流没有目录可查，跳过一条只能把它的字节读掉 —— 对 {@code tar.gz} 来说读掉就是解压。
     * 所以这里**自己把剩下的字节读完并计入预算**（{@link #drain}），而不是交给库去跳：
     * 库里跳掉的字节不经过 {@link ExtractStat#attemptedBytes}，那样一个"几千条大二进制条目"的
     * {@code tar.gz} 就能让总量闸门形同虚设。读完就停在上限上，由 {@link ExtractStat#full()} 收尾。
     */
    private void readTar(TarArchiveInputStream in, ExtractStat stat, Set<String> used,
                         Long sessionId, Long userId, Path dir, int depth) throws IOException {
        ArchiveEntry e;
        while (!stat.full() && (e = in.getNextEntry()) != null) {
            if (++stat.entryCount > MAX_ARCHIVE_ENTRIES) {
                stat.truncated = true;
                break;
            }
            if (e.isDirectory()) {
                stat.skippedOther++;
                drain(stat, in);
                continue;
            }
            handleEntry(stat, used, sessionId, userId, in, e.getName(), e.getSize(), dir, depth);
            drain(stat, in);
        }
        // 到上限时再探一个：确实还有条目才说"剩下的没解出来"，正好解完就不冤枉它
        if (stat.full() && !stat.outOfBudget && in.getNextEntry() != null) {
            stat.truncated = true;
        }
    }

    /**
     * 把当前条目剩下没读的字节读掉，边读边计入预算。
     *
     * <p>为什么不直接交给 {@code getNextEntry()} 去跳：tar 的顺序流在跳过时也要真的读字节
     * （外层是 gz 时就是解压），那些字节不读就没法计数。预算到顶就停手，剩下的交给
     * {@link ExtractStat#full()} 让整轮收尾 —— 宁可不看，也不能无上限地读。
     */
    private static void drain(ExtractStat stat, java.io.InputStream in) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while (!stat.outOfBudget && (n = in.read(buf)) > 0) {
            stat.attemptedBytes += n;
            if (stat.attemptedBytes > MAX_EXTRACTED_BYTES) {
                stat.outOfBudget = true;
                stat.truncated = true;
            }
        }
    }

    /**
     * 记一笔"为了判断这条要不要，已经读掉的字节"。
     *
     * <p>嗅探用的那 4KB 也是真读出来的：被丢掉的文件同样要花预算，否则一串"名字像日志、
     * 内容却是二进制"的大条目就能靠这条路白读（{@link #copyCapped} 只统计真写下去的
     * 那几个字节，正好漏掉这一类）。
     */
    private static void metered(ExtractStat stat, int bytes) {
        if (bytes <= 0) {
            return;
        }
        stat.attemptedBytes += bytes;
        if (stat.attemptedBytes > MAX_EXTRACTED_BYTES) {
            stat.outOfBudget = true;
            stat.truncated = true;
        }
    }

    /**
     * 7z 那条路：{@code SevenZFile} 只认 {@code java.io.File}（要按目录索引随机读，没法只喂一个流），
     * 跳过条目同样是一次 seek。
     */
    private void readSevenZ(ExtractStat stat, Set<String> used, Long sessionId, Long userId,
                            Path archive, Path dir, int depth) throws IOException {
        try (SevenZFile sz = new SevenZFile(archive.toFile())) {
            SevenZArchiveEntry e;
            while (!stat.full() && (e = sz.getNextEntry()) != null) {
                if (++stat.entryCount > MAX_ARCHIVE_ENTRIES) {
                    stat.truncated = true;
                    break;
                }
                if (e.isDirectory()) {
                    stat.skippedOther++;
                    continue;
                }
                java.io.InputStream entryIn = null;
                try {
                    entryIn = sz.getInputStream(e);
                    handleEntry(stat, used, sessionId, userId, entryIn, e.getName(), e.getSize(), dir, depth);
                } finally {
                    if (entryIn != null) {
                        entryIn.close();
                    }
                }
            }
            if (stat.full() && sz.getNextEntry() != null) {
                stat.truncated = true;
            }
        }
    }

    /**
     * 处理一个条目：嵌套包继续解、像日志的落成附件、其余按类别计数跳过。
     *
     * @param entryIn      条目内容流（调用方负责关闭，本方法只读）
     * @param declaredSize 包自己声明的大小，可能为 -1（流式写出来的 zip 条目就没有）
     */
    private void handleEntry(ExtractStat stat, Set<String> used, Long sessionId, Long userId,
                             java.io.InputStream entryIn, String entryName, long declaredSize,
                             Path dir, int depth) throws IOException {
        String base = baseName(entryName);
        if (base.isEmpty() || base.length() > 255) {
            stat.skippedOther++;
            return;
        }
        if (declaredSize > MAX_FILE_BYTES) {
            stat.skippedTooBig++;
            return;
        }
        ArchiveKind nested = archiveKindOfName(base);
        if (nested != null) {
            if (nested == ArchiveKind.RAR || depth >= MAX_ARCHIVE_DEPTH) {
                stat.skippedNested++;
                return;
            }
            extractNested(stat, used, sessionId, userId, entryIn, null, base, nested, dir, depth);
            return;
        }
        if (!isLogCandidate(base)) {
            stat.skippedOther++;
            return;
        }
        byte[] head = readUpTo(entryIn, ENTRY_SNIFF_BYTES);
        ArchiveKind byMagic = magicKind(head, head.length);
        if (byMagic != null) {
            // 名字看不出是包、内容却是包（比如被改名成 .log 的 zip）
            if (byMagic == ArchiveKind.RAR || depth >= MAX_ARCHIVE_DEPTH) {
                stat.skippedNested++;
                metered(stat, head.length);
                return;
            }
            extractNested(stat, used, sessionId, userId, entryIn, head, base, byMagic, dir, depth);
            return;
        }
        if (isBinary(head)) {
            stat.skippedBinary++;
            metered(stat, head.length);
            return;
        }
        String display = uniqueName(used, base);
        Path target = dir.resolve(System.nanoTime() + "_" + TextUtil.safeName(display, "log.txt"));
        long written = copyCapped(target, head, entryIn, stat);
        if (written < 0) {
            // 半截日志比没有更误导人：删掉，当作没解出来
            deleteQuietly(target);
            stat.skippedTooBig++;
            if (written == -2) {
                stat.outOfBudget = true;
                // 与"单个文件超限"分开报：到总量上限意味着后面还有东西根本没看
                stat.truncated = true;
            }
            return;
        }
        if (written == 0) {
            // 空条目：与"空文件直接上传会被拒"同一个口径，别落一条什么都没有的日志
            deleteQuietly(target);
            stat.skippedOther++;
            return;
        }
        try {
            Attachment saved = register(sessionId, userId, target, display);
            stat.attachments.add(saved);
            used.add(display.toLowerCase());
        } catch (IOException e) {
            deleteQuietly(target);
            throw e;
        }
    }

    /** 包里的包：整份落到临时文件再递归解（zip / 7z 要随机访问，只能先落盘），解完就删。 */
    private void extractNested(ExtractStat stat, Set<String> used, Long sessionId, Long userId,
                               java.io.InputStream entryIn, byte[] head, String base, ArchiveKind kind,
                               Path dir, int depth) throws IOException {
        Path temp = dir.resolve(".upload-" + System.nanoTime() + ".tmp");
        try {
            long written = copyCapped(temp, head, entryIn, stat);
            if (written < 0) {
                stat.skippedTooBig++;
                if (written == -2) {
                    stat.outOfBudget = true;
                }
                return;
            }
            extractInto(stat, used, sessionId, userId, temp, base, kind, dir, depth + 1);
        } finally {
            deleteQuietly(temp);
        }
    }

    /**
     * 把一个条目的内容写到目标文件，边写边数。
     *
     * <p>为什么不信 {@code declaredSize}：那是包自己写的，改一个字节就能骗过任何预检查。
     * 真闸门在这条流上 —— 超了就停手，由调用方把半截文件删掉；读出来的字节记进
     * {@link ExtractStat#attemptedBytes}，所以"丢掉一个超限文件"同样要花预算。
     *
     * @param head 已经读出来的开头一段（可为空；内容流里剩下的部分由本方法继续读）
     * @return 实际写入的字节数；{@code -1} = 单个文件超限，{@code -2} = 从这个包读出来的总量超限
     */
    private static long copyCapped(Path target, byte[] head, java.io.InputStream in, ExtractStat stat) throws IOException {
        long written = 0;
        try (java.io.OutputStream os = Files.newOutputStream(target)) {
            if (head != null && head.length > 0) {
                os.write(head);
                written = head.length;
                stat.attemptedBytes += head.length;
                if (written > MAX_FILE_BYTES) {
                    return -1;
                }
                if (stat.attemptedBytes > MAX_EXTRACTED_BYTES) {
                    return -2;
                }
            }
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                written += n;
                stat.attemptedBytes += n;
                if (written > MAX_FILE_BYTES) {
                    return -1;
                }
                if (stat.attemptedBytes > MAX_EXTRACTED_BYTES) {
                    return -2;
                }
                os.write(buf, 0, n);
            }
        }
        return written;
    }

    /** 最多读 {@code cap} 个字节（读不满就返回读到的部分）。 */
    private static byte[] readUpTo(java.io.InputStream in, int cap) throws IOException {
        byte[] buf = new byte[cap];
        int n = 0;
        while (n < cap) {
            int r = in.read(buf, n, cap - n);
            if (r <= 0) {
                break;
            }
            n += r;
        }
        return n == cap ? buf : java.util.Arrays.copyOf(buf, n);
    }

    /**
     * 开头一段像不像文本：有 {@code 0x00} 直接判二进制；控制字符超过一成也算
     * （按扩展名像日志、内容其实是可执行文件/数据库文件的那种）。ESC 放行 —— 带颜色的日志里有它。
     */
    private static boolean isBinary(byte[] head) {
        if (head.length == 0) {
            return false;
        }
        int control = 0;
        for (byte b : head) {
            int v = b & 0xFF;
            if (v == 0) {
                return true;
            }
            if (v < 0x20 && v != '\t' && v != '\n' && v != '\r' && v != '\f' && v != 0x1B) {
                control++;
            }
        }
        return control * 10 > head.length;
    }

    /** 名字像不像日志文本（内容还会再嗅一次）：白名单扩展名、轮转日志、或者压根没有扩展名。 */
    private static boolean isLogCandidate(String base) {
        String lower = base.toLowerCase();
        if (lower.startsWith(".")) {
            return false;   // .DS_Store / ._app.log / .gitignore 这类
        }
        if (lower.equals("thumbs.db") || lower.equals("desktop.ini")) {
            return false;
        }
        if (hasAllowedExt(lower) || ROTATED_LOG.matcher(lower).matches()) {
            return true;
        }
        return lower.indexOf('.') < 0;
    }

    /** 条目名只取最后一段文件名（顺带把 zip slip 的 {@code ../} 挡在落盘之前）。 */
    private static String baseName(String entryName) {
        if (entryName == null) {
            return "";
        }
        String s = entryName.replace('\\', '/');
        int i = s.lastIndexOf('/');
        if (i >= 0) {
            s = s.substring(i + 1);
        }
        return s.trim();
    }

    /** 同名去重：{@code app.log} 已经有就叫 {@code app-2.log}，别让两份日志在列表里分不清。 */
    private static String uniqueName(Set<String> used, String base) {
        if (!used.contains(base.toLowerCase())) {
            return base;
        }
        int dot = base.lastIndexOf('.');
        String stem = dot > 0 ? base.substring(0, dot) : base;
        String ext = dot > 0 ? base.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            String candidate = stem + "-" + i + ext;
            if (!used.contains(candidate.toLowerCase())) {
                return candidate;
            }
        }
        return stem + "-" + System.nanoTime() + ext;
    }

    /** 单文件压缩（{@code app.log.gz}）解出来的显示名：去掉压缩后缀；去完不像日志就补一个 .log。 */
    private static String innerName(String archiveName) {
        String[] suffixes = {".tar.gz", ".tar.bz2", ".tar.xz", ".tgz", ".tbz2", ".tbz",
                ".txz", ".taz", ".gz", ".bz2", ".xz"};
        String lower = archiveName.toLowerCase();
        String inner = archiveName;
        for (String suffix : suffixes) {
            if (lower.endsWith(suffix)) {
                inner = archiveName.substring(0, archiveName.length() - suffix.length());
                break;
            }
        }
        if (inner.trim().isEmpty()) {
            inner = "log";
        }
        String innerLower = inner.toLowerCase();
        if (!hasAllowedExt(innerLower) && !ROTATED_LOG.matcher(innerLower).matches()) {
            inner = inner + ".log";
        }
        return inner;
    }

    /** 名字上就能看出里面是 tar 的（.tgz / .tar.gz / .txz …）。 */
    private static boolean isTarName(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".tar") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz")
                || lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz")
                || lower.endsWith(".tar.xz") || lower.endsWith(".txz");
    }

    /** 按类型套一层解压流（只解一层压缩；里面是不是 tar 由调用方判断）。 */
    private static java.io.InputStream decompress(ArchiveKind kind, java.io.InputStream raw) throws IOException {
        if (kind == ArchiveKind.GZIP) {
            // true = 允许拼接的多段 gzip（有些工具把日志续写成了好几段）
            return new GzipCompressorInputStream(raw, true);
        }
        if (kind == ArchiveKind.BZIP2) {
            return new BZip2CompressorInputStream(raw, true);
        }
        if (kind == ArchiveKind.XZ) {
            return new XZCompressorInputStream(raw, true);
        }
        return raw;
    }

    /** 解压出来的东西是不是 tar：看头 512 字节里偏移 257 处的 {@code ustar}。 */
    private static boolean looksLikeTar(BufferedInputStream in) throws IOException {
        in.mark(1024);
        byte[] head = readUpTo(in, 512);
        in.reset();
        return head.length >= 262 && head[257] == 'u' && head[258] == 's' && head[259] == 't'
                && head[260] == 'a' && head[261] == 'r';
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignore) {
            // 删不掉（被占用等）不影响这次上传的结果：清理任务后面还会扫空目录
        }
    }

    /** 把库抛出来的英文异常压成一行短说明，拼进给用户看的提示里。 */
    private static String brief(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return TextUtil.oneLine(m, 160);
    }

    public List<Attachment> listBySession(Long sessionId) {
        return attachmentRepository.findBySessionIdOrderByIdAsc(sessionId);
    }

    /** 这份附件是否已被审计记录引用（引用了就不再自动清理、也不能单独删除）。 */
    public boolean isPinned(Attachment a) {
        return a != null && Boolean.TRUE.equals(a.getPinned());
    }

    /**
     * 把这一轮提问要用的日志「钉住」：<b>提问一开始就做</b>，成功失败都算。
     *
     * <p>钉住 = ① 清理任务不再删它（{@code CleanupJob}）② 删会话 / 删项目不再连带删它
     * （{@link #deleteBySession}）③ 审计详情里的「下载」才对它开放（{@link #auditDownloadPath}）。
     * 三件事是同一个事实的三个落点：<b>审计记录里挂着它的下载入口，所以文件必须一直在</b>。
     *
     * <p>为什么在提问开始时钉、而不是等审计行写完再钉：审计行是在 {@code finally} 里写的，
     * 中间隔着几分钟到几十分钟的分析，期间清理任务完全可能把文件删掉。顺序反了就会得到
     * "审计里有个点不动的下载按钮"。所以这里先把文件保住，审计行写不写得成都不影响文件安全
     * （最坏是钉住了但没有记录引用它，白留一个文件，不值得为它冒险）。
     *
     * <p>钉不住只记 WARN，绝不往外抛：这句话不该把一次提问搞崩。
     */
    public void pin(List<Attachment> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        List<Attachment> changed = new ArrayList<Attachment>();
        for (Attachment a : list) {
            if (a != null && a.getId() != null && !Boolean.TRUE.equals(a.getPinned())) {
                a.setPinned(Boolean.TRUE);
                changed.add(a);
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        try {
            attachmentRepository.saveAll(changed);
        } catch (Exception e) {
            log.warn("标记审计引用的日志附件失败（{} 个，审计里的下载入口可能失效）: {}",
                    changed.size(), e.getMessage());
        }
    }

    /**
     * 审计行里「这次提问用过的日志」字段：只记 id，逗号分隔。
     *
     * <p>名字不进审计行 —— 附件名可能带逗号、带制表符，塞进"一行一条、制表符分隔"的文件里
     * 会把结构搅坏；页面拿 id 回附件表查名字与体积（见 {@code AuditController}）。
     */
    public String auditIds(List<Attachment> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Attachment a : list) {
            if (a == null || a.getId() == null) {
                continue;
            }
            if (n >= MAX_AUDIT_IDS) {
                break;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(a.getId());
            n++;
        }
        return sb.toString();
    }

    /**
     * 按审计入口取这份附件：能取就返回磁盘路径，取不了返回 {@code null}。
     *
     * <p>条件缺一不可：<b>被审计记录引用过</b>（{@link #isPinned}）、路径落在
     * {@code data/attachments/} 里、文件还在。也就是说这个口子只对"真的进过某次提问上下文"的日志开放 ——
     * 管理员在审计详情里点「下载」才够得着，别处（比如传了没提问就删掉的附件）拿不到。
     */
    public Path auditDownloadPath(Attachment a) {
        if (a == null || !Boolean.TRUE.equals(a.getPinned()) || a.getStoredPath() == null) {
            return null;
        }
        Path path = pathOf(a);
        if (!path.startsWith(gitService.attachmentsDir()) || !Files.isRegularFile(path)) {
            return null;
        }
        return path;
    }

    /**
     * 删一个会话的附件：被审计记录引用过的不删（文件与数据库记录都留着）。
     *
     * <p>会话删掉后这些附件行就成了"没有会话认领"的记录，这是刻意的：审计行里还指着它们，
     * 清理任务也按 {@code pinned} 跳过，磁盘上的目录因此还非空、不会被当垃圾目录收走。
     */
    public void deleteBySession(Long sessionId) {
        List<Attachment> list = listBySession(sessionId);
        int kept = 0;
        for (Attachment a : list) {
            if (Boolean.TRUE.equals(a.getPinned())) {
                kept++;
                continue;
            }
            try {
                Files.deleteIfExists(java.nio.file.Paths.get(a.getStoredPath()));
            } catch (IOException ignore) {
                // ignore
            }
            evictCache(a.getId());
            attachmentRepository.delete(a);
        }
        if (kept > 0) {
            // 状态变化值得留痕：用户以为"删会话就一起清了"，实际有文件被留下（审计要用）
            log.info("删除会话 {} 的日志附件：{} 个已删除，{} 个被审计记录引用、保留不删", sessionId, list.size() - kept, kept);
        }
    }

    /**
     * 删单独一份附件：已被审计记录引用的拒绝删除。
     *
     * <p>这不是"权限"问题，是审计口径问题：那份文件是某条永久审计记录的附件，
     * 删了那条记录里的下载入口就成了死链。要清就清整条审计链（本平台不提供该能力）。
     */
    public void deleteAttachment(Long id) {
        Attachment a = attachmentRepository.findById(id).orElse(null);
        if (a == null) {
            return;
        }
        if (Boolean.TRUE.equals(a.getPinned())) {
            throw new IllegalArgumentException("这份日志已经被审计记录引用（提问时用过它），保留供审计下载，不能删除");
        }
        try {
            Files.deleteIfExists(java.nio.file.Paths.get(a.getStoredPath()));
        } catch (IOException ignore) {
            // ignore
        }
        evictCache(id);
        attachmentRepository.delete(a);
    }

    public Path pathOf(Attachment a) {
        return java.nio.file.Paths.get(a.getStoredPath()).toAbsolutePath().normalize();
    }

    public Attachment findByName(Long sessionId, String fileName) {
        for (Attachment a : listBySession(sessionId)) {
            if (a.getFileName().equalsIgnoreCase(fileName)) {
                return a;
            }
        }
        return null;
    }

    public List<String> namesOf(Long sessionId) {
        List<String> names = new ArrayList<String>();
        for (Attachment a : listBySession(sessionId)) {
            names.add(a.getFileName());
        }
        return names;
    }

    /** 读取附件全文（自动识别 UTF-8 / GBK），带 LRU 缓存。 */
    public String readText(Attachment a) {
        Long id = a.getId();
        if (id != null) {
            synchronized (textCache) {
                String hit = textCache.get(id);
                if (hit != null) {
                    return hit;
                }
            }
        }
        String text = readText(pathOf(a), Integer.MAX_VALUE);
        // 超过缓存预算的正文不进缓存：放进去也留不住（会被立刻挤掉），还会把别的条目一起冲掉
        if (id != null && text.length() > 0 && text.length() <= MAX_CACHED_CHARS) {
            synchronized (textCache) {
                String old = textCache.put(id, text);
                if (old != null) {
                    cachedChars -= old.length();
                }
                cachedChars += text.length();
                evictOverflow(id);
            }
        }
        return text;
    }

    /**
     * 这份附件该按哪种编码读（大日志按行扫描前必须先知道）。
     *
     * <p>新上传的大文件在落盘时（{@code scan}）就探好了，这里直接命中缓存；重启之后或更早的附件
     * 现探一次、之后一直命中。探测失败（文件被删、读不动）返回 {@code null}，调用方退回"整份读"。
     */
    public java.nio.charset.Charset charsetOf(Attachment a) {
        if (a == null || a.getId() == null) {
            return null;
        }
        synchronized (charsetCache) {
            java.nio.charset.Charset hit = charsetCache.get(a.getId());
            if (hit != null) {
                return hit;
            }
        }
        try {
            java.nio.charset.Charset charset = FileTextUtil.scan(pathOf(a)).getCharset();
            synchronized (charsetCache) {
                charsetCache.put(a.getId(), charset);
            }
            return charset;
        } catch (IOException e) {
            log.warn("探测附件编码失败 {}: {}", a.getFileName(), e.getMessage());
            return null;
        }
    }

    /**
     * 大日志按行扫描：不把整份文本读进内存（100MB 的日志整份读一次就是几百 MB 的临时对象）。
     *
     * <p>小附件走 {@link #readText(Attachment)} 那条路（有 LRU 缓存，更快），所以这里返回
     * {@code false} —— 调用方必须<b>丢弃</b>已经产生的输出，改走整份读，否则会出现重复片段。
     *
     * @return true = 已按行扫完（含回调主动提前结束）；false = 这份附件不适合流式，请退回整份读
     */
    public boolean forEachLine(Attachment a, FileTextUtil.LineVisitor visitor) {
        if (a == null) {
            return false;
        }
        long size;
        if (a.getSizeBytes() != null) {
            size = a.getSizeBytes();
        } else {
            // 早期记录没有 sizeBytes：现取一次文件大小，别让它们白白走"整份读"
            try {
                size = Files.size(pathOf(a));
            } catch (IOException e) {
                return false;
            }
        }
        if (size <= WINDOW_READ_THRESHOLD_BYTES) {
            return false;
        }
        java.nio.charset.Charset charset = charsetOf(a);
        if (charset == null) {
            return false;
        }
        try {
            FileTextUtil.forEachLine(pathOf(a), charset, visitor);
            return true;
        } catch (IOException e) {
            log.warn("按行扫描附件失败 {}: {}", a.getFileName(), e.getMessage());
            return false;
        }
    }

    /** 缓存超限时按最久未使用淘汰；刚放进去的那条不会被自己挤掉。 */
    private void evictOverflow(Long keepId) {
        java.util.Iterator<java.util.Map.Entry<Long, String>> it = textCache.entrySet().iterator();
        while (it.hasNext() && (textCache.size() > MAX_CACHED_TEXTS || cachedChars > MAX_CACHED_CHARS)) {
            java.util.Map.Entry<Long, String> eldest = it.next();
            if (eldest.getKey().equals(keepId)) {
                break;
            }
            cachedChars -= eldest.getValue().length();
            it.remove();
        }
    }

    private void evictCache(Long id) {
        if (id == null) {
            return;
        }
        synchronized (textCache) {
            String old = textCache.remove(id);
            if (old != null) {
                cachedChars -= old.length();
            }
        }
        synchronized (charsetCache) {
            charsetCache.remove(id);
        }
    }

    /**
     * 读取文本文件并自动识别编码。
     *
     * <p>注意 {@code maxChars} 只截断返回值，**不约束 IO**：文件仍然是整份读进来的。
     * 只想看开头/结尾的调用方请用 {@link #textForPrompt(Attachment, int)}。
     */
    public String readText(Path path, int maxChars) {
        try {
            String text = FileTextUtil.read(path);
            if (text.length() > maxChars) {
                return text.substring(0, maxChars);
            }
            return text;
        } catch (IOException e) {
            log.warn("读取附件失败 {}: {}", path, e.getMessage());
            return "";
        }
    }

    /** 供提示词使用的日志正文：按预算做首尾截断。 */
    public String textForPrompt(Attachment a) {
        return textForPrompt(a, props.getAi().getMaxLogChars());
    }

    /**
     * 供提示词/预览使用的日志片段：大日志只读首尾两个窗口，不再为了几 k 字符把整份文件读一遍。
     *
     * <p>小文件（≤ {@link #WINDOW_READ_THRESHOLD_BYTES}）行为与以前完全一致：整份读后取首尾。
     * 大文件走 {@link FileTextUtil#readHead}/{@link FileTextUtil#readTail}，按行边界切断，
     * 因此不会出现"多字节字符被切开 → 严格解码失败 → 整段按 GBK 解出乱码"的静默错误。
     *
     * @param budget 返回的字符数上限（不含中间的省略提示）
     */
    public String textForPrompt(Attachment a, int budget) {
        if (budget <= 0) {
            return "";
        }
        Path path = pathOf(a);
        long size;
        try {
            size = Files.size(path);
        } catch (IOException e) {
            size = 0L;
        }
        int headChars = budget / 3;
        int tailChars = budget - headChars;
        if (size <= WINDOW_READ_THRESHOLD_BYTES) {
            // 小文件照旧全读：省下的一次 IO 不值得让行为分叉
            String text = readText(path, budget * 2);
            if (text.length() <= budget) {
                return text;
            }
            return TextUtil.headTail(text, headChars, tailChars);
        }
        String head;
        String tail;
        try {
            // 按 3 字节/字符留量：中文日志一个字 3 字节，宁可多读一点再按字符截
            head = FileTextUtil.readHead(path, (long) headChars * 3);
            tail = FileTextUtil.readTail(path, (long) tailChars * 3);
        } catch (IOException e) {
            log.warn("读取附件失败 {}: {}", path, e.getMessage());
            return "";
        }
        if (head.length() > headChars) {
            head = head.substring(0, headChars);
        }
        if (tail.length() > tailChars) {
            tail = tail.substring(tail.length() - tailChars);
        }
        return head + "\n... （中间省略，完整内容请用 search_log / read_log 工具查看）...\n" + tail;
    }
}
