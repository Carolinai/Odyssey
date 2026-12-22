package com.wms.analyzer.service;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.wms.analyzer.domain.AskRecord;
import com.wms.analyzer.repository.AskRecordKey;
import com.wms.analyzer.repository.AskRecordRepository;
import com.wms.analyzer.util.SimpleXlsx;
import com.wms.analyzer.util.TextUtil;

/**
 * 「从审计里下载问答」。
 *
 * <p>审计这本账永远只记「这次提问发生了」（谁、何时、在哪个项目、问了什么、用了哪些工具），
 * 而**回答正文它一个字都不记** —— 于是"事后想看看当时到底答了什么"就没有去处；会话里的原文
 * 又会在 {@code app.attachment.ttl-days}（默认 7 天）之后被 {@code CleanupJob.purgeSessions}
 * 连带删掉。这个服务补的就是这一块：把提问收尾时留下的**永久快照**
 * （{@code t_ask_record.question} / {@code answer_snapshot}）交出去。
 *
 * <p>三条口径：
 * <ol>
 *   <li><b>文件里只有提问和回答</b>，不带元信息 —— 提问人 / 项目 / 分支那些在审计页上本来就有，
 *       混进文件反而干扰"把这段问答贴进工单"这个用法。单条是一个 {@code .txt}，
 *       整批是**一个 Excel（一行一条问答、两列「提问 / 回答」）**——不是"一个问题一个文件"的压缩包，
 *       所以管理员拿到手就能排序、筛选、整表转发。</li>
 *   <li><b>没有快照就不假装有</b>：失败 / 中止的提问没有回答，本功能上线之前的老提问也没留快照，
 *       这两种一律返回 {@code null}，由接口回 404 并说清原因，而不是给一个空文件。</li>
 *   <li><b>取走要留痕</b>：与"下载日志附件"同一条口径，审计类型写 {@code transcript}
 *       （见 {@code AuditService.recordTranscriptFetch}），在审计页上与提问行一眼分得开。</li>
 * </ol>
 *
 * <p><b>同一条快照有三种取法</b>（{@link #FORMAT_TXT} / {@link #FORMAT_MARKDOWN} / {@link #FORMAT_JSON}），
 * 都在同一个接口上按 {@code format} 参数切换：{@code .txt} 是原来那份纯文本，{@code .md} 是
 * 带标题与出处的 Markdown（贴进文档、工单、Wiki 直接就有层级），{@code json} **不落文件** ——
 * 它只是把题面与答面原文交回页面，给"导出长图"那张 PNG 当素材（图仍然是浏览器画的，
 * 见 {@code app.js} 的 `tx*` 那一段）。三种取法都要系统管理员、都只认统计行 id、都落一行审计：
 * 多出一个 {@code format} 不等于多出一个出口。
 *
 * <p>xlsx 由 {@link SimpleXlsx} 现拼（不为这一个导出引 Apache POI，理由见那个类的注释与
 * {@code docs/adr/0014-transcript-export-xlsx.md}）。
 */
@Service
public class TranscriptService {

    private static final Logger log = LoggerFactory.getLogger(TranscriptService.class);

    /**
     * 一次导出最多装多少条。
     *
     * <p><b>这不是"能导多少"的天花板，而是"一次点下去别把服务拖死"的保险</b>：工作表现在是逐行写进
     * zip（{@link SimpleXlsx#writeTo(java.io.OutputStream)}），堆里留下的是压缩后的那一份；真正占
     * 内存的是这里 {@code picked} 列表里攒着的回答原文，所以另一个闸门是下面的字数。
     *
     * <p>取 20000，与审计扫描窗口（{@code AuditService.MAX_SCAN_LINES} = 20000）同一个量级 ——
     * 一页一页往回翻到底也只有这么多原始行，再往外放开没有实际意义。撞到上限时**少装几条**，
     * 让管理员自己把筛选缩窄 —— 不静默截断。
     *
     * <p>公开是为了让整批导出（{@code AuditController.collectTranscripts}）在收够这么多条时
     * 就停止翻页：再往回翻也只会在 {@link #export} 里被挡掉，白扫一遍审计文件。
     */
    public static final int MAX_ARCHIVE_RECORDS = 20000;

    /**
     * 一次导出的正文字数上限（提问 + 回答的字符总数）。
     *
     * <p>与条数上限是两个方向：条数防"很多条短的"，这个防"少数几条巨长的"。3000 万字大约是
     * 一万条中等长度问答的量级，UTF-16 下峰值在几十 MB 这一档。撞到它的多半是"回答里贴了整份日志"
     * 的极端库 —— 那种量更该用 {@code scripts/export-qna.ps1} 离线导（不经过页面与堆）。
     */
    private static final long MAX_ARCHIVE_CHARS = 30_000_000L;

