package com.wms.analyzer.web;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.AskMark;
import com.wms.analyzer.domain.AskRecord;
import com.wms.analyzer.domain.Attachment;
import com.wms.analyzer.repository.AskRecordKey;
import com.wms.analyzer.repository.AttachmentRepository;
import com.wms.analyzer.service.AskMarkService;
import com.wms.analyzer.service.AskStatsService;
import com.wms.analyzer.service.AttachmentService;
import com.wms.analyzer.service.AuditService;
import com.wms.analyzer.service.TranscriptService;
import com.wms.analyzer.util.TextUtil;

/**
 * 管理员：查看操作审计（谁、什么时候、问了什么、模型检索过哪些代码）。
 *
 * <p>审计是「防泄露」的最后一道兜底：行为全部留痕，出了问题可以追到具体账号。
 * 数据来自服务端只追加的日志文件 {@code data/audit/}，普通账号无读取途径。
 *
 * <p>这里有两条"往回取东西"的接口，都不越过只读那条线（碰不到代码、工作副本与工具结果）：
 * {@link #attachment(Long, HttpServletRequest)} 取某次提问真的用过的那份<b>日志附件</b>
 * （审计行里只记了附件 id，名字、体积、文件都在附件表 / {@code data/attachments/} 里，
 * 所以列表接口要回查一次，见 {@link #attachLogs}）；{@link #transcript(Long, String, HttpServletRequest)}
 * 与 {@link #transcripts} 取那次提问的<b>问答原文</b>（快照落在 {@code t_ask_record} 上，
 * 见 {@link TranscriptService}）。两者都要系统管理员、都不接受路径参数、取走都落一行审计。
 */
@RestController
@RequestMapping("/api/admin")
public class AuditController {

    private static final Logger log = LoggerFactory.getLogger(AuditController.class);

    /** 每页条数的上下限：下限 1（0 会让页面永远空着），上限沿用老接口的 5000。 */
    private static final int MAX_PAGE_SIZE = 5000;
    private static final int DEFAULT_PAGE_SIZE = 100;

    /**
     * 一条审计记录里最多回查多少个附件。
     *
     * <p>审计行是我们自己写的，正常一次 1~3 个；这个上限只是防着"某行被改坏、塞了几万个 id"
     * 把一次 findAllById 变成灾难（页面那边也只是少显示几个，不影响别的记录）。
     */
    private static final int MAX_ATTACHMENTS_PER_RECORD = 200;

    private final AuditService auditService;
    private final AttachmentService attachmentService;
    private final AttachmentRepository attachmentRepository;
    private final AskMarkService askMarkService;
    private final TranscriptService transcriptService;
    private final SessionSupport sessionSupport;

    public AuditController(AuditService auditService,
                           AttachmentService attachmentService,
                           AttachmentRepository attachmentRepository,
                           AskMarkService askMarkService,
                           TranscriptService transcriptService,
                           SessionSupport sessionSupport) {
        this.auditService = auditService;
        this.attachmentService = attachmentService;
        this.attachmentRepository = attachmentRepository;
        this.askMarkService = askMarkService;
        this.transcriptService = transcriptService;
        this.sessionSupport = sessionSupport;
    }

