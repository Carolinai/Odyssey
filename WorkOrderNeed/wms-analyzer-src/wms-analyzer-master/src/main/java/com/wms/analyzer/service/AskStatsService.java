package com.wms.analyzer.service;

import java.nio.file.Path;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.AskRecord;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.repository.AskRecordRepository;
import com.wms.analyzer.repository.BizProjectRepository;
import com.wms.analyzer.util.TextUtil;
import com.wms.analyzer.web.dto.AskRequest;

/**
 * 提问量统计。
 *
 * <p>每次提问往 {@code t_ask_record} 落一行结构化记录（{@link #record}），报表全部走 SQL 聚合
 * —— 审计日志文件是追责底账，不适合当报表数据源（整目录扫描 + 逐行解析）。
 *
 * <p>历史数据（这张表上线之前的提问）可以用 {@link #importFromAudit} 从审计日志补进来，
 * 幂等：按「分钟 + 人 + 会话 + 工具次数 + 耗时」判重，重复导入不会翻倍。
 */
@Service
public class AskStatsService {

    private static final Logger log = LoggerFactory.getLogger(AskStatsService.class);

    /** 报表默认看最近多少天。 */
    private static final int DEFAULT_DAYS = 30;

    /** 分组表最多返回多少行（人、项目），超出的提示管理员用筛选缩小范围。 */
    private static final int GROUP_LIMIT = 200;

    /** 明细最多返回多少条。 */
    private static final int RECENT_LIMIT = 200;

    /**
     * 问题在统计表里的最大长度（列宽见 {@code AskRecord.question}，两边必须一起改）。
     *
     * <p>**改了常量一定要改列宽**：列是 {@code ddl-auto: update} 建的，Hibernate 只加列、
     * 不改已有列的宽度，写超过列宽的值在已有库上会直接报 "Value too long"。
     *
     * <p>**两边不必等长**：审计文件是底账、永久保留，那一列宽到 4000；
     * 这里是报表用的结构化副本，对账靠时间 / 用户 / 会话，不靠"问题字符串一样长"。
     *
     * <p>2 万字而不是原先的 500：这一列同时是**审计详情里下载问答的题面**，而现场的问题经常
     * 粘一大段报错日志，500 字会把后半段（常常才是关键信息）切掉。判重键不含这一列，所以放宽它
     * 不影响历史导入（见 {@link #dedupeKey}）。
     */
    private static final int MAX_QUESTION = 20000;

    /**
     * 回答快照的最大长度（列宽见 {@code AskRecord#answerSnapshot}）。
     *
     * <p>比题面的 2 万宽得多：回答本来就可能几千字，而且是一次提问的全部价值所在，
     * 截在半截比没有更糟 —— 但也不能不设上限：它会随每次提问落库，一条几百万字的回答
     * 会把统计表撑成消息表第二份（真拿到了也只留前 200 万字，够用了）。
     */
    private static final int MAX_ANSWER_SNAPSHOT = 2000000;

    /** 导入历史时每批写多少行：分批是为了让个别坏行只连累自己那一批，而不是毁掉一整天的历史。 */
    private static final int IMPORT_CHUNK = 500;

    private static final String DAY_FMT = "yyyy-MM-dd";
    private static final String TIME_FMT = "yyyy-MM-dd HH:mm:ss";

    private final AskRecordRepository repository;
    private final AuditService auditService;
    private final BizProjectRepository projectRepository;

    public AskStatsService(AskRecordRepository repository,
                           AuditService auditService,
                           BizProjectRepository projectRepository) {
        this.repository = repository;
        this.auditService = auditService;
        this.projectRepository = projectRepository;
    }

    // ------------------------------------------------------------ 写入