    private static final String TITLE_QUESTION = "【提问】";
    private static final String TITLE_ANSWER = "【回答】";

    /** 单条问答的三种取法（接口上用 {@code ?format=} 选，缺省是 {@link #FORMAT_TXT}）。 */
    public static final String FORMAT_TXT = "txt";
    public static final String FORMAT_MARKDOWN = "md";
    public static final String FORMAT_JSON = "json";

    /** {@code .txt} 沿用老行为（二进制流 + 浏览器直接落盘）；{@code .md} 给正文该有的类型。 */
    private static final String TYPE_TXT = "application/octet-stream";
    private static final String TYPE_MARKDOWN = "text/markdown;charset=UTF-8";

    /** 整批导出的表：工作表名与两列表头。 */
    private static final String SHEET_NAME = "问答";
    private static final String HEAD_QUESTION = "提问";
    private static final String HEAD_ANSWER = "回答";

    /**
     * 单元格放不下时的说明（跟在截断内容后面）。
     *
     * <p>Excel 单格上限 32767 字（{@link SimpleXlsx#MAX_CELL_CHARS} 已是留过余量的值），
     * 不截断整份文件都打不开；截断了必须**说清去哪儿取全文**，否则读者会以为回答就到此为止。
     */
    private static final String CLIP_NOTE = "\n…（内容过长，已截断；可在「操作审计」详情里点「下载问答」取走全文）";

    private final AskRecordRepository repository;
    private final AuditService auditService;

    public TranscriptService(AskRecordRepository repository, AuditService auditService) {
        this.repository = repository;
        this.auditService = auditService;
    }

    // ------------------------------------------------------------ 单条

    /** 接口上的 {@code ?format=} 认不认得。认不出要明确报错，别静默退回 txt 让管理员拿错文件。 */
    public static boolean isFormat(String format) {
        return FORMAT_TXT.equals(format) || FORMAT_MARKDOWN.equals(format) || FORMAT_JSON.equals(format);
    }

    /**
     * 取一条问答，交给接口当文件流回给管理员。
     *
     * @param id 统计行 id（审计页那一行上带的 {@code askRecordId}）
     * @return 文件内容与文件名；**这一条没有存过问答**（失败 / 中止 / 本功能上线前的老提问）返回 null
     */
    public Transcript file(Long id, String operator, Long operatorId) {
        return file(id, operator, operatorId, FORMAT_TXT);
    }

    /**
     * 取一条问答当文件（{@code txt} 或 {@code md}）。
     *
     * @param format {@link #FORMAT_TXT} / {@link #FORMAT_MARKDOWN}；{@code json} 走 {@link #sheet}
     */
    public Transcript file(Long id, String operator, Long operatorId, String format) {
        AskRecord r = pick(id);
        if (r == null) {
            return null;
        }
        boolean md = FORMAT_MARKDOWN.equals(format);
        String name = "问答-" + id + (md ? ".md" : ".txt");
        byte[] body = (md ? renderMarkdown(r) : render(r)).getBytes(StandardCharsets.UTF_8);
        log.info("账号 {}「{}」从审计里下载问答（{}）：统计行 {}", operatorId, operator, format, id);
        auditService.recordTranscriptFetch(operator, operatorId,
                (md ? "下载问答 Markdown：" : "下载问答：") + name
                        + "（统计行 " + id + "、提问人 " + orDash(r.getUserName())
                        + "、提问 " + chars(r.getQuestion()) + " 字、回答 " + chars(r.getAnswerSnapshot())
                        + " 字）",
                "审计下载");
        return new Transcript(name, body, md ? TYPE_MARKDOWN : TYPE_TXT);
    }