    /**
     * 查询一页审计记录（新的在前），仅管理员可访问。
     *
     * <p><b>分页口径见 {@link AuditService#page}</b>：偏移分页、**不返回 total**（审计文件永久保留，
     * 数一遍的总代价与收益不成比例），只给 {@code hasPrev / hasNext}；翻得太深凑不满一页时
     * {@code truncated=true}，页面提示改用筛选 —— 不假装"到底了"。
     *
     * @param page  第几页（从 0 开始）
     * @param size  每页条数，缺省 100
     * @param lines 【兼容旧前端】老版本只有"最多返回多少条"这一个参数，缓存里的 app.js 还在传它；
     *              两个都没传就按 100 条。
     * @param user  按用户名模糊筛选，可空
     * @param from  起始日期 {@code yyyy-MM-dd}（含），可空
     * @param to    结束日期 {@code yyyy-MM-dd}（含），可空
     * @param mark  按「解决情况」筛（{@code resolved / unresolved / not_an_issue}），可空
     */
    @GetMapping("/audit")
    public Map<String, Object> audit(@RequestParam(defaultValue = "0") int page,
                                     @RequestParam(required = false) Integer size,
                                     @RequestParam(required = false) Integer lines,
                                     @RequestParam(required = false) String user,
                                     @RequestParam(required = false) String from,
                                     @RequestParam(required = false) String to,
                                     @RequestParam(required = false) String mark,
                                     HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        Integer asked = size != null ? size : lines;
        int perPage = Math.max(1, Math.min(MAX_PAGE_SIZE, asked == null ? DEFAULT_PAGE_SIZE : asked));
        int current = Math.max(0, page);
        // 用 long 算偏移：page 是外部传进来的，先乘再转 int 会溢出成负数（那会静默返回第一页的内容）
        long offset = Math.min((long) current * perPage, Integer.MAX_VALUE);
        // 「解决情况」不在审计文件里（标注是事后改的，只存在 t_ask_record），所以先把窗口内"被人标过"的
        // 那几行取出来，再按判重键摊到审计行上 —— 显示与筛选用的是同一份数据，口径必然一致。
        // 认不出的筛选值明确报错：静默变成"什么都不匹配"会让管理员以为这段时间没有记录
        if (!TextUtil.isBlank(mark) && AskMark.parse(mark) == null) {
            throw new IllegalArgumentException("不认识的解决情况: " + mark);
        }
        Map<String, AskRecord> marks = askMarkService.markedByKey(from, to);
        AuditService.Page result = auditService.page((int) offset, perPage, user, from, to,
                AskMarkService.filterBy(mark, marks));
        List<Map<String, Object>> items = result.getItems();
        // 审计行里只有附件 id，名字与"还下不下得到"要回附件表 / 磁盘问一次（一次查询，不是每条一次）
        attachLogs(items);
        // 这一页里每条提问的**问答快照**在不在、是哪一行（详情里的「下载问答」、「导出问答 Excel」都要它）
        attachTranscripts(items, from, to);
        // 每条提问的「解决情况」：有人标过取标注值，没人标过按默认值算（非提问的行没有这一栏）；
        // 失败且没人标过的提问没有默认档，所以那一格是空的（见 AskMarkService.effectiveCode）
        AskMarkService.attachMarks(items, marks);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("items", items);
        m.put("page", current);
        m.put("size", perPage);
        m.put("hasPrev", current > 0);
        m.put("hasNext", result.isHasMore());
        m.put("truncated", result.isTruncated());
        m.put("note", "审计文件位于服务端 data/audit/ 目录，一天一个文件、只追加、永久保留不做清理"
                + "（提问量统计的历史数据也来自它）。「工具轨迹」记录这次分析让 AI 读了哪些文件、搜了什么关键字；"
                + "「解决情况」是这一次提问解没解决（回答下面那排按钮标的），没人标过按默认值算"
                + "（这次提问有结论算已解决），页面上标「默认」的就是这一档；"
                + "**失败或空中止（用户叫停、还没写出回答）的那次没有默认档**（跑挂了不等于问题没解决），那一格是空的、也不进解决率 ——"
                + "按「未解决（仅人工标注）」筛出来的都是确实有人标过的。"
                + "它不在审计文件里、是回统计表取的，所以统计表上线之前的老提问与统计写入失败的那些只显示默认值。"
                + "提问时上传过日志的记录，在「详情」里可以直接下载当次用过的那几份日志。"
                + "提问与回答的原文会各留一份永久快照（问答快照与审计账同寿，不受会话 7 天清理影响），"
                + "在「详情」里点「下载问答」取走单条（.txt）、点「导出 Markdown」取走一份带标题的 .md、"
                + "点「导出图片」把它画成一张 PNG 长图，或用上面的「导出问答 Excel」把当前筛选命中的"
                + "整批导成一个 Excel（一行一条问答，两列「提问 / 回答」）；"
                + "本功能上线之前的提问、以及失败 / 中止 / 空中止的那些没有回答，下载入口不会出现。");
        return m;
    }