    /**
     * 记一条隐式负反馈：同一人 1 小时内又在同一项目提问。
     *
     * <p><b>只记日志，不动历史标注</b>：重问不等于上一条没解决（可能只是追问细节），
     * 自动把它标成"未解决"会把报表搞脏。这条信号留给管理员看日志时判断；
     * 真正的解决情况仍然只认人点的那三颗按钮。
     */
    public void noteReAsk(AppUser user, BizProject project, AskRequest req) {
        if (user == null || project == null || req == null || req.getResumeCount() > 0) {
            return;
        }
        try {
            Date after = new Date(System.currentTimeMillis() - 60L * 60L * 1000L);
            AskRecord last = repository.findFirstByUserIdAndProjectIdAndCreatedAtAfterOrderByCreatedAtDesc(
                    user.getId(), project.getId(), after);
            if (last == null) {
                return;
            }
            log.info("同一人 1 小时内重问：账号 {}（{}）、项目 {}、上一次统计行 {}（结果 {}、标注 {}）",
                    user.getId(), user.getDisplayName(), project.getProjectKey(), last.getId(),
                    last.isOk() ? "成功" : "失败", last.getMarkStatus() == null ? "未标注" : last.getMarkStatus());
        } catch (Exception e) {
            // 旁路信号，查不到就算了；别让它影响提问本身
            log.debug("重问信号记录失败（不影响提问）：{}", e.getMessage());
        }
    }

