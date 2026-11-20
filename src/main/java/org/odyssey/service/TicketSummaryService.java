package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.store.TicketReportStore;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时 AI 摘要（spec-phase2 §5）：每日 2:00（Asia/Shanghai，排在 1:30 同步之后）
 * 生成近 24 小时工单摘要——新增 + 已解决 + 待确认/待发布，按产品线/客户聚类小结。
 *
 * 存储复用 ai_report 表（type=summary，与一期手动报告 type=analysis 分列展示）；
 * 定时自动生成不记审计日志（D18 口径）；手动立即生成入口记审计（见控制器）。
 *
 * AI 配置为个人配置，定时任务无登录用户：按「任一已配置完整 AI 的用户」解析，
 * 一个都没有则跳过本次（不落失败报告行，避免每天产生无意义的失败记录）；
 * 任务体执行中 AI 配置缺失/调用失败照常落 failed（错误信息入库，页面可见）。
 */
@Service
public class TicketSummaryService {

    private static final Logger log = LoggerFactory.getLogger(TicketSummaryService.class);

    /** ai_report.type：定时摘要 */
    public static final String TYPE_SUMMARY = "summary";

    /** 摘要时间窗口：近 24 小时 */
    private static final long WINDOW_MS = 24L * 3600 * 1000;
    /** 每类工单进语料的上限（防 token 爆炸） */
    private static final int MAX_TICKETS_PER_GROUP = 50;
    /** 回答 max_tokens（思考型模型会先消耗在 thinking 上，需给足正文预算） */
    private static final int CHAT_MAX_TOKENS = 4096;
    /**
     * 摘要推荐的模型（实测 glm-5.3-flash / deepseek / kimi 对密集工单语料会无限思考吃满
     * 输出预算致正文为空，budget_tokens 网关不执行；doubao-seed-2.1-lite 思考收敛、输出正常）。
     * 摘要模型为个人配置（ai_summary_model），留空回落主模型；失败提示里引导用户填它。
     */
    public static final String RECOMMENDED_SUMMARY_MODEL = "doubao-seed-2.1-lite";

    private static final String SYSTEM_PROMPT =
            "你是质量部门工单助手的日报助手。输入是近 24 小时的工单窗口数据："
                    + "新增工单、近 24 小时内解决的工单、仍在待确认/待发布状态的工单，"
                    + "每张工单带编号/标题/客户/产品线/状态。\n"
                    + "输出为简体中文 Markdown 日报，按产品线（其次客户）聚类小结：\n"
                    + "- 开头一段总览（各类数量、与日常水平相比的显著变化——若能从数据看出）；\n"
                    + "- 按产品线分组，每组用小节列出值得关注的工单（客户、问题、当前状态），"
                    + "已解决的简要归因，待确认/待发布的提示跟进；\n"
                    + "- 结尾「需关注」清单：长时间停留待确认/待发布的工单与无产品线归属的工单。\n"
                    + "只依据输入内容总结，不要编造；工单引用使用 #工单号；不要开场白。";

    private final TicketStore ticketStore;
    private final TicketReportStore reportStore;
    private final AiGatewayClient ai;
    private final UserConfigStore userConfigStore;
    private final TaskExecutor taskExecutor;
    private final ObjectMapper mapper = new ObjectMapper();

    public TicketSummaryService(TicketStore ticketStore, TicketReportStore reportStore,
                                AiGatewayClient ai, UserConfigStore userConfigStore,
                                TaskExecutor taskExecutor) {
        this.ticketStore = ticketStore;
        this.reportStore = reportStore;
        this.ai = ai;
        this.userConfigStore = userConfigStore;
        this.taskExecutor = taskExecutor;
    }

    /** 每日 2:00 自动摘要（Asia/Shanghai）；无任何用户配置 AI 时跳过本次 */
    @Scheduled(cron = "0 0 2 * * *", zone = "Asia/Shanghai")
    public void scheduledSummary() {
        String user = resolveSummaryUser();
        if (user == null) {
            log.warn("定时摘要跳过：没有任何用户配置完整 AI（Base URL / API Key / 模型名）");
            return;
        }
        long taskId = submitTask(user, false);
        log.info("定时摘要已提交任务 {}（user={}）", taskId, user);
    }

    /** 手动立即生成（报告页按钮触发，控制器记审计） */
    public long runNow(String user) {
        return submitTask(user, true);
    }