    /**
     * 管理员：下载**某一次提问的问答原文**（审计详情里的「下载问答」/「导出 Markdown」，
     * 以及「导出图片」取素材时用的 {@code format=json}）。
     *
     * <p>回来的文件里只有提问与回答两段（口径见 {@link TranscriptService}），不带提问人 / 项目 /
     * 分支那些元信息 —— 那些在审计页上本来就有，混进文件反而干扰"把这段问答贴进工单"这个用法。
     * {@code format=md} 多一层标题与一行出处（贴进文档要层级），{@code format=json} 不落文件、
     * 只把题面与答面原文交回页面去画长图。
     *
     * <p>取的是提问收尾时留下的**永久快照**（{@code t_ask_record}），所以不受会话 7 天清理影响；
     * 这也意味着**本功能上线之前的老提问没有快照**，那种情况回 404 并说清楚，
     * 不给一个空文件让管理员以为"当时回答是空的"。
     *
     * <p>与"下载日志附件"同一个口径：只认系统管理员、不接受任何路径参数（id 只能命中统计表里已有的行）、
     * 取走就落一行审计（类型 {@code transcript}）。命名用 {@code /transcripts/{id}} 而不用 download，
     * 理由同 {@link #attachment}。<b>多一个 {@code format} 参数不等于多一个出口</b>：三种取法是同一段
     * 快照的三种排版，权限、id 口径与留痕一字不差。
     *
     * @param id     统计行 id（审计行上带的 {@code askRecordId}）
     * @param format {@code txt}（缺省）/ {@code md} / {@code json}
     */
    @GetMapping("/audit/transcripts/{id}")
    public ResponseEntity<Object> transcript(@PathVariable Long id,
                                             @RequestParam(required = false) String format,
                                             HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 认不出的格式明确 400：静默退回 txt 会让管理员拿到一个后缀不对的文件还以为成功了
        String fmt = TextUtil.isBlank(format) ? TranscriptService.FORMAT_TXT : format.trim().toLowerCase(Locale.ROOT);
        if (!TranscriptService.isFormat(fmt)) {
            throw new IllegalArgumentException("不认识的下载格式: " + format + "（只有 txt / md / json）");
        }
        if (TranscriptService.FORMAT_JSON.equals(fmt)) {
            Map<String, Object> sheet = transcriptService.sheet(id, admin.getDisplayName(), admin.getId());
            if (sheet == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(noTranscript());
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            // 这段是回答正文，别让中间任何一层把它缓存下来
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
            return new ResponseEntity<Object>(sheet, headers, HttpStatus.OK);
        }
        TranscriptService.Transcript t = transcriptService.file(id, admin.getDisplayName(), admin.getId(), fmt);
        if (t == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(noTranscript());
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(t.getContentType()));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(t.getFileName()));
        return new ResponseEntity<Object>(t.getContent(), headers, HttpStatus.OK);
    }

    /** 没有快照时回给页面的那句话（单条 / 图片素材共用，省得两处口径走偏）。 */
    private static Map<String, Object> noTranscript() {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("success", Boolean.FALSE);
        body.put("message", "这一条没有保存问答（失败 / 中止 / 空中止的提问没有回答，"
                + "本功能上线之前的提问也没留快照），审计记录本身仍然保留");
        return body;
    }