    /**
     * 记一次提问。
     *
     * <p><b>绝不抛异常</b>：统计只是报表，不能因为它把用户的一次提问搞崩。写失败只记日志，
     * 审计日志文件那边仍然有一份完整记录（可以用「导入历史」补回来）。
     */
    public void record(AppUser user, BizProject project, AskRequest req, String sessionKey,
                       String modelName, String thinkingLevel, String branches, int toolCalls,
                       int answerChars, long elapsedMs, boolean ok, String note, Long answerMessageId,
                       AskTranscript transcript, String commits) {
        try {
            Date now = new Date();
            AskRecord r = new AskRecord();
            r.setCreatedAt(now);
            r.setAskDay(day(now));
            r.setUserId(user == null ? null : user.getId());
            // 一律按实体列宽截断：源表（AppUser.displayName / BizProject.displayName / 模型名）都是 255 宽，
            // 而 H2 2.x 遇到 VARCHAR 超长是**直接报错**而不是截断 —— 不截的话这些行会整条写不进去，
            // 导入时更狠：saveAll 是一个事务，一行超长会让那一整天的历史全部失败（重点还是全失败）。
            r.setUserName(trim(user == null ? null : user.getDisplayName(), 64));
            r.setProjectId(project == null ? null : project.getId());
            r.setProjectKey(trim(project == null ? null : project.getProjectKey(), 64));
            r.setProjectName(trim(project == null ? null : project.getDisplayName(), 128));
            // 会话为空（比如还没建会话就失败的提问）要写成空串：审计文件里就是空串，
            // 两边判重键必须能对上，否则重新导入会把这类记录变成重复行
            r.setSessionKey(trim(sessionKey == null ? "" : sessionKey, 64));
            r.setModelName(trim(modelName, 64));
            r.setThinkingLevel(trim(thinkingLevel, 16));
            r.setBranches(trim(branches, 300));
            // 这一轮实际读到的代码版本（工作副本 HEAD，repo=短sha）：审计文件里没有这一项，只在这张表留痕
            r.setCommits(trim(commits, 300));
            r.setToolCalls(toolCalls);
            r.setAnswerChars(answerChars);
            r.setElapsedMs(elapsedMs);
            r.setOk(ok);
            r.setNote(trim(note, 300));
            // 题面：用提问方原样交上来的那段字（早退 / 失败路径上也是它），落库前压成单行 ——
            // 审计页是"一行一条"，题面里的换行会在详情里把一条记录读成好几段。
            // **不去会话消息里再读一份**：那边是"按会话取最近几条"，同一会话里两次提问并行时
            // （同一项目允许并发提问）读到的可能是另一轮那条消息 —— 题面被换成别人的问题，
            // 比少一个「继续查」前缀严重得多。答面才回消息表按 id 取，那个 id 是本轮独有的
            r.setQuestion(trim(TextUtil.oneLine(req == null ? null : req.getQuestion(), MAX_QUESTION),
                    MAX_QUESTION));
            // 答面快照：审计里那份永久底账的另一半（存在的理由见 AskRecord#answerSnapshot 的注释）。
            // 只有真拿到回答的那次才有 —— 失败 / 中止这里就是 null，页面据此不给下载按钮
            if (transcript != null && transcript.hasAnswer()) {
                // 答面**保留原始换行**：审计里的「下载问答」(.txt / .xlsx) 靠它排版（压平就没法读）。
                // 只有题面 / 备注才压成单行（审计页一行一条），两者别共用会压平的 trim()。
                r.setAnswerSnapshot(clip(transcript.getAnswer(), MAX_ANSWER_SNAPSHOT));
            }
            // 答案消息 id：页面上的解决标注靠它找回来（见 AskMarkService）。
            // 从审计日志导入的历史行没有这个值（那些提问的消息早就不在了），只能看不能标
            r.setAnswerMessageId(answerMessageId);
            repository.save(r);
        } catch (Exception e) {
            log.warn("提问统计写入失败（不影响本次提问，可用『从审计日志导入』补回）: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------ 报表

    /**
     * 提问量报表。
     *
     * @param from      起始日期 {@code yyyy-MM-dd}，空则默认最近 {@value #DEFAULT_DAYS} 天
     * @param to        结束日期 {@code yyyy-MM-dd}，空则默认今天
     * @param allTime   是否统计全部时间；为 true 时忽略 from，从统计表最早一天开始
     * @param projectId 只看某个项目，null = 全部
     * @param userId    只看某个人，null = 全部
     * @param keyword   用户名关键字（模糊），空 = 不限
     */
    public Map<String, Object> report(String from, String to, Long projectId, Long userId, String keyword,
                                      boolean allTime) {
        // 日期先校验：SimpleDateFormat 是宽松解析，'2026-13-45' 会被 roll over 成别的日子，
        // 而 SQL 那边是拿字符串直接比的（a.askDay >= :fromDay），对不上就会出现"显示的天数和实际窗口不一致"。
        // 非法输入一律退回默认窗口，别让页面显示一个看起来正常、其实查了别的时间段的结果。
        Map<String, Object> coverage = coverageOf();
        String toDay = isDay(to) ? to.trim() : day(new Date());
        String fromDay;
        if (allTime) {
            Object first = coverage.get("firstDay");
            fromDay = first == null ? toDay : String.valueOf(first);
        } else {
            fromDay = isDay(from) ? from.trim() : shiftDays(toDay, -(DEFAULT_DAYS - 1));
        }
        if (fromDay.compareTo(toDay) > 0) {
            String t = fromDay;
            fromDay = toDay;
            toDay = t;
        }
        long pid = projectId == null ? AskRecordRepository.ALL_ID : projectId;
        long uid = userId == null ? AskRecordRepository.ALL_ID : userId;
        String kw = keyword == null ? "" : keyword.trim();
        // 是否"不限项目 / 不限人"：交给 SQL 里的布尔开关，别拿哨兵值去和字面量比（类型推断会踩坑）
        boolean allProjects = pid == AskRecordRepository.ALL_ID;
        boolean allUsers = uid == AskRecordRepository.ALL_ID;

        List<Object[]> projectRows = repository.byProject(fromDay, toDay, allProjects, pid, allUsers, uid, kw);
        List<Object[]> userRows = repository.byUser(fromDay, toDay, allProjects, pid, allUsers, uid, kw);
        List<Map<String, Object>> recentRows = recentList(fromDay, toDay, allProjects, pid, allUsers, uid, kw);
        // 排行/明细都有行数上限，超了要明说 —— 否则管理员看到的就是"不完整的排行榜"还以为就这些
        boolean groupTruncated = projectRows.size() > GROUP_LIMIT || userRows.size() > GROUP_LIMIT;
        boolean recentTruncated = recentRows.size() >= RECENT_LIMIT;

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("from", fromDay);
        result.put("to", toDay);
        result.put("days", diffDays(fromDay, toDay) + 1);
        result.put("summary", summaryOf(repository.summary(fromDay, toDay, allProjects, pid, allUsers, uid, kw)));
        result.put("byProject", rows(projectRows, true));
        result.put("byUser", rows(userRows, false));
        result.put("byDay", dayRows(repository.byDay(fromDay, toDay, allProjects, pid, allUsers, uid, kw)));
        result.put("recent", recentRows);
        result.put("coverage", coverage);
        result.put("groupTruncated", groupTruncated);
        result.put("recentTruncated", recentTruncated);
        result.put("note", "统计来自每次提问落下的结构化记录（t_ask_record）；"
                + "更早的提问可以用下面的「从审计日志导入」补进来，重复导入不会翻倍。"
                + "顶部「解决」那一排的四张卡就是这几个数：已解决 / 未解决 / 不算问题 各自的条数，"
                + "加解决率（＝已解决 ÷（已解决 + 未解决））；它按每次提问上的人工标注算：没标过的按默认值算 —— 这次提问有结论就是已解决。"
                + "没拿到结论（失败 / 空中止）的提问**不计入**：跑挂了不等于问题没解决，它既不算未解决、也不进解决率的分母 ——"
                + "那部分提问在「成功 / 失败」那一栏里。标成「不算问题」的同样不进分母（误问、测试这类）。"
                + "自己问过的提问可以在会话里那排按钮上随时改，从审计日志导入的历史提问没有消息可挂，只能看。"
                + (groupTruncated || recentTruncated
                        ? " 当前结果有截断：按项目/按人排行最多 " + GROUP_LIMIT + " 行、最近明细最多 "
                                + RECENT_LIMIT + " 条，请用上面的筛选条件缩小范围。"
                        : ""));
        return result;
    }

    private Map<String, Object> summaryOf(List<Object[]> rows) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        Object[] r = rows == null || rows.isEmpty() ? null : rows.get(0);
        long asks = num(r, 0);
        long ok = num(r, 3);
        m.put("asks", asks);
        m.put("users", num(r, 1));
        m.put("projects", num(r, 2));
        m.put("okCount", ok);
        m.put("errCount", Math.max(0L, asks - ok));
        m.put("okRate", asks == 0 ? null : Math.round(ok * 1000.0 / asks) / 10.0);
        m.put("avgElapsedMs", dbl(r, 4));
        m.put("avgToolCalls", dbl(r, 5));
        m.put("lastAt", fmt(dateAt(r, 6)));
        m.put("answerChars", num(r, 7));
        long resolved = num(r, 8);
        long unresolved = num(r, 9);
        m.put("resolved", resolved);
        m.put("unresolved", unresolved);
        m.put("ignored", num(r, 10));
        m.put("resolveRate", resolveRate(resolved, unresolved));
        return m;
    }

    /**
     * 解决率 = 已解决 ÷（已解决 + 未解决）。
     *
     * <p>有效标注按 {@code AskRecordRepository.EFFECTIVE_MARK} 算（没人标过时：有结论算已解决）。
     * **失败且没人标过的提问既不进分子也不进分母**（它没有默认档）—— 跑挂了不等于问题没解决，
     * 算进来会让未解决数被灌水、解决率被低估。所以分母是"有资格谈解决没解决的提问数"，
     * 不再等于提问总数（差值就是失败的那些，在"成功 / 失败"那一栏看得到）。
     * 「不算问题」同样不进分母（那是人明确说过不用管的），分母为 0 时回 null（页面显示"-"）。
     */
    private static Double resolveRate(long resolved, long unresolved) {
        long counted = resolved + unresolved;
        return counted == 0 ? null : Math.round(resolved * 1000.0 / counted) / 10.0;
    }

    /**
     * 按项目 / 按人的分组表。
     *
     * <p>注意两个查询的<b>列布局不一样</b>：按项目多一列 projectKey，所以"统计值从第几列开始"不同 ——
     * 按项目是 [projectId, projectKey, projectName, asks, others, ok, avgElapsedMs, lastAt, 已解决, 未解决, 不算问题]，
     * 按人是 [userId, userName, asks, others, ok, avgElapsedMs, lastAt, 已解决, 未解决, 不算问题]。
     * 这里踩过坑：按人的结果套用按项目的下标，直接 {@code ArrayIndexOutOfBoundsException: 7}（访问 r[7]，而只有 7 列）。
     */
    private List<Map<String, Object>> rows(List<Object[]> list, boolean byProject) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (list == null) {
            return out;
        }
        int base = byProject ? 3 : 2;
        for (Object[] r : list) {
            if (out.size() >= GROUP_LIMIT) {
                break;
            }
            long asks = num(r, base);
            long ok = num(r, base + 2);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            if (byProject) {
                m.put("projectId", r[0]);
                m.put("projectKey", r[1] == null ? "" : r[1]);
                m.put("projectName", TextUtil.isBlank((String) r[2]) ? String.valueOf(r[1]) : r[2]);
            } else {
                m.put("userId", r[0]);
                m.put("userName", r[1] == null ? "" : r[1]);
            }
            m.put("asks", asks);
            // 项目行里是"去重人数"、人那行里是"涉及项目数"：字段名统一叫 others，前端按表头理解
            m.put("others", num(r, base + 1));
            m.put("okCount", ok);
            m.put("errCount", Math.max(0L, asks - ok));
            m.put("okRate", asks == 0 ? null : Math.round(ok * 1000.0 / asks) / 10.0);
            m.put("avgElapsedMs", dbl(r, base + 3));
            m.put("lastAt", fmt(dateAt(r, base + 4)));
            long resolved = num(r, base + 5);
            long unresolved = num(r, base + 6);
            m.put("resolved", resolved);
            m.put("unresolved", unresolved);
            m.put("ignored", num(r, base + 7));
            m.put("resolveRate", resolveRate(resolved, unresolved));
            out.add(m);
        }
        return out;
    }

    /** 按天的趋势（用于画条形）。 */
    private List<Map<String, Object>> dayRows(List<Object[]> list) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (list == null) {
            return out;
        }
        for (Object[] r : list) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("day", r[0]);
            m.put("asks", num(r, 1));
            m.put("users", num(r, 2));
            m.put("okCount", num(r, 3));
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> recentList(String from, String to, boolean allProjects, long pid,
                                                 boolean allUsers, long uid, String kw) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (AskRecord a : repository.recent(from, to, allProjects, pid, allUsers, uid, kw,
                PageRequest.of(0, RECENT_LIMIT))) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("time", fmt(a.getCreatedAt()));
            m.put("user", a.getUserName());
            m.put("userId", a.getUserId());
            m.put("projectName", a.getProjectName());
            m.put("projectKey", a.getProjectKey());
            m.put("sessionKey", a.getSessionKey());
            m.put("question", a.getQuestion());
            m.put("branches", a.getBranches());
            m.put("commits", a.getCommits());
            m.put("model", a.getModelName());
            m.put("thinkingLevel", a.getThinkingLevel());
            m.put("toolCalls", a.getToolCalls());
            m.put("answerChars", a.getAnswerChars());
            m.put("elapsedMs", a.getElapsedMs());
            m.put("status", a.isOk() ? "ok" : "error");
            m.put("note", a.getNote());
            out.add(m);
        }
        return out;
    }

    /** 表里现有数据的日期范围与总数（提示还有多少历史可以导入）。 */
    private Map<String, Object> coverageOf() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        List<Object[]> rows = repository.coverage();
        Object[] r = rows == null || rows.isEmpty() ? null : rows.get(0);
        m.put("firstDay", r == null ? null : r[0]);
        m.put("lastDay", r == null ? null : r[1]);
        m.put("total", num(r, 2));
        return m;
    }

    // ------------------------------------------------------------ 历史导入

    /**
     * 把审计日志文件里的提问记录导入统计表（幂等）。
     *
     * <p>逐天处理：一天一个文件，读完当天已有的判重键再插入，内存只放"一天"的量。
     */
    public Map<String, Object> importFromAudit() {
        List<Path> files = auditService.listLogFiles(null, null);
        int imported = 0;
        int skipped = 0;
        int filesRead = 0;
        int failed = 0;
        Map<String, BizProject> projects = projectMap();
        for (Path f : files) {
            String name = f.getFileName().toString();
            String day = name.length() >= 10 ? name.substring(0, 10) : "";
            if (day.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> asks = auditService.readAsks(f);
            if (asks.isEmpty()) {
                continue;
            }
            filesRead++;
            Set<String> seen = new HashSet<String>();
            for (AskRecord existing : repository.findByAskDay(day)) {
                seen.add(dedupeKey(existing));
            }
            List<AskRecord> batch = new ArrayList<AskRecord>();
            for (Map<String, Object> a : asks) {
                String key = dedupeKey(a);
                if (!seen.add(key)) {
                    skipped++;
                    continue;
                }
                try {
                    batch.add(toEntity(a, day, projects));
                } catch (Exception e) {
                    failed++;
                }
            }
            // 分批写：一整天几百上千行放在一个事务里，只要有一行落库失败（比如某个字段超长），
            // 整天的历史就全丢，而且再点一次还是全丢。500 行一批之后，坏行只连累自己那一批。
            for (int i = 0; i < batch.size(); i += IMPORT_CHUNK) {
                List<AskRecord> part = batch.subList(i, Math.min(batch.size(), i + IMPORT_CHUNK));
                try {
                    repository.saveAll(part);
                    imported += part.size();
                } catch (Exception e) {
                    log.warn("导入 {} 的第 {} 批审计记录失败: {}", name, (i / IMPORT_CHUNK) + 1, e.getMessage());
                    failed += part.size();
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("files", filesRead);
        m.put("imported", imported);
        m.put("skipped", skipped);
        m.put("failed", failed);
        m.put("coverage", coverageOf());
        log.info("审计日志导入统计表：读了 {} 个文件，导入 {} 条，跳过 {} 条（已存在），失败 {} 条",
                filesRead, imported, skipped, failed);
        return m;
    }

    private AskRecord toEntity(Map<String, Object> a, String day, Map<String, BizProject> projects) {
        AskRecord r = new AskRecord();
        r.setCreatedAt(parseTime(str(a.get("time"))));
        r.setAskDay(day);
        r.setUserId(parseLong(str(a.get("userId"))));
        r.setUserName(trim(str(a.get("user")), 64));
        String projectKey = trim(str(a.get("projectKey")), 64);
        r.setProjectKey(projectKey);
        // 审计行里没有项目 ID（只有 projectKey），得回项目表查一次 —— 否则导入进来的历史行
        // projectId 全是 0，「报表按项目筛选/按项目分组」会把它们漏掉或挤成一条。
        BizProject p = projects.get(projectKey);
        r.setProjectId(p == null ? 0L : p.getId());
        r.setProjectName(trim(p == null ? projectKey : p.getDisplayName(), 128));
        r.setSessionKey(trim(str(a.get("sessionKey")), 64));
        r.setQuestion(trim(str(a.get("question")), MAX_QUESTION));
        r.setBranches(trim(str(a.get("branches")), 300));
        r.setModelName(trim(str(a.get("model")), 64));
        r.setThinkingLevel(null);
        r.setToolCalls((int) parseLong(str(a.get("toolCalls"))));
        r.setAnswerChars((int) parseLong(str(a.get("answerChars"))));
        r.setElapsedMs(parseLong(str(a.get("elapsedMs"))));
        r.setOk("ok".equals(str(a.get("status"))));
        r.setNote(trim(str(a.get("note")), 300));
        return r;
    }

    /**
     * 判重键：分钟 + 人 + 会话 + 工具次数 + 耗时。
     *
     * <p>同一事件的两种记录（{@code data/audit/} 里的一行 / {@code t_ask_record} 里的一行）
     * 必须算出同一个键 —— 历史导入靠它判重（幂等），「操作审计」页也靠它把一行审计记录
     * 对回它的统计行、取到标注（见 {@code AskMarkService.markedByKey}）。
     * 两处用的是同一个键，所以**这份实现只能有一处**。
     *
     * <p>审计行的时刻与统计行的时刻是同一段收尾代码里前后两行取的（毫秒之差），
     * 分钟口径下对得上是常态；真正的边界只有"正好跨分钟"那一下，那种行会退回默认值（不显示标注）。
     */
    public static String dedupeKey(AskRecord r) {
        return dedupeKey(r.getCreatedAt(), r.getUserId(), r.getSessionKey(), r.getToolCalls(), r.getElapsedMs());
    }

    /**
     * 同上，入参是"定位信息"那一份（只挑了判重键用得上的列，不含回答正文）。
     *
     * <p>审计页拿它把一行审计记录对回统计行、从而知道"这一条有没有问答可下载"
     * （见 {@code TranscriptService.keysOf}）—— 与标注那条路用的是同一个键。
     */
    public static String dedupeKey(com.wms.analyzer.repository.AskRecordKey k) {
        return dedupeKey(k.getCreatedAt(), k.getUserId(), k.getSessionKey(), k.getToolCalls(), k.getElapsedMs());
    }

    /**
     * 判重键的唯一拼法。
     *
     * <p>三个入口（完整实体 / 定位信息 / 审计文件里的一行）全部落到这里 ——
     * 各写一遍的后果是踩过的：审计页的"解决情况"与"下载问答"会对着同一行给出不同答案。
     */
    private static String dedupeKey(Date createdAt, Long userId, String sessionKey, int toolCalls, long elapsedMs) {
        return minute(createdAt) + "|" + userId + "|" + sessionKey + "|" + toolCalls + "|" + elapsedMs;
    }

    /** 同上，入参是审计文件里解析出来的一行。 */
    public static String dedupeKey(Map<String, Object> auditRow) {
        String time = str(auditRow.get("time"));
        String minute = time.length() >= 16 ? time.substring(0, 16) : time;
        return minute + "|" + parseLong(str(auditRow.get("userId"))) + "|" + str(auditRow.get("sessionKey"))
                + "|" + parseLong(str(auditRow.get("toolCalls"))) + "|" + parseLong(str(auditRow.get("elapsedMs")));
    }

    /** projectKey → 项目实体。导入历史时要靠它把审计行里的 projectKey 补成真正的 projectId。 */
    private Map<String, BizProject> projectMap() {
        Map<String, BizProject> m = new LinkedHashMap<String, BizProject>();
        for (BizProject p : projectRepository.findAll()) {
            m.put(p.getProjectKey(), p);
        }
        return m;
    }

    // ------------------------------------------------------------ 小工具

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object[] r, int i) {
        if (r == null || i < 0 || i >= r.length || r[i] == null) {
            return 0L;
        }
        return r[i] instanceof Number ? ((Number) r[i]).longValue() : 0L;
    }

    private static Double dbl(Object[] r, int i) {
        if (r == null || i < 0 || i >= r.length || r[i] == null) {
            return null;
        }
        double v = r[i] instanceof Number ? ((Number) r[i]).doubleValue() : 0d;
        return Math.round(v * 10.0) / 10.0;
    }

    /**
     * 取结果行里的日期列：越界或类型不对都返回 null。
     *
     * <p>报表是"看一眼"的东西，绝不能因为某一列对不上就让整页 500
     * （以前这里直接强转 {@code (Date) r[7]}，查询少一列时抛的是 {@code ArrayIndexOutOfBoundsException: 7}）。
     */
    private static Date dateAt(Object[] r, int i) {
        if (r == null || i < 0 || i >= r.length || !(r[i] instanceof Date)) {
            return null;
        }
        return (Date) r[i];
    }

    private static long parseLong(String s) {
        try {
            return TextUtil.isBlank(s) ? 0L : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static Date parseTime(String s) {
        try {
            return new SimpleDateFormat(TIME_FMT).parse(s);
        } catch (ParseException e) {
            return new Date();
        }
    }

    private static String minute(Date d) {
        return d == null ? "" : new SimpleDateFormat("yyyy-MM-dd HH:mm").format(d);
    }

    private static String day(Date d) {
        return new SimpleDateFormat(DAY_FMT).format(d == null ? new Date() : d);
    }

    /**
     * 校验 {@code yyyy-MM-dd}，而且是真实存在的日期。
     *
     * <p>必须卡死：{@link SimpleDateFormat} 默认宽松解析，{@code 2026-13-45} 会被"进位"成别的日期，
     * 而查询条件是拿字符串直接比 {@code a.askDay}，两边口径就对不上了。
     */
    private static boolean isDay(String s) {
        if (s == null || !s.trim().matches("\\d{4}-\\d{2}-\\d{2}")) {
            return false;
        }
        try {
            SimpleDateFormat f = new SimpleDateFormat(DAY_FMT);
            f.setLenient(false);
            f.parse(s.trim());
            return true;
        } catch (ParseException e) {
            return false;
        }
    }

    private static String fmt(Date d) {
        return d == null ? null : new SimpleDateFormat(TIME_FMT).format(d);
    }

    private static String shiftDays(String day, int delta) {
        try {
            Calendar c = Calendar.getInstance();
            c.setTime(new SimpleDateFormat(DAY_FMT).parse(day));
            c.add(Calendar.DAY_OF_MONTH, delta);
            return new SimpleDateFormat(DAY_FMT).format(c.getTime());
        } catch (ParseException e) {
            return day;
        }
    }

    private static int diffDays(String from, String to) {
        try {
            SimpleDateFormat f = new SimpleDateFormat(DAY_FMT);
            long ms = f.parse(to).getTime() - f.parse(from).getTime();
            return (int) Math.max(0L, ms / (24L * 3600L * 1000L));
        } catch (ParseException e) {
            return 0;
        }
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.replace("\t", " ").replace("\r", " ").replace("\n", " ");
        return t.length() <= max ? t : t.substring(0, max);
    }

    /** 只截长度、不动内容：回答快照要保留 Markdown 的换行，别用上面那个会压成单行的 trim。 */
    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