    /**
     * 把一条问答的**题面与答面原文**交回页面，给「导出图片」那张长图当素材。
     *
     * <p>为什么不让页面自己拼：题面在审计行里有，答面只存在 {@code t_ask_record.answer_snapshot}
     * 上（会话消息 7 天后就被清了）。所以这里回一次原文，页面拿到后用 `renderMarkdown` 排成 DOM、
     * 再画成 PNG —— 与回答下面那颗「导出图片」走的是同一套前端渲染（{@code app.js} 的 `tx*`）。
     *
     * <p>**不落文件**、也不许被当成"第二个正文出口"：它取的就是这个接口本来就能整份下载的同一段字，
     * 权限、id 口径、审计留痕都与 {@link #file} 一字不差 —— 区别只是排版交给浏览器。
     *
     * @return 题面 / 答面 / 出处（时间、提问人、项目、模型）；没有快照返回 null
     */
    public Map<String, Object> sheet(Long id, String operator, Long operatorId) {
        AskRecord r = pick(id);
        if (r == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", r.getId());
        m.put("time", askedAt(r));
        m.put("user", r.getUserName());
        m.put("projectName", projectOf(r));
        m.put("projectKey", r.getProjectKey());
        m.put("model", r.getModelName());
        m.put("question", r.getQuestion());
        m.put("answer", r.getAnswerSnapshot());
        log.info("账号 {}「{}」从审计里取问答快照（页面上导出图片）：统计行 {}", operatorId, operator, id);
        auditService.recordTranscriptFetch(operator, operatorId,
                "取问答快照导出图片（统计行 " + id + "、提问人 " + orDash(r.getUserName())
                        + "、提问 " + chars(r.getQuestion()) + " 字、回答 " + chars(r.getAnswerSnapshot()) + " 字）",
                "审计下载");
        return m;
    }

    /** 有快照才算"这一条下载得到" —— 三种取法共用一条判据。 */
    private AskRecord pick(Long id) {
        AskRecord r = id == null ? null : repository.findById(id).orElse(null);
        return (r == null || !hasSnapshot(r)) ? null : r;
    }

    // ------------------------------------------------------------ 整批导出

    /**
     * 把一页审计记录里**有问答的那些**导成**一个 Excel**（一行一条问答，两列「提问」「回答」）。
     *
     * <p>筛选口径与页面上看到的完全一致：装的就是这一页里 {@code hasTranscript} 为真的那些行
     * （见 {@code AuditController.attachTranscripts}），所以"页面上有几条可下载"与"表里有几行"
     * 永远对得上。
     *
     * <p><b>为什么是一个 xlsx 而不是"一个问题一个文件"的 zip</b>：拿这批问答的人要的是
     * "能看、能搜、能整表转发"，一份文件里一行一条才对得上这个用法；压缩包还得先解压、
     * 再一个个点开。取舍见 {@code docs/adr/0014-transcript-export-xlsx.md}。
     *
     * @param items 审计行（已带 {@code askRecordId} / {@code hasTranscript}）
     * @param from  起始日期（写进文件名，空 = all）
     * @param to    结束日期（写进文件名，空 = all）
     * @return xlsx 字节 + 文件名；一条都没有可下载的返回 null
     *
     * <p><b>先收齐、再开写，所以"一条都没有"还能回 404</b>：xlsx 现在逐行写进 zip
     * （{@link SimpleXlsx#writeTo(java.io.OutputStream)}），但那 404 判据得在写出第一个字节之前
     * 定下来 —— 响应头一发，状态码就改不了了。代价是回答原文要在 {@code picked} 里攒一会儿，
     * 于是上面那两道上限（条数 + 字数）留着当保险：它们是**保险丝**，不是"能导多少"的天花板。
     */
    public Transcript export(List<Map<String, Object>> items, String from, String to,
                             String operator, Long operatorId) {
        List<AskRecord> picked = new ArrayList<AskRecord>();
        boolean capped = false;
        long chars = 0;
        List<Map<String, Object>> rows = items == null ? new ArrayList<Map<String, Object>>() : items;
        for (Map<String, Object> it : rows) {
            if (!Boolean.TRUE.equals(it.get("hasTranscript"))) {
                continue;
            }
            Long id = toLong(it.get("askRecordId"));
            AskRecord r = id == null ? null : repository.findById(id).orElse(null);
            if (r == null || !hasSnapshot(r)) {
                // 列表是刚查的，这里理论上不该落空；真落了（并发被清理）就跳过，
                // 不让一条坏行毁掉整份导出
                continue;
            }
            if (picked.size() >= MAX_ARCHIVE_RECORDS
                    || (!picked.isEmpty() && chars >= MAX_ARCHIVE_CHARS)) {
                capped = true;
                break;
            }
            picked.add(r);
            chars += chars(r.getQuestion()) + chars(r.getAnswerSnapshot());
        }
        if (picked.isEmpty()) {
            return null;
        }
        String name = "问答-" + dayOrAll(from) + "_" + dayOrAll(to) + ".xlsx";
        byte[] bytes = xlsx(picked);
        log.info("账号 {}「{}」从审计里导出问答 Excel：{} 条、约 {} 字{}",
                operatorId, operator, picked.size(), chars, capped ? "（已到单次上限）" : "");
        auditService.recordTranscriptFetch(operator, operatorId,
                "导出问答 Excel：" + name + "（" + picked.size() + " 条、约 " + chars + " 字"
                        + (capped ? "；已到单次上限（" + MAX_ARCHIVE_RECORDS + " 条）或体积上限，更早的没装进来" : "")
                        + "）",
                "审计下载");
        return new Transcript(name, bytes);
    }

    /** 一行一条问答：只有提问与回答两列（口径见类注释）。 */
    private static byte[] xlsx(List<AskRecord> records) {
        SimpleXlsx book = new SimpleXlsx(SHEET_NAME, HEAD_QUESTION, HEAD_ANSWER);
        for (AskRecord r : records) {
            book.row(cellText(r.getQuestion()), cellText(r.getAnswerSnapshot()));
        }
        return book.toBytes();
    }

    /**
     * 一格内容：空值就留空格子（不写 {@code -} —— 那在表格里看着像内容），
     * 太长则先截到 Excel 单格上限以内、再补一句"已截断"。
     */
    private static String cellText(String s) {
        String text = s == null ? "" : s;
        int limit = SimpleXlsx.MAX_CELL_CHARS - CLIP_NOTE.length();
        if (text.length() <= limit) {
            return text;
        }
        log.warn("问答内容超过单元格上限（{} 字），已截断", text.length());
        return text.substring(0, limit) + CLIP_NOTE;
    }

    // ------------------------------------------------------------ 拼单条文件内容

    /** 单条的文件内容：只有提问与回答。 */
    private static String render(AskRecord r) {
        return TITLE_QUESTION + "\n" + orDash(r.getQuestion()) + "\n\n"
                + TITLE_ANSWER + "\n" + orDash(r.getAnswerSnapshot()) + "\n";
    }

    /**
     * 同一条问答的 Markdown 版：一级标题 + 一行出处 + 两个二级标题。
     *
     * <p>为什么出处只写"时间 · 提问人 · 项目 · 模型"这一行：Markdown 是要贴进文档 / 工单 / Wiki 的，
     * 顶部塞一堆键值对反而不好看；这一行足够回答"这段问答是哪次、谁的"。
     *
     * <p>正文**原样交出**（答面本身就是 Markdown）：不再包代码块、不再转义 —— 转义会让表格、
     * 代码块、强调全都变成字面量。
     */
    private static String renderMarkdown(AskRecord r) {
        return "# 智能问答 · 提问与回答\n\n"
                + "> " + orDash(askedAt(r)) + " ｜ " + orDash(r.getUserName()) + " ｜ "
                + orDash(projectOf(r)) + " ｜ " + orDash(r.getModelName()) + "\n\n"
                + "## 提问\n\n" + orDash(r.getQuestion()) + "\n\n"
                + "## 回答\n\n" + orDash(r.getAnswerSnapshot()) + "\n";
    }

    /** 提问时间：{@code createdAt} 到秒；读不出来就退回统计用的 {@code askDay}。 */
    private static String askedAt(AskRecord r) {
        Date d = r.getCreatedAt();
        if (d == null) {
            return r.getAskDay();
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(d);
    }

    /** 项目名（取不到就退回项目键）：Markdown 的出处行与 JS 的文件名都靠它。 */
    private static String projectOf(AskRecord r) {
        return TextUtil.isBlank(r.getProjectName()) ? r.getProjectKey() : r.getProjectName();
    }

    private static boolean hasSnapshot(AskRecord r) {
        return r.getAnswerSnapshot() != null && !r.getAnswerSnapshot().trim().isEmpty();
    }

    // ------------------------------------------------------------ 列表用：把审计行对回统计行

    /**
     * 把这一页审计行对回它们的统计行（只取定位信息，不含回答正文）。
     *
     * <p>做法：按「人 + 日期」把候选行一次捞回来，再在内存里按
     * {@link AskStatsService#dedupeKey} 对上 —— 那个键正是历史导入判重、以及「解决情况」
     * 摊到审计行上用的同一个键，所以两边本来就能对上。
     *
     * <p>捞的是"这一页里出现过的人 × 这一段日期"，不是全表：审计页一页 100 行，
     * 日期又已经被筛选收窄过，候选量是"某人某天问了几次"这个量级。取不到时只让"下载入口"消失，
     * 不让整页审计打不开（下面的 catch）。
     */
    public Map<String, AskRecordKey> keysOf(List<Map<String, Object>> items, String from, String to) {
        Map<String, AskRecordKey> out = new LinkedHashMap<String, AskRecordKey>();
        if (items == null || items.isEmpty()) {
            return out;
        }
        Set<Long> users = new LinkedHashSet<Long>();
        String minDay = null;
        String maxDay = null;
        for (Map<String, Object> it : items) {
            if (!"ask".equals(String.valueOf(it.get("type")))) {
                continue;
            }
            Long uid = toLong(it.get("userId"));
            if (uid == null) {
                // 老记录 / 脏行：没有 userId 就没法按人捞，这一条退化成"没有问答可下载"
                continue;
            }
            users.add(uid);
            String day = dayOf(it.get("time"));
            if (day != null) {
                minDay = min(minDay, day);
                maxDay = max(maxDay, day);
            }
        }
        if (users.isEmpty()) {
            return out;
        }
        // 日期范围取"页面上这一页实际出现的天"与"筛选给定的天"的并集：筛选为空时就用页面里的天，
        // 筛了就用筛选的 —— 两种都不至于因为跨天而对不上（多取几天只是多几行候选，不改变结果）
        String fromDay = boundLow(minDay, from);
        String toDay = boundHigh(maxDay, to);
        List<AskRecordKey> keys;
        try {
            keys = repository.transcriptKeys(users, fromDay, toDay);
        } catch (RuntimeException e) {
            log.warn("查询问答定位信息失败（审计页照常显示，只是不给下载入口）: {}", GitService.rootMessage(e));
            return out;
        }
        for (AskRecordKey k : keys) {
            out.put(AskStatsService.dedupeKey(k), k);
        }
        return out;
    }

    // ------------------------------------------------------------ 小工具

    private static Long toLong(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 审计行的时间形如 {@code yyyy-MM-dd HH:mm:ss}，取前 10 位当"天"。 */
    private static String dayOf(Object time) {
        String s = time == null ? "" : String.valueOf(time);
        return s.length() >= 10 ? s.substring(0, 10) : null;
    }

    /**
     * 查询区间的下界：优先用筛选给的那天（管理员就是这么筛的），没筛就用这一页里最早的那天。
     *
     * <p>两个都没有时才落到 {@code 1970-01-01}：那意味着"这一页的时间字段一个都解析不出来"，
     * 属于审计行格式坏了 —— 这时按"不设下界"处理，宁可多捞几行候选，也不要因为缺一个边界
     * 整页都点不动。
     */
    private static String boundLow(String pageDay, String filterDay) {
        String f = TextUtil.isBlank(filterDay) ? null : filterDay.trim();
        if (f != null) {
            return f;
        }
        return pageDay == null ? "1970-01-01" : pageDay;
    }

    /** 查询区间的上界：与 {@link #boundLow} 对称，两个都没有时按"不设上界"处理。 */
    private static String boundHigh(String pageDay, String filterDay) {
        String f = TextUtil.isBlank(filterDay) ? null : filterDay.trim();
        if (f != null) {
            return f;
        }
        return pageDay == null ? "9999-12-31" : pageDay;
    }

    private static String min(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static String max(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** 日期缺省写成 {@code all}：文件名里要能看出"没筛日期"，不能成一个空档。 */
    private static String dayOrAll(String d) {
        if (TextUtil.isBlank(d)) {
            return "all";
        }
        String s = d.trim();
        // 只留 yyyy-MM-dd：它进文件名，别的东西（路径分隔符之类）一个都不能带
        return s.length() > 10 ? s.substring(0, 10) : s;
    }

    private static int chars(String s) {
        return s == null ? 0 : s.length();
    }

    private static String orDash(String s) {
        return TextUtil.isBlank(s) ? "-" : s;
    }

    /** 一个待下载的文件（名字 + 内容 + 类型）。 */
    public static final class Transcript {
        private final String fileName;
        private final byte[] content;
        private final String contentType;

        public Transcript(String fileName, byte[] content) {
            this(fileName, content, TYPE_TXT);
        }

        public Transcript(String fileName, byte[] content, String contentType) {
            this.fileName = fileName;
            this.content = content;
            this.contentType = contentType;
        }

        public String getFileName() {
            return fileName;
        }

        public byte[] getContent() {
            return content;
        }

        /** 接口直接拿它设 {@code Content-Type}：{@code txt} 与 {@code md} 各是各的。 */
        public String getContentType() {
            return contentType;
        }
    }
}