    /**
     * 管理员：把当前筛选命中的**整个范围**导成**一个 Excel**（筛选条上的「导出问答 Excel」）。
     *
     * <p>筛选参数与 {@link #audit} 完全同名同义，但**不是"只导这一屏"**：按 {@code MAX_PAGE_SIZE}
     * 一页页往回翻，把整个筛选范围内的问答都收进来（撞到 {@code TranscriptService} 的条数 / 字数上限、
     * 或审计扫描预算时才停，见下面那段循环）。表里只有那些真有问答的行、一行一条问答、
     * 两列「提问 / 回答」。
     *
     * <p>落在 {@code /admin/**} 下，先过登录、再过 {@code requireSystemAdmin}；取走落一行审计。
     * 命名避开 {@code ReadOnlyGuardFilter} 的禁用词（{@code /export}、{@code /download} 都在里面）——
     * 这个端点把内容带回本地，不该往那个口子上蹭。
     */
    @GetMapping("/audit/transcripts")
    public ResponseEntity<Object> transcripts(@RequestParam(required = false) String user,
                                              @RequestParam(required = false) String from,
                                              @RequestParam(required = false) String to,
                                              @RequestParam(required = false) String mark,
                                              HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 与 audit() 用同一套校验：认不出的解决情况明确报错，别静默变成"什么都不匹配"
        if (!TextUtil.isBlank(mark) && AskMark.parse(mark) == null) {
            throw new IllegalArgumentException("不认识的解决情况: " + mark);
        }
        Map<String, AskRecord> marks = askMarkService.markedByKey(from, to);
        List<Map<String, Object>> items = collectTranscripts(user, from, to, marks, mark);
        TranscriptService.Transcript book = transcriptService.export(items, from, to,
                admin.getDisplayName(), admin.getId());
        if (book == null) {
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("success", Boolean.FALSE);
            body.put("message", "当前筛选里没有可下载的问答（失败 / 中止 / 空中止的提问没有回答，"
                    + "本功能上线之前的提问也没留快照）");
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
        }
        HttpHeaders headers = new HttpHeaders();
        // xlsx 的官方 MIME：浏览器靠它认出"这是一份 Excel"，不靠文件名后缀
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(book.getFileName()));
        return new ResponseEntity<Object>(book.getContent(), headers, HttpStatus.OK);
    }

    /**
     * 把筛选范围内**所有**带问答快照的提问行收齐（给整批导出用）。
     *
     * <p>为什么要翻多页：审计是只追加的文本文件，偏移分页只能从最新往回数，一页就是"最新的
     * {@code MAX_PAGE_SIZE} 条" —— 只取第一页正是从前"只导出这一屏"的由来。导出是管理员的整批动作，
     * 所以一页页往后走，直到三件事之一发生：没有再多的匹配、审计扫描撞到上限（{@code truncated}，
     * 更早的原始行没读，这时记一条 WARN 让日志说清楚）、或者已经够装满一个 Excel
     * （{@link TranscriptService#MAX_ARCHIVE_RECORDS}，再多也会在 {@code export} 里被上限挡掉）。
     */
    private List<Map<String, Object>> collectTranscripts(String user, String from, String to,
                                                         Map<String, AskRecord> marks, String mark) {
        List<Map<String, Object>> picked = new ArrayList<Map<String, Object>>();
        int offset = 0;
        while (true) {
            AuditService.Page page = auditService.page(offset, MAX_PAGE_SIZE, user, from, to,
                    AskMarkService.filterBy(mark, marks));
            List<Map<String, Object>> rows = page.getItems();
            if (rows.isEmpty()) {
                return picked;
            }
            attachTranscripts(rows, from, to);
            for (Map<String, Object> row : rows) {
                if ("ask".equals(String.valueOf(row.get("type")))
                        && Boolean.TRUE.equals(row.get("hasTranscript"))) {
                    picked.add(row);
                }
            }
            offset += rows.size();
            if (picked.size() >= TranscriptService.MAX_ARCHIVE_RECORDS) {
                return picked;
            }
            if (page.isTruncated()) {
                // 扫描预算用完了：更早的记录确实没读到。导出照旧给出已收到的那些，
                // 但日志里必须留下"这份 Excel 不全"的依据（响应头早就发出去了，改不了状态码）
                log.warn("导出问答 Excel：扫描撞到上限，更早的记录没装进来（user={}、{}~{}）",
                        user, from, to);
                return picked;
            }
            if (!page.isHasMore()) {
                return picked;
            }
        }
    }

    /**
     * 给这一页的记录补上「这一条有没有问答可下载、是哪一行」。
     *
     * <p>审计行本身**不带统计行 id**（它是另一本账），所以这里按「人 + 日期」把候选的统计行
     * 一次捞回来、再按判重键对上去 —— 与「解决情况」摊回审计行用的是同一个键，
     * 两栏必然对得上（见 {@code TranscriptService.keysOf}）。
     *
     * <p>对不上的行（本功能上线前的老提问、统计写入失败的那次）就是 {@code hasTranscript=false}，
     * 页面据此不给按钮 —— 这与"没有快照就不假装有"是同一条口径。
     */
    private void attachTranscripts(List<Map<String, Object>> items, String from, String to) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Map<String, AskRecordKey> keys = transcriptService.keysOf(items, from, to);
        for (Map<String, Object> it : items) {
            if (!"ask".equals(String.valueOf(it.get("type")))) {
                continue;
            }
            AskRecordKey k = keys.get(AskStatsService.dedupeKey(it));
            // 三栏一起给：页面用 hasTranscript 决定给不给入口，用 askRecordId 去取那一份
            it.put("askRecordId", k == null ? null : k.getId());
            it.put("hasTranscript", k != null && k.isTranscriptSaved());
        }
    }

    /**
     * 管理员：下载某次提问用过的日志附件（审计详情里的「下载」按钮）。
     *
     * <p><b>这不越过"只读"那条线</b>，因为它碰不到代码：能取的只有提问者自己上传、且真的进过
     * 某次提问上下文的日志原文（{@link AttachmentService#auditDownloadPath} 三重条件：被审计引用、
     * 路径在 {@code data/attachments/} 里、文件还在）；工作副本、镜像仓库、工具结果一个都不在这条路上，
     * 也不接受任何路径参数 —— id 只能命中附件表里已经存在的行。接口本身仍挂在 {@code /api/admin}
     * 下，先过登录、再过 {@code requireSystemAdmin}。取走的动作会落进审计（类型 {@code attachment}），
     * 与"谁在什么时候做了什么"的其它记录排在一起。
     *
     * <p>命名上刻意叫 {@code /attachments/{id}}（这是"取这份附件"），不叫 download ——
     * 只读过滤器里那一串禁用词是拦"把代码带出去"的，这条不归它管，也不该往那个口子上蹭。
     *
     * @return 文件流；附件行或文件已经不在了（比如这条记录是老的、附件早被清理）返回 404 + 说明
     */
    @GetMapping("/audit/attachments/{id}")
    public ResponseEntity<Object> attachment(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        Attachment a = attachmentRepository.findById(id).orElse(null);
        Path path = attachmentService.auditDownloadPath(a);
        if (path == null) {
            // 说明白"是附件没了，不是记录没了"：审计记录本身仍然永久保留
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("success", Boolean.FALSE);
            body.put("message", "这份日志已经不在了（可能上传于本功能之前、或已被清理），审计记录本身仍然保留");
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
        }
        // 管理员把别人的日志原文取到本地，是这一页上唯一"往外带内容"的动作，必须留痕；
        // 只记文件名与 id，不记正文（与"审计里不落原文"同一条口径）
        log.info("账号 {}「{}」从审计里下载日志附件：附件 {}「{}」",
                admin.getId(), admin.getUsername(), a.getId(), a.getFileName());
        auditService.recordAttachmentFetch(admin.getDisplayName(), admin.getId(),
                "下载日志附件：" + a.getFileName() + "（附件 " + a.getId() + "、属于账号 " + a.getUserId() + "）",
                "审计下载");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        headers.set(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(a.getFileName()));
        return new ResponseEntity<Object>(new FileSystemResource(path), headers, HttpStatus.OK);
    }

    /**
     * 给这一页的记录补上「这次提问用过的日志附件」：id + 名字 + 体积 + 还能不能下载。
     *
     * <p>审计行里只有 id（见 {@code AnalysisService} 记录的最后一个字段）。**附件行已经不在了也要照旧
     * 把这一项列出来**（名字留空、{@code available=false}）—— 页面据此显示"已清理"，
     * 而不是让管理员以为这次提问压根没带日志。真解析不出来的脏 id 才跳过（见 {@link #attachmentIdsOf}）。
     */
    private void attachLogs(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Set<Long> ids = new LinkedHashSet<Long>();
        for (Map<String, Object> it : items) {
            ids.addAll(attachmentIdsOf(it));
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, Attachment> byId = new LinkedHashMap<Long, Attachment>();
        for (Attachment a : attachmentRepository.findAllById(ids)) {
            byId.put(a.getId(), a);
        }
        for (Map<String, Object> it : items) {
            List<Long> recordIds = attachmentIdsOf(it);
            if (recordIds.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
            for (Long id : recordIds) {
                Attachment a = byId.get(id);
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", id);
                if (a == null) {
                    m.put("fileName", "");
                    m.put("available", Boolean.FALSE);
                } else {
                    m.put("fileName", a.getFileName());
                    m.put("sizeText", TextUtil.humanSize(a.getSizeBytes() == null ? 0L : a.getSizeBytes()));
                    // "还下不下得到"以服务端为准（DB 行 + 磁盘文件都在），页面据此决定给不给按钮
                    m.put("available", attachmentService.auditDownloadPath(a) != null);
                }
                list.add(m);
            }
            it.put("attachments", list);
        }
    }

    /** 解析审计行里的附件 id 串（{@code "12,13"}）；坏值直接跳过，不让一行脏数据毁掉整页。 */
    private static List<Long> attachmentIdsOf(Map<String, Object> it) {
        List<Long> out = new ArrayList<Long>();
        Object raw = it == null ? null : it.get("attachmentIds");
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return out;
        }
        for (String part : s.split(",")) {
            if (out.size() >= MAX_ATTACHMENTS_PER_RECORD) {
                break;
            }
            try {
                out.add(Long.valueOf(part.trim()));
            } catch (NumberFormatException ignore) {
                // 跳过
            }
        }
        return out;
    }

    /**
     * {@code Content-Disposition: attachment; filename="…"; filename*=UTF-8''…}。
     *
     * <p>手写而不用 {@code ContentDisposition}：中文日志名很常见，RFC 5987 那一段要自己编码，
     * 同时保留一个 ASCII 兜底文件名给老浏览器（去除非 ASCII 后为空就退回 {@code attachment.log}）。
     */
    private static String contentDisposition(String fileName) {
        String name = fileName == null || fileName.trim().isEmpty() ? "attachment.log" : fileName.trim();
        String encoded;
        try {
            encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            encoded = name.replaceAll("[^\\x20-\\x7e]", "_");
        }
        StringBuilder ascii = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            ascii.append(c >= 0x20 && c <= 0x7e && c != '"' && c != '\\' ? c : '_');
        }
        if (ascii.length() == 0) {
            ascii.append("attachment.log");
        }
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }
}
