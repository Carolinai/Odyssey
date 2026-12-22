package com.wms.analyzer.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 文本文件读取，自动识别 UTF-8 / GBK。
 *
 * <p>国内中间件、老系统导出的日志大量使用 GBK，直接按 UTF-8 读会变乱码，
 * 因此这里先用严格模式试 UTF-8，失败再回退 GBK。
 */
public final class FileTextUtil {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset GBK = Charset.forName("GBK");
    /** 兜底编码：任何字节都能解成字符，用于"UTF-8 / GBK 都解不通"的文件（见 {@link #scan}）。 */
    private static final Charset ISO_8859_1 = Charset.forName("ISO-8859-1");

    /** 严格解码的候选编码，按日志里出现的概率排序。 */
    private static final Charset[] CANDIDATES = {UTF8, GBK};

    /** 按行边界读窗口时额外多读这么多字节，用来找回退/前移到的换行位置。 */
    private static final int WINDOW_SLACK_BYTES = 64 * 1024;

    /** 探测编码时最多看开头这么多字节（够判定 UTF-8 / GBK 了，读多了只是浪费）。 */
    private static final int SNIFF_BYTES = 256 * 1024;

    private FileTextUtil() {
    }

    public static String read(Path path) throws IOException {
        return decode(Files.readAllBytes(path));
    }

    /**
     * 兼容旧签名，等价于 {@link #readHead(Path, long)}。
     */
    public static String read(Path path, long maxBytes) throws IOException {
        return readHead(path, maxBytes);
    }

    /**
     * 只读文件开头一段，并在<b>行边界</b>截断。
     *
     * <p>为什么不能"读 N 字节直接解码"：窗口可能正好落在多字节字符中间，严格 UTF-8 解码失败后
     * {@link #decode} 会整体改按 GBK 解 —— 结果是整段日志变成乱码，而且**没有任何报错**。
     * 换行符（0x0A）在 UTF-8 和 GBK 里都不会出现在多字节序列内部，所以在换行处切断永远安全。
     *
     * @param maxBytes 期望的字节上限；实际可能略多（回退到窗口内最后一个换行）
     */
    public static String readHead(Path path, long maxBytes) throws IOException {
        long size = Files.size(path);
        if (size <= maxBytes) {
            return read(path);
        }
        int window = (int) Math.min(size, maxBytes + WINDOW_SLACK_BYTES);
        byte[] buf = readAt(path, 0L, window);
        int cut = (int) Math.min(maxBytes, window);
        int nl = lastNewline(buf, cut);
        if (nl >= 0) {
            cut = nl + 1; // 连换行一起要，行不会被截成半行
        } else {
            // 极端情况：窗口内一个换行都没有（比如压缩成一行的产物），至少别切在多字节字符中间
            cut = trimContinuation(buf, cut);
        }
        return decode(slice(buf, 0, cut));
    }

    /**
     * 只读文件结尾一段，并从<b>行边界</b>起头（日志结论通常在最尾部，读尾巴比读头更有用）。
     *
     * @param maxBytes 期望的字节上限；实际可能略少（起点前移到窗口内第一个换行之后）
     */
    public static String readTail(Path path, long maxBytes) throws IOException {
        long size = Files.size(path);
        if (size <= maxBytes) {
            return read(path);
        }
        long from = Math.max(0L, size - maxBytes - WINDOW_SLACK_BYTES);
        int window = (int) (size - from);
        byte[] buf = readAt(path, from, window);
        int minStart = Math.max(0, window - (int) maxBytes);
        int nl = firstNewline(buf, minStart);
        int start = nl >= 0 ? nl + 1 : skipContinuation(buf, minStart, window);
        return decode(slice(buf, start, window));
    }

