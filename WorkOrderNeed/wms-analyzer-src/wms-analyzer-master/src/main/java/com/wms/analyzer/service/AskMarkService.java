package com.wms.analyzer.service;

import java.text.SimpleDateFormat;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.AskMark;
import com.wms.analyzer.domain.AskRecord;
import com.wms.analyzer.repository.AskRecordRepository;
import com.wms.analyzer.util.TextUtil;

/**
 * 「一次提问解决了没有」的人工标注（见 docs/adr/0010-ask-resolution-mark.md，这里只写最要紧的几条）。
 *
 * <ol>
 *   <li><b>标注挂在"这一次提问"上</b>，不归组、不跨提问 —— 一次提问解决不了就接着追问，
 *       那是下一次提问，各有各的标注。页面按"这一问的回答消息 id"（{@code AskRecord.answerMessageId}）
 *       找回来，所以新提问一落库就能标；从审计日志导入的历史提问没有对应的消息，只能看不能标。</li>
 *   <li><b>不标就是默认值</b>：这次提问有结论算"已解决"；**失败的那次没有默认档**（null）——
 *       它不进三档、也不进解决率（跑挂了不等于问题没解决），见 {@link AskMark#defaultCode}。
 *       所以页面上没有"未标注"这一档，也不需要覆盖率那类补充说明。</li>
 *   <li><b>写入失败必须当场报错</b>（{@link #mark}）：这是用户按的按钮，静默丢掉会让整张解决率报表失真。
 *       这与"统计写入绝不失败"（{@code AskStatsService#record} 只记日志）正好相反，分界在"这是谁的动作"。</li>
 *   <li><b>值写在 {@code t_ask_record} 上</b>（不另开表）：报表本来就是按这张表做 SQL 聚合，
 *       多开一张"标注表"只会让解决率的每一处都要多一次拼装。</li>
 * </ol>
 */
@Service
public class AskMarkService {

    private static final String TIME_FMT = "yyyy-MM-dd HH:mm:ss";

    private final AskRecordRepository repository;
    private final AuditService auditService;

    public AskMarkService(AskRecordRepository repository, AuditService auditService) {
        this.repository = repository;
        this.auditService = auditService;
    }

    /**
     * 按回答消息取这一次提问的统计行。
     *
     * <p>找不到只有两种可能：这条消息不是某次提问的回答（老会话、被清理过的数据），
     * 或者回答刚结束、统计行还没落库 —— 后者是毫秒级的窗口（统计写在 {@code sse.complete()} 之后），
     * 让用户刷新一下就好，别去猜一个默认值糊弄过去。
     */
    public AskRecord load(Long answerMessageId) {
        if (answerMessageId == null) {
            throw new IllegalArgumentException("缺少回答消息编号");
        }
        return repository.findByAnswerMessageId(answerMessageId)
                .orElseThrow(() -> new IllegalArgumentException("这次提问还没有统计记录，刷新会话后再试"));
    }

    /** 一批回答消息 → 它们的统计行（会话消息列表一次取全，别在循环里逐条查库）。 */
    public Map<Long, AskRecord> byAnswerMessages(Collection<Long> messageIds) {
        Map<Long, AskRecord> m = new LinkedHashMap<Long, AskRecord>();
        if (messageIds == null || messageIds.isEmpty()) {
            return m;
        }
        for (AskRecord r : repository.findByAnswerMessageIdIn(messageIds)) {
            m.put(r.getAnswerMessageId(), r);
        }
        return m;
    }

    /**
     * 写入标注并往审计补一行。
     *
     * @param mark null = 撤销标注、回到默认值（页面上再点一次已选中的那颗就是它）
     */
    @Transactional
    public AskRecord mark(AskRecord record, AppUser user, AskMark mark) {
        String who = user == null ? null : TextUtil.oneLine(user.getDisplayName(), 64);
        record.setMarkStatus(mark == null ? null : mark.getCode());
        record.setMarkedByName(mark == null ? null : who);
        record.setMarkedAt(mark == null ? null : new Date());
        AskRecord saved = repository.save(record);
        // 审计是我们自己的底账：谁在什么时候把哪一次提问标成了什么。
        // 只记标的值与提问的定位信息，没有备注正文可记（这一版没有备注框）
        auditService.recordAskMark(who, user == null ? null : user.getId(),
                "提问标注：回答消息 #" + saved.getAnswerMessageId() + " → "
                        + (mark == null ? "撤销标注（回到默认）" : mark.getLabel())
                        + "（" + orDash(saved.getProjectKey()) + "、" + orDash(saved.getUserName()) + "）",
                "");
        return saved;
    }

    /**
     * 一条回答的标注信息。
     *
     * <p>{@code markStatus} 是**显式标注**（null = 没人标过），{@code markDefault} 是没人标过时算的那一档 ——
     * 页面拿这两个值就能画出"点亮哪一颗"，也算得出"再点一次是不是撤销"。
     * <b>{@code markDefault} 可能是 null</b>（这次提问失败了、没有默认档）：那种情况下三颗都不亮，
     * 页面要把"为什么没有默认档"说清楚，而不是随便点亮一颗。
     */
    public static void putMarkFields(Map<String, Object> into, AskRecord r) {
        into.put("markable", Boolean.TRUE);
        into.put("markStatus", r.getMarkStatus());
        into.put("markDefault", AskMark.defaultCode(r.isOk()));
        into.put("markedByName", r.getMarkedByName());
        into.put("markedAt", r.getMarkedAt() == null ? null
                : new SimpleDateFormat(TIME_FMT).format(r.getMarkedAt()));
    }