    private long submitTask(String user, boolean manual) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("window_hours", WINDOW_MS / 3600_000);
        params.put("manual", manual);
        return taskExecutor.submit("ticket_summary", params, user, ctx -> run(ctx, user));
    }

    /** 摘要任务体：建报告行 → 语料 → AI → 落库；失败原因入库（页面可见） */
    public void run(TaskExecutor.TaskContext ctx, String user) {
        long until = System.currentTimeMillis();
        long since = until - WINDOW_MS;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("from", since);
        params.put("to", until);
        long id = reportStore.create(toJson(params), user, TYPE_SUMMARY);
        try {
            ctx.progress(10, "收集近 24 小时工单");
            String corpus = buildCorpus(since, until);

            ctx.progress(50, "调用 AI 生成摘要");
            String md = ai.chat(user, SYSTEM_PROMPT, corpus,
                    java.util.Collections.emptyList(), CHAT_MAX_TOKENS, extraBodyFor(user));
            if (md.trim().isEmpty()) {
                throw new IllegalStateException("模型未输出正文（输出预算被 thinking 消耗殆尽）。"
                        + "请在「个人中心 → 工单助手配置」的摘要模型填 " + RECOMMENDED_SUMMARY_MODEL
                        + " 后重试");
            }
            reportStore.markDone(id, md);
            ctx.progress(100, "完成");
            log.info("定时摘要生成完成：报告 {} user={}", id, user);
        } catch (AiGatewayClient.AiConfigException e) {
            reportStore.markFailed(id, "AI 配置缺失：" + e.getMessage());
        } catch (Exception e) {
            log.warn("定时摘要生成失败：报告 {}：{}", id, e.getMessage());
            reportStore.markFailed(id, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ---- 语料 ----

    /** 窗口语料：新增 / 已解决 / 待确认·待发布三类，每张工单带编号/标题/客户/产品线/状态 */
    private String buildCorpus(long since, long until) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        StringBuilder sb = new StringBuilder();
        sb.append("【时间窗口】").append(fmt.format(new Date(since)))
                .append(" ~ ").append(fmt.format(new Date(until))).append("（近 24 小时）\n");

        appendGroup(sb, "近 24 小时新增工单",
                ticketStore.listCreatedSince(since, MAX_TICKETS_PER_GROUP));
        appendGroup(sb, "近 24 小时内解决的工单（按解决时间）",
                ticketStore.listResolvedSince(since, MAX_TICKETS_PER_GROUP));
        appendGroup(sb, "待确认/待发布工单（尚未收尾，无论何时创建）",
                ticketStore.listPendingRelease(MAX_TICKETS_PER_GROUP));
        return sb.toString();
    }

    private void appendGroup(StringBuilder sb, String title, List<Map<String, Object>> tickets) {
        sb.append("\n【").append(title).append("】共 ").append(tickets.size()).append(" 张\n");
        if (tickets.isEmpty()) {
            sb.append("（无）\n");
            return;
        }
        for (Map<String, Object> t : tickets) {
            String uuid = String.valueOf(t.get("uuid"));
            sb.append("- #").append(t.get("number")).append(' ').append(t.get("name"))
                    .append("｜客户 ").append(orDash(t.get("customer_name")))
                    .append("｜产品线 ").append(orDash(ticketStore.products(uuid)))
                    .append("｜状态 ").append(orDash(t.get("status_name")))
                    .append("｜负责人 ").append(orDash(t.get("assign_name"))).append('\n');
        }
    }

    /**
     * 摘要请求体附加字段：用户配置了「摘要模型」时覆盖请求体 model（仅摘要用它，
     * 不影响问答/分析报告等其他 AI 功能）；未配置返回空 map（请求体保持主模型）。
     */
    private Map<String, Object> extraBodyFor(String user) {
        String model = userConfigStore.get(user).getAiSummaryModel();
        if (model == null || model.trim().isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        return java.util.Collections.singletonMap("model", model.trim());
    }

    // ---- AI 用户解析 ----

    /** 定时摘要用谁的 AI 配置：任一配置完整（Base URL/Key/模型名）的用户 */
    private String resolveSummaryUser() {
        for (String user : userConfigStore.configuredUsers()) {
            org.odyssey.model.UserConfig cfg = userConfigStore.get(user);
            if (cfg.getAiBaseUrl() != null && !cfg.getAiBaseUrl().trim().isEmpty()
                    && cfg.getAiApiKey() != null && !cfg.getAiApiKey().trim().isEmpty()
                    && cfg.getAiModel() != null && !cfg.getAiModel().trim().isEmpty()) {
                return user;
            }
        }
        return null;
    }

    private String toJson(Map<String, Object> params) {
        try {
            return mapper.writeValueAsString(params);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }
}