    private static int lastNewline(byte[] buf, int before) {
        for (int i = Math.min(before, buf.length) - 1; i >= 0; i--) {
            if (buf[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static int firstNewline(byte[] buf, int from) {
        for (int i = Math.max(0, from); i < buf.length; i++) {
            if (buf[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /**
     * 从末尾往前退到字符边界，避免把多字节字符切一半。
     *
     * <p>先退掉 UTF-8 的连续字节（10xxxxxx，最多 3 个），再退掉它们前面的那个前导字节本身 ——
     * 只退连续字节是不够的：切片会以"半个字符"（一个孤立的前导字节）收尾，严格 UTF-8 解码失败后
     * {@link #decode} 会静默改按 GBK 解，整段日志变乱码。
     */
    private static int trimContinuation(byte[] buf, int end) {
        int i = Math.min(end, buf.length);
        int moved = 0;
        while (i > 0 && moved < 3 && (buf[i - 1] & 0xC0) == 0x80) {
            i--;
            moved++;
        }
        if (i > 0 && (buf[i - 1] & 0xC0) == 0xC0) {
            i--;   // 再退掉孤立的前导字节本身，否则切片会以"半个字符"收尾
        }
        return i;
    }

    /** 从前往后跳过 UTF-8 连续字节，落到字符边界上。 */
    private static int skipContinuation(byte[] buf, int from, int to) {
        int i = Math.max(0, from);
        while (i < to && (buf[i] & 0xC0) == 0x80) {
            i++;
        }
        return i;
    }

    private static byte[] readAt(Path path, long offset, int len) throws IOException {
        byte[] buf = new byte[len];
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(path.toFile(), "r")) {
            raf.seek(offset);
            raf.readFully(buf);
        }
        return buf;
    }

    private static byte[] slice(byte[] buf, int from, int to) {
        int f = Math.max(0, Math.min(from, buf.length));
        int t = Math.max(f, Math.min(to, buf.length));
        byte[] out = new byte[t - f];
        System.arraycopy(buf, f, out, 0, t - f);
        return out;
    }

    public static String decode(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, UTF8);
        }
        String utf8 = tryDecode(bytes, UTF8);
        if (utf8 != null) {
            return utf8;
        }
        String gbk = tryDecode(bytes, GBK);
        if (gbk != null) {
            return gbk;
        }
        return new String(bytes, UTF8);
    }

    /**
     * 扫描结果：这份文件实际该按哪种编码读、一共多少个字符。
     */
    public static final class ScanResult {

        private final Charset charset;
        private final long chars;

        ScanResult(Charset charset, long chars) {
            this.charset = charset;
            this.chars = chars;
        }

        public Charset getCharset() {
            return charset;
        }

        public long getChars() {
            return chars;
        }
    }

    /** 逐行扫描的回调；返回 {@code false} 表示提前结束（不再读后面的行）。 */
    public interface LineVisitor {

        boolean line(long lineNo, String text);
    }

    /**
     * 一次顺序扫描：数出字符数，并确定该按哪种编码读。
     *
     * <p>为什么不整份读进来再 {@link #decode}：100MB 的日志解码后是上亿个 char（几百 MB 堆），
     * 上传时只为了"数一个字符数"、以及后面按行扫描时知道编码，不值得。这里按固定大小的块流式解码，
     * 堆占用是常数。
     *
     * <p>编码判定的顺序：先用开头一段（{@link #sniff}，行边界处切断）猜一个 → 整份严格解码验证它 →
     * 不行就按 {@link #CANDIDATES} 依次再试 → 都解不通就退到 ISO-8859-1（一字节一字符）。
     * 结论只认"整份能不能严格解通"，不依赖任何 Reader 对非法字节的处理细节。
     */
    public static ScanResult scan(Path path) throws IOException {
        // 先用开头一段猜一个编码：日志大多是 UTF-8，猜中只需整份扫一遍。
        // 猜不中也只是多扫一遍 —— 最终结论一律以"整份严格解码能不能过"为准。
        Charset sniffed = sniff(path);
        try {
            return new ScanResult(sniffed, validateAndCount(path, sniffed));
        } catch (CharacterCodingException ignored) {
            // 探测窗口恰好全是 ASCII、非法字节出现在后面（少见）：换其它编码再试
        }
        for (Charset charset : CANDIDATES) {
            if (charset.equals(sniffed)) {
                continue;
            }
            try {
                return new ScanResult(charset, validateAndCount(path, charset));
            } catch (CharacterCodingException ignored) {
                // 换下一种
            }
        }
        // 连 GBK 都解不通（二进制片段、被截断的多字节字符）：按"一字节一字符"处理，
        // 保证任何文件都能上传、都能按行扫，而不是卡在一个字符数上
        return new ScanResult(ISO_8859_1, validateAndCount(path, ISO_8859_1));
    }

    /**
     * 顺序严格解码一遍，只数字符、不保留正文；遇到非法字节抛 {@link CharacterCodingException}。
     *
     * <p>为什么不用 {@code Files.newBufferedReader}：那条路对非法字节是"替换"还是"抛异常"
     * 取决于 JDK 的实现细节，而"这份日志到底该按 UTF-8 还是 GBK 读"必须是一个确定的答案。
     * 这里用显式配置了 {@code REPORT} 的 {@link CharsetDecoder} 逐块解码：行为确定、内存恒定。
     */
    private static long validateAndCount(Path path, Charset charset) throws IOException {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.allocate(64 * 1024);
        CharBuffer out = CharBuffer.allocate(64 * 1024);
        long chars = 0L;
        try (java.nio.channels.ReadableByteChannel channel = Files.newByteChannel(path)) {
            boolean eof = false;
            while (!eof) {
                eof = channel.read(in) < 0;
                in.flip();
                while (true) {
                    CoderResult cr = decoder.decode(in, out, eof);
                    chars += out.position();
                    out.clear();
                    if (cr.isUnderflow()) {
                        break;
                    }
                    if (cr.isOverflow()) {
                        continue;
                    }
                    cr.throwException();
                }
                in.compact();
            }
            while (true) {
                CoderResult cr = decoder.flush(out);
                chars += out.position();
                out.clear();
                if (cr.isUnderflow()) {
                    break;
                }
                if (cr.isOverflow()) {
                    continue;
                }
                cr.throwException();
            }
        }
        return chars;
    }

    /**
     * 用开头一段探编码，语义与 {@link #decode} 一致：严格 UTF-8 能解就用 UTF-8，否则 GBK。
     *
     * <p>只读开头（而不是整份）是为了内存；窗口在多字节字符中间切断会让严格解码误判，
     * 所以在换行处切断（没有换行时退回字符边界）。
     */
    private static Charset sniff(Path path) throws IOException {
        long size = Files.size(path);
        if (size == 0L) {
            return UTF8;
        }
        byte[] buf = size <= SNIFF_BYTES ? Files.readAllBytes(path) : readAt(path, 0L, (int) SNIFF_BYTES);
        if (buf.length >= 3 && (buf[0] & 0xFF) == 0xEF && (buf[1] & 0xFF) == 0xBB && (buf[2] & 0xFF) == 0xBF) {
            return UTF8;
        }
        if (size > buf.length) {
            int nl = lastNewline(buf, buf.length);
            int cut = nl >= 0 ? nl + 1 : trimContinuation(buf, buf.length);
            buf = slice(buf, 0, cut);
        }
        if (tryDecode(buf, UTF8) != null) {
            return UTF8;
        }
        if (tryDecode(buf, GBK) != null) {
            return GBK;
        }
        return ISO_8859_1;
    }

    /**
     * 逐行扫描，不把整份文本读进内存（供大日志的检索/读取使用）。
     *
     * <p>行号语义：末尾的空行不单独算一行 —— 整份读 + {@code splitLines} 会多算一个空串，
     * 所以同一份文件这里报的"共 N 行"可能比过去少 1，那是以前多出来的空行，不是漏了一行。
     *
     * @param charset 先用 {@link #scan} 定下编码；正常日志不会在扫描中途解码失败
     */
    public static long forEachLine(Path path, Charset charset, LineVisitor visitor) throws IOException {
        long no = 0L;
        try (java.io.BufferedReader reader = Files.newBufferedReader(path, charset)) {
            String line;
            while ((line = reader.readLine()) != null) {
                no++;
                if (no == 1L && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);   // 与 decode 保持一致：UTF-8 BOM 不算正文
                }
                if (!visitor.line(no, line)) {
                    return no;
                }
            }
        }
        return no;
    }

    private static String tryDecode(byte[] bytes, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer cb = decoder.decode(ByteBuffer.wrap(bytes));
            return cb.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