    // ------------------------------------------------------------ 「操作审计」页要用的（只读）

    /**
     * 窗口内**被人标过**的统计行，按判重键索引（键见 {@link AskStatsService#dedupeKey}）。
     *
     * <p>为什么审计页要回一次库：审计文件是"这次提问发生了"的底账，而标注是人事后改的、
     * 只落在 {@code t_ask_record} 上。两边靠判重键对起来 —— 那个键正是历史导入判重用的同一个键，
     * 所以现场数据（库 + 文件）本来就能对上。
     *
     * @param from 起始日期 {@code yyyy-MM-dd}，空 = 不限（与审计页的日期筛选同一个口径）
     */
    public Map<String, AskRecord> markedByKey(String from, String to) {
        boolean allDays = TextUtil.isBlank(from) && TextUtil.isBlank(to);
        Map<String, AskRecord> m = new LinkedHashMap<String, AskRecord>();
        for (AskRecord r : repository.marked(allDays, from, to)) {
            m.put(AskStatsService.dedupeKey(r), r);
        }
        return m;
    }

    /**
     * 一行审计记录的**有效**解决标注（三档之一，或"没有这一档"）。
     *
     * <p>有人标过取标注值；没人标过（以及这一行没有对应的统计行 —— 统计表上线之前的老提问、
     * 或统计写入失败的那次）按默认值算：这次提问**有结论就是已解决**；
     * **失败 / 空中止的那次没有默认档，返回 null**（跑挂了不等于问题没解决，见 {@link AskMark#defaultCode}）。
     * 这与会话里那排按钮的默认值是同一处口径。
     *
     * @return 三档之一；非提问行（{@code setting} / {@code attachment} / {@code ask_mark} / {@code transcript}）
     *         与失败 / 空中止且没人标过的提问都返回 null —— 前者压根没有"这一次提问解决了没有"这回事，
     *         后者没有默认档
     */
    public static String effectiveCode(Map<String, Object> row, Map<String, AskRecord> marks) {
        if (row == null || !"ask".equals(String.valueOf(row.get("type")))) {
            return null;
        }
        AskRecord r = marks == null ? null : marks.get(AskStatsService.dedupeKey(row));
        if (r != null && r.getMarkStatus() != null) {
            return r.getMarkStatus();
        }
        return AskMark.defaultCode("ok".equals(String.valueOf(row.get("status"))));
    }

    /**
     * 按「解决情况」筛审计行（{@code null} = 不筛，认不出的值也不筛 —— 认不出的值在
     * {@code AuditController} 那一层就报错了，别在这里静默变成"什么都不匹配"）。
     *
     * <p>**必须在扫描时就套上**（{@link AuditService#page} 内层）：审计页是偏移分页，
     * 跳过的条数数的是"匹配的记录"。先收满一页再过滤，页码与"还有没有下一页"就全错位了 ——
     * 用户名 / 日期那两个筛选也是在扫描时做的，这里沿用同一条口径。
     *
     * <p>筛「解决情况」时，非提问的行（配置变更 / 日志下载 / 提问标注 / 问答下载）一律不匹配：
     * 它们没有这一档。**失败且没人标过的提问也不匹配**（没有默认档）—— 所以按"未解决"筛，
     * 筛出来的是"确实有人标过未解决"的那些，不再是"跑挂了"的一大堆。
     */
    public static AuditService.RowFilter filterBy(String code, final Map<String, AskRecord> marks) {
        final AskMark want = AskMark.parse(code);
        if (want == null) {
            return null;
        }
        return new AuditService.RowFilter() {
            @Override
            public boolean accept(Map<String, Object> row) {
                return want.getCode().equals(effectiveCode(row, marks));
            }
        };
    }

    /**
     * 把「解决情况」摊到这一页的审计行上（列表与详情都用这几列）。
     *
     * <p>{@code markedByName} 为空串 = 没人标过、是按默认值算出来的，页面据此标一个"默认"，
     * 免得管理员把"没人标过、按默认算的已解决"误当成有人真的点过已解决。
     *
     * <p>失败且没人标过的提问**不摊**（{@link #effectiveCode} 回 null）：页面上那一格是空的，
     * 意思是"没算进解决情况"，而不是"未解决" —— 要能一眼分清这两件事。
     */
    public static void attachMarks(List<Map<String, Object>> items, Map<String, AskRecord> marks) {
        if (items == null) {
            return;
        }
        for (Map<String, Object> it : items) {
            String code = effectiveCode(it, marks);
            if (code == null) {
                continue;
            }
            AskMark m = AskMark.parse(code);
            it.put("mark", code);
            it.put("markLabel", m == null ? code : m.getLabel());
            AskRecord r = marks == null ? null : marks.get(AskStatsService.dedupeKey(it));
            it.put("markedByName", r == null ? "" : orEmpty(r.getMarkedByName()));
        }
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String orDash(String s) {
        return TextUtil.isBlank(s) ? "-" : s;
    }
}
