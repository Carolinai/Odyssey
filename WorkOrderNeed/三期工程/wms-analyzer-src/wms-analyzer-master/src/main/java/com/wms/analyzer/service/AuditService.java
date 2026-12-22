package com.wms.analyzer.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.util.FileTextUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 追加式审计日志：把「谁、什么时候、问了什么、让 AI 读过哪些代码」落盘到
 * {@code data/audit/yyyy-MM-dd.log}（按天轮转、只追加，不经过数据库）。
 *
 * <p><b>永久保留、不自动清理</b>：审计既是"借提问套取代码"的追责依据，也是提问量统计报表的原始底账
 * （见 {@code AskStatsService} 的历史导入）。文件全在 {@code data/audit/} 下，要归档或迁移直接拷目录即可。
 *
 * <p>作用不是阻止操作，而是让「借提问套取代码」的行为<b>可追溯、可问责</b>：
 * 管理员可以随时查看每个账号的提问与工具调用记录。文件只由服务端进程写入，
 * 普通账号没有任何读取途径；系统也只读不执行，文件本身不会被执行。
 *
 * <p>每次提问的最后一个字段是「这一轮用过的日志附件 id」（见 {@link #MAX_ATTACHMENT_IDS}）：
 * 审计详情据此挂出下载入口，所以那些附件会被钉住不再清理（{@code AttachmentService.pin}）——
 * 这条"永久保留"的链子是<b>两半</b>的，只改一半就会得到一批点不动的下载按钮。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** 分支、备注这类短字段落盘时的最大长度，防止单行过长。 */
    private static final int MAX_FIELD = 300;

    /**
     * 「问题」这一列落盘时的最大长度。
     *
     * <p>它比 {@link #MAX_FIELD} 宽得多，是因为「操作审计」的详情弹窗承诺给的是**完整内容**：
     * 原先这一列和分支/备注共用 300 字，超过 300 的问题在页面上永远只能看到开头一段加 {@code ...}，
     * 而审计文件是**永久保留的底账** —— 落盘时截掉了就再也补不回来，"他到底问了什么"没法核对。
     *
     * <p>4000 是"够用"与"单行不失控"的折中：一行一条的结构不变（写入前 {@link #safe} 会把制表符与换行
     * 换成空格），读侧按制表符切分、{@link AskStatsService} 按老行导入都不受影响。
     * <b>改小它等于把文件里已有的历史记录作废；改大只对之后的新记录生效。</b>
     */
    private static final int MAX_QUESTION = 4000;

    /** 工具调用轨迹（读过哪些文件）的最大长度。 */
    private static final int MAX_TRACE = 2000;

    /**
     * 审计行最后一个字段（附件 id 列表）的最大长度。
     *
     * <p>写法是 {@code "12,13"}。**只记 id、不记文件名**：审计行是"一行一条、制表符分隔"的，
     * 而文件名里完全可能有逗号、制表符，塞进去就把结构搅坏了；名字与体积由页面拿 id 回查
     * （见 {@code AuditController.attachLogs}）。老行没有这个字段，{@link #parse} 返回空串。
     */
    private static final int MAX_ATTACHMENT_IDS = 2000;

    /**
     * 一次查询最多扫描多少行原始记录（从新到旧），防止审计文件很大时拖慢接口。
     *
     * <p>撞到这个上限而这一页又没凑满时，{@link Page#isTruncated()} 是 true ——
     * 页面据此提示"更早的记录没扫到，请用筛选缩小范围"，而不是让管理员以为记录到此为止。
     */
    private static final int MAX_SCAN_LINES = 20000;

    private final AppProperties props;

    public AuditService(AppProperties props) {
        this.props = props;
    }

    private Path auditDir() {
        return Paths.get(props.getDataDir()).toAbsolutePath().normalize().resolve("audit");
    }

    /**
     * 记录一次提问分析（成功失败都记，便于追责）。
     *
     * @param toolTrace 这一轮里 AI 调用过的只读工具及其参数（含读过的文件路径），可为空
     * @param note      失败原因等补充说明，可为空
     * @param attachmentIds 这一轮真的用过（进过模型上下文）的日志附件 id，逗号分隔（见
     *                  {@link #MAX_ATTACHMENT_IDS}），可为空 —— 审计详情据此挂「下载」入口
     */
    public void recordAsk(String user, Long userId, String projectKey, String sessionKey, String question,
                          String branches, String model, int toolCalls, String toolTrace,
                          int answerChars, long elapsedMs, boolean ok, String note, String attachmentIds) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())
                + "\task\t" + safe(user)
                + "\t" + (userId == null ? "" : userId)
                + "\t" + safe(projectKey)
                + "\t" + safe(sessionKey)
                + "\t" + safe(truncate(question, MAX_QUESTION))
                + "\t" + safe(truncate(branches, MAX_FIELD))
                + "\t" + safe(model)
                + "\t" + toolCalls
                + "\t" + answerChars
                + "\t" + elapsedMs
                + "\t" + (ok ? "ok" : "error")
                + "\t" + safe(truncate(toolTrace, MAX_TRACE))
                + "\t" + safe(truncate(note, MAX_FIELD))
                // 第 16 个字段（老记录没有它，parse 会给空串）：只能加在最后，
                // 前 15 个的顺序与含义一个都不能动 —— 统计那边按它们比对历史数据
                + "\t" + safe(truncate(attachmentIds, MAX_ATTACHMENT_IDS));
        append(line);
    }

    /**
     * 记录一次「管理配置变更」（代码防套取的额度、项目成员调整等）。
     *
     * <p>行结构与 {@link #recordAsk} 保持一致，把变更摘要放在「问题」字段里，
     * 这样「操作审计」页不用改动就能显示"谁在什么时候把哪一项从多少改成了多少"；
     * 类型字段写 {@code setting}，直接看日志文件时也能一眼区分。
     *
     * @param note 变更类别（例如"安全配置变更""项目成员变更"），显示在记录末尾
     */
    public void recordSetting(String user, Long userId, String summary, String note) {
        recordEvent("setting", user, userId, summary, note);
    }

    /**
     * 记录一次「管理员下载了某次提问用过的日志附件」。
     *
     * <p>与 {@link #recordSetting} 同一行结构，类型写 {@code attachment}。之所以要记：
     * 这个下载口子是审计页上唯一能把"别人上传的日志原文"带到本地的动作，管理员取走一份
     * 同样得留痕 —— 平台其它地方的删除、清理都在审计里看得见，这一条不该是例外。
     * 只记文件名与附件 id（不记日志正文），与"审计里不落原文"的口径一致。
     *
     * @param summary 例如"下载日志附件：xxx.log（附件 12）"
     */
    public void recordAttachmentFetch(String user, Long userId, String summary, String note) {
        recordEvent("attachment", user, userId, summary, note);
    }

    /**
     * 记录一次「人工标注某次提问解决了没有」。
     *
     * <p>与 {@link #recordSetting} 同一行结构，类型写 {@code ask_mark}。
     * 只记标的值（已解决 / 未解决 / 不算问题 / 撤销）与这次提问的定位信息，
     * 没有备注正文可记 —— 这一版刻意没有备注框（口径与"审计里不落原文"一致）。
     *
     * <p>注意：默认值（没人标过时算的那一档）**不写审计行** —— 一次提问一条默认值是推导出来的，
     * 不是谁做的动作；审计只记人的动作，否则每次提问都要多一行噪声。
     *
     * @param summary 例如"提问标注：回答消息 #812 → 未解决（wms-prod、张三）"
     */
    public void recordAskMark(String user, Long userId, String summary, String note) {
        recordEvent("ask_mark", user, userId, summary, note);
    }

    /**
     * 记录一次「管理员从审计里下载了某次提问的问答」。
     *
     * <p>与 {@link #recordAttachmentFetch} 同一条口径、类型写 {@code transcript}：这是审计页上
     * 另一个把"内容"带到本地的动作（把提问与回答原文取走），同样得留痕。与附件下载分开成两种类型，
     * 是为了在审计页上能一眼分清"他取走的是上传的日志"还是"他取走的是问答原文"。
     *
     * <p>只记文件名、条数与字数，**不记问答正文** —— 与"审计里不落原文"一致
     * （审计行会进统计导入与页面展示，正文混进去就等于把回答又抄了一份到永久账上）。
     *
     * @param summary 例如"下载问答：问答-812.txt（统计行 812、提问 320 字、回答 4800 字）"
     */
    public void recordTranscriptFetch(String user, Long userId, String summary, String note) {
        recordEvent("transcript", user, userId, summary, note);
    }

    /** {@code setting} / {@code attachment} / {@code ask_mark} / {@code transcript} 这类"非提问"事件的公共落盘：
     * 字段布局与 ask 行完全一致（「提问统计」导入只认 {@code ask} 行，这几类不会被算成提问）。 */
    private void recordEvent(String type, String user, Long userId, String summary, String note) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())
                + "\t" + type + "\t" + safe(user)
                + "\t" + (userId == null ? "" : userId)
                + "\t" + ""
                + "\t" + ""
                + "\t" + safe(truncate(summary, MAX_QUESTION))
                + "\t" + ""
                + "\t" + ""
                + "\t" + 0
                + "\t" + 0
                + "\t" + 0
                + "\t" + "ok"
                + "\t" + ""
                + "\t" + safe(truncate(note, MAX_FIELD))
                + "\t" + "";
        append(line);
    }

    private void append(String line) {
        try {
            Path dir = auditDir();
            Files.createDirectories(dir);
            String file = new SimpleDateFormat("yyyy-MM-dd").format(new Date()) + ".log";
            Path target = dir.resolve(file);
            Files.write(target, (line + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("审计日志写入失败: {}", e.getMessage());
        }
    }

    /** 返回最近 maxLines 条审计记录（新的在前）。 */
    public List<String> tail(int maxLines) {
        List<Path> files = new ArrayList<Path>();
        Path dir = auditDir();
        if (Files.isDirectory(dir)) {
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.log")) {
                for (Path p : stream) {
                    files.add(p);
                }
            } catch (IOException ignore) {
                // ignore
            }
        }
        Collections.sort(files, new Comparator<Path>() {
            @Override
            public int compare(Path a, Path b) {
                return b.getFileName().toString().compareTo(a.getFileName().toString());
            }
        });
        List<String> out = new ArrayList<String>();
        for (Path f : files) {
            List<String> lines = tailLines(f, maxLines - out.size());
            for (int i = lines.size() - 1; i >= 0; i--) {
                out.add(lines.get(i));
                if (out.size() >= maxLines) {
                    return out;
                }
            }
        }
        return out;
    }

    /**
     * 只读文件末尾的若干行（够用就停）。
     *
     * <p>以前是 {@code Files.readAllLines} —— 当日审计文件长到几百 MB 时，管理员每翻一页
     * 都要把它整份读进内存再丢掉 99%。审计是追加写的，从尾部取行和整读的语义完全一致，
     * 所以这里从 256KB 的窗口起步，行数不够就按 4 倍放大，最坏情况才退化成读整个文件。
     *
     * <p>用 {@link FileTextUtil#readTail} 而不是按字节硬切：它会退到行边界上，
     * 不会把多字节字符切成两半（切一半会让严格 UTF-8 解码失败、整段静默变乱码）。
     */
    private static List<String> tailLines(Path f, int needLines) {
        if (needLines <= 0) {
            return Collections.emptyList();
        }
        long size;
        try {
            size = Files.size(f);
        } catch (IOException e) {
            return Collections.emptyList();
        }
        long window = 256L * 1024L;
        while (true) {
            List<String> lines;
            try {
                lines = TextUtil.splitLines(window >= size ? FileTextUtil.read(f) : FileTextUtil.readTail(f, window));
            } catch (IOException e) {
                return Collections.emptyList();
            }
            // 文件以换行结尾时 split 会多出一个空串，readAllLines 不会 —— 保持一致
            if (!lines.isEmpty() && lines.get(lines.size() - 1).trim().isEmpty()) {
                lines.remove(lines.size() - 1);
            }
            // 窗口是 4 倍放大的，可能一次读进远超 needLines 的行（最坏是整份文件）。
            // 这里按 MAX_SCAN_LINES 真正兜一次底，只留最后（最新）的那些，别让"上限"只是文档里的说法。
            if (lines.size() > MAX_SCAN_LINES) {
                lines = new ArrayList<String>(lines.subList(lines.size() - MAX_SCAN_LINES, lines.size()));
            }
            if (lines.size() >= needLines || window >= size) {
                return lines;
            }
            window *= 4L;
        }
    }

    /**
     * 审计页的额外筛选钩子（现在只有提问的「解决情况」用它）。
     *
     * <p>这个值**不在审计文件里** —— 标注是人事后改的，只存在 {@code t_ask_record}，
     * 所以由外面算好传进来（{@code AskMarkService.filterBy}），这里只负责"在扫描时套上"。
     *
     * <p>为什么不收完一页再过滤：本法是按"匹配的记录"做偏移分页的，
     * 先收满一页再筛会让页码与 {@link Page#isHasMore()} 全错位 ——
     * 用户名 / 日期那两个筛选同样是在扫描时做的（见 {@link #matches}），口径要一致。
     */
    public interface RowFilter {
        boolean accept(Map<String, Object> row);
    }

    /**
     * 查一页审计记录（新的在前），支持按用户 / 日期筛选。
     *
     * <p><b>分页是"从最新往回数"的偏移分页</b>：第 N 页得先把前 N 页的匹配记录也扫出来，才知道该跳过谁 ——
     * 审计是只追加的文本文件、没有索引，这是它唯一诚实的翻页方式。**故意不给 total**：
     * "一共多少条"要把永久保留的全部文件扫一遍，代价与收益不成比例；页面只报"还有没有下一页"。
     *
     * <p>扫描量由 {@link #MAX_SCAN_LINES} 兜住：翻得太深（或筛选条件太稀疏）时会凑不满这一页，
     * 返回值里的 {@code truncated} 说明"更早的原始行还没扫到"—— 这时候**不能**说"没有下一页"，
     * 页面据此提示管理员改用筛选，而不是让他以为记录到此为止（与上面那条"别静默返回空"同一口径）。
     *
     * <p>筛选日期时**按文件名挑出那几天的文件**再逐天读，而不是"先取最新两万行再过滤" ——
     * 审计文件永久保留，用后者查一个月前的记录会静默返回空，管理员只会以为"没有记录"。
     *
     * @param offset 跳过多少条匹配记录（{@code page * size}）
     * @param size   本页最多多少条
     * @param user   用户名关键字（模糊匹配，忽略大小写），可为空
     * @param from   起始日期 {@code yyyy-MM-dd}（含），可为空
     * @param to     结束日期 {@code yyyy-MM-dd}（含），可为空
     * @param filter 额外的一层筛选（{@link RowFilter}），可为 null
     */
    public Page page(int offset, int size, String user, String from, String to, RowFilter filter) {
        int skip = Math.max(0, offset);
        int want = Math.max(1, size);
        if (skip >= MAX_SCAN_LINES) {
            // 偏移量已经超过"一次扫描能到的深度"：再往回翻也只会是"没扫到"，
            // 直接说清楚（truncated），别去白读一遍文件
            return new Page(new ArrayList<Map<String, Object>>(), false, true);
        }
        // 多要一条：它存在就说明还有下一页
        Scanned scanned = scan(skip + want + 1, user, from, to, filter);
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (int i = skip; i < scanned.records.size() && items.size() < want; i++) {
            items.add(scanned.records.get(i));
        }
        return new Page(items, scanned.records.size() > skip + want, scanned.truncated);
    }

    /**
     * 从最新往回扫最多 limit 条匹配记录。
     *
     * @return 记录（新的在前）以及"原始行还没扫完"这个事实（见 {@link Scanned#isTruncated()}）
     */
    private Scanned scan(int limit, String user, String from, String to, RowFilter filter) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        boolean rawBudgetHit;
        if (TextUtil.isBlank(from) && TextUtil.isBlank(to)) {
            // 没给日期：只要最新的那些，从尾部读就够，不扫全目录
            List<String> lines = tail(MAX_SCAN_LINES);
            // tail 给满 MAX_SCAN_LINES 行 = 更早的原始行可能还没读到
            rawBudgetHit = lines.size() >= MAX_SCAN_LINES;
            collect(out, lines, limit, user, from, to, null, filter);
        } else {
            rawBudgetHit = false;
            // 同一条记录会被"窗口放大"重复读到（新窗口必然包含上一轮的尾部），用行内容去重，
            // 否则重复行会先把 limit 名额占满，真正更早的记录反而看不到。
            Set<String> seen = new HashSet<String>();
            for (Path f : listLogFiles(from, to)) {
                if (out.size() >= limit) {
                    break;
                }
                // 逐天从新到旧读：命中不够就把窗口放大（最坏情况退化成整读这一天），
                // 上限 MAX_SCAN_LINES 行 —— 一天两万条提问已经远超正常用量
                int need = Math.max(200, (limit - out.size()) * 4);
                boolean scannedAll = false;
                while (!scannedAll && out.size() < limit) {
                    List<String> lines = tailLines(f, need);
                    scannedAll = lines.size() < need;
                    // tailLines 给的是文件顺序（旧 → 新），而 collect 按"新的在前"消费，先倒过来
                    Collections.reverse(lines);
                    collect(out, lines, limit, user, from, to, seen, filter);
                    if (scannedAll) {
                        break;
                    }
                    if (need >= MAX_SCAN_LINES) {
                        // 这一天已经按上限读过了，更早的行没读 —— 这一天还没读完
                        rawBudgetHit = true;
                        break;
                    }
                    need = Math.min(MAX_SCAN_LINES, need * 4);
                }
            }
        }
        // 只有"没凑够想要的条数、又撞到扫描上限"才算说不清：凑够了就说明这一页是完整的
        return new Scanned(out, rawBudgetHit && out.size() < limit);
    }

    /** 一页审计记录：本页内容 + "还有没有下一页" + "有没有撞到扫描上限"。 */
    public static final class Page {

        private final List<Map<String, Object>> items;
        private final boolean hasMore;
        private final boolean truncated;

        Page(List<Map<String, Object>> items, boolean hasMore, boolean truncated) {
            this.items = items;
            this.hasMore = hasMore;
            this.truncated = truncated;
        }

        public List<Map<String, Object>> getItems() {
            return items;
        }

        /** 本页之外至少还有一条匹配记录。撞到扫描上限时它是 false，那种情况看 {@link #isTruncated()}。 */
        public boolean isHasMore() {
            return hasMore;
        }

        /**
         * 撞到了 {@link #MAX_SCAN_LINES} 行扫描上限：更早的原始行还没看，
         * 所以"后面还有没有记录"无从判断 —— 页面要据此提示改用筛选，而不是显示"没有更多了"。
         */
        public boolean isTruncated() {
            return truncated;
        }
    }

    /** 一次扫描的原始结果（内部用）：匹配到的记录 + 扫描是否撞到了上限。 */
    private static final class Scanned {

        private final List<Map<String, Object>> records;
        private final boolean truncated;

        Scanned(List<Map<String, Object>> records, boolean truncated) {
            this.records = records;
            this.truncated = truncated;
        }

        boolean isTruncated() {
            return truncated;
        }
    }

    /**
     * 把一批原始行（新到旧）解析、筛选并追加进结果，凑够 limit 就停。
     *
     * @param seen 已收过的原始行，用来跨"窗口放大"去重；不需要去重时传 null
     * @param filter 额外的一层筛选（{@link RowFilter}），可为 null
     */
    private void collect(List<Map<String, Object>> out, List<String> linesNewestFirst, int limit,
                         String user, String from, String to, Set<String> seen, RowFilter filter) {
        for (String line : linesNewestFirst) {
            if (out.size() >= limit) {
                return;
            }
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            if (seen != null && !seen.add(line)) {
                continue;
            }
            Map<String, Object> m = parse(line);
            if (matches(m, user, from, to) && (filter == null || filter.accept(m))) {
                out.add(m);
            }
        }
    }

    /**
     * 按日期范围挑出审计文件（新的在前）；日期为空则返回全部。
     *
     * <p>文件名就是 {@code yyyy-MM-dd.log}，直接比字符串即可 —— 不用打开文件看内容。
     */
    public List<Path> listLogFiles(String from, String to) {
        List<Path> files = new ArrayList<Path>();
        Path dir = auditDir();
        if (Files.isDirectory(dir)) {
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.log")) {
                for (Path p : stream) {
                    String day = dayOfFile(p);
                    if (day.isEmpty()) {
                        continue;
                    }
                    if (!TextUtil.isBlank(from) && day.compareTo(from.trim()) < 0) {
                        continue;
                    }
                    if (!TextUtil.isBlank(to) && day.compareTo(to.trim()) > 0) {
                        continue;
                    }
                    files.add(p);
                }
            } catch (IOException ignore) {
                // ignore
            }
        }
        Collections.sort(files, new Comparator<Path>() {
            @Override
            public int compare(Path a, Path b) {
                // 文件名倒序 = 日期从新到旧
                return b.getFileName().toString().compareTo(a.getFileName().toString());
            }
        });
        return files;
    }

    /** 一个审计文件里全部 ask 记录（按文件顺序，即从旧到新）；供统计报表导入历史用。 */
    public List<Map<String, Object>> readAsks(Path file) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        List<String> lines;
        try {
            lines = TextUtil.splitLines(FileTextUtil.read(file));
        } catch (IOException e) {
            log.warn("读取审计文件 {} 失败: {}", file.getFileName(), e.getMessage());
            return out;
        }
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            Map<String, Object> m = parse(line);
            if ("ask".equals(String.valueOf(m.get("type")))) {
                out.add(m);
            }
        }
        return out;
    }

    private static String dayOfFile(Path p) {
        String name = p.getFileName() == null ? "" : p.getFileName().toString();
        return name.length() >= 10 ? name.substring(0, 10) : "";
    }

    /** 把一行原始记录解析成结构化字段。 */
    private Map<String, Object> parse(String line) {
        String[] f = line.split("\t", -1);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("time", at(f, 0));
        m.put("type", at(f, 1));
        m.put("user", at(f, 2));
        m.put("userId", at(f, 3));
        m.put("projectKey", at(f, 4));
        m.put("sessionKey", at(f, 5));
        m.put("question", at(f, 6));
        m.put("branches", at(f, 7));
        m.put("model", at(f, 8));
        m.put("toolCalls", at(f, 9));
        m.put("answerChars", at(f, 10));
        m.put("elapsedMs", at(f, 11));
        m.put("status", at(f, 12));
        m.put("toolTrace", at(f, 13));
        m.put("note", at(f, 14));
        // 第 16 个字段（附件 id 列表）：老记录没有它，at() 会给空串，页面按"没有附件"处理
        m.put("attachmentIds", at(f, 15));
        return m;
    }

    private static boolean matches(Map<String, Object> m, String user, String from, String to) {
        if (user != null && !user.trim().isEmpty()) {
            String u = String.valueOf(m.get("user")).toLowerCase(Locale.ROOT);
            if (!u.contains(user.trim().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        String day = dayOf(String.valueOf(m.get("time")));
        if (from != null && !from.trim().isEmpty() && day.compareTo(from.trim()) < 0) {
            return false;
        }
        return to == null || to.trim().isEmpty() || day.compareTo(to.trim()) <= 0;
    }

    /** 取时间的日期部分（{@code yyyy-MM-dd}）；格式异常返回空串。 */
    private static String dayOf(String time) {
        return time != null && time.length() >= 10 ? time.substring(0, 10) : "";
    }

    /** 取第 i 个字段，缺失或为 null 时返回空串（老格式行也不会解析崩）。 */
    private static String at(String[] arr, int i) {
        return arr != null && i >= 0 && i < arr.length && arr[i] != null ? arr[i] : "";
    }

    /** 字段里的制表符/换行会破坏"一行一条"的结构，落盘前一律换成空格。 */
    private String safe(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\t", " ").replace("\r", " ").replace("\n", " ");
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
