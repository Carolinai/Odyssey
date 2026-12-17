package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.store.TicketReportStore;
import org.odyssey.store.TicketStatsStore;
import org.odyssey.store.UserConfigStore;
import org.odyssey.security.SensitiveDataSanitizer;
import org.odyssey.util.MdUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * AI 工单分析报告生成（spec §5.2① / D11①②、D13）：
 * 与看板同一套筛选口径取统计与工单明细，分章节调用触发用户的个人 AI 配置生成 Markdown，
 * 相似工单簇对工单「标题+描述」分批聚类（每批一次调用）、簇间二次归并一次调用。
 *
 * 「包含截图分析」开关（spec §6.3，默认关）：开启时范围内纯图工单（描述只有 [image] 占位）
 * 的截图按时间优先分批喂 AI（issue 15 缓存链路），单报告上限 200 张，超出截断并在报告注明；
 * 关闭时行为与一期完全一致。
 *
 * 报告行在任务开始时落库（running），成功写正文置 done，失败写原因置 failed；
 * 任务进度/错误经 TaskExecutor 落 task 表，页面轮询 /api/tasks 与 /api/tickets/report。
 */
@Service
public class TicketReportService {

    private static final Logger log = LoggerFactory.getLogger(TicketReportService.class);

    /** 参与聚类的工单上限（防御性：约 15 批 × 100，AI 调用量可控） */
    private static final int MAX_TICKETS = 1500;
    /** 聚类分批大小：单批喂给模型的工单行数（标题+描述截断后单批约 2 万字） */
    private static final int BATCH_SIZE = 100;
    /** 单张工单描述进语料的截断长度 */
    private static final int DESC_MAX = 200;
    /** 送二次归并的簇数上限（按工单数降序取前 N） */
    private static final int MERGE_MAX_CLUSTERS = 30;
    /** 单次 AI 调用的 max_tokens（glm 会先消耗在 thinking 上，需给足） */
    private static final int CHAT_MAX_TOKENS = 4096;
    /** 截图分析：单报告截图总数上限（超出按时间优先截断并在报告注明，spec §6.3） */
    static final int MAX_IMAGES_TOTAL = 200;
    /** 截图分析：单批喂给模型的截图数（截图 token 大，约 10 批跑完上限） */
    private static final int IMAGES_PER_BATCH = 20;

    /** 系统提示词：统一角色与输出约束（各章节复用） */
    private static final String SYSTEM_PROMPT =
            "你是质量部门的工单数据分析专家。输出为简体中文 Markdown 正文："
                    + "直接输出内容本身，不要用代码块包裹，不要客套话和开场白，"
                    + "数据结论必须基于给出的统计，不要编造数据。";

    private final TicketStatsStore statsStore;
    private final TicketReportStore reportStore;
    private final AiGatewayClient ai;
    private final UserConfigStore configStore;
    private final TicketImageStore imageStore;
    private final OnesClient onesClient;
    private static final ObjectMapper mapper = new ObjectMapper();

    public TicketReportService(TicketStatsStore statsStore, TicketReportStore reportStore,
                               AiGatewayClient ai, UserConfigStore configStore,
                               TicketImageStore imageStore, OnesClient onesClient) {
        this.statsStore = statsStore;
        this.reportStore = reportStore;
        this.ai = ai;
        this.configStore = configStore;
        this.imageStore = imageStore;
        this.onesClient = onesClient;
    }

    /** 一个相似工单簇（解析 AI 返回后，工单号已校验真实存在） */
    public static class Cluster {
        public final String topic;
        public final List<Integer> numbers = new ArrayList<>();
        public final String common;

        Cluster(String topic, String common) {
            this.topic = topic;
            this.common = common;
        }
    }

    /**
     * 报告生成任务体（由 TaskExecutor 串行调度）：
     * 章节生成 → 截图分析（可选）→ 相似簇分批聚类归并 → 组装落库。AI 配置不完整等异常会向上抛，
     * 由 TaskExecutor 落 task 失败原因；报告行同步置 failed。
     */
    public void run(TaskExecutor.TaskContext ctx, String user,
                    TicketStatsStore.Filter filter, Map<String, Object> filterParams,
                    boolean includeImages) {
        runImages(ctx, user, filter, filterParams, includeImages, MAX_IMAGES_TOTAL);
    }

    /** imageCap 包级可见（测试注入小上限验证截断）；includeImages=false 时与一期行为一致 */
    void runImages(TaskExecutor.TaskContext ctx, String user,
                   TicketStatsStore.Filter filter, Map<String, Object> filterParams,
                   boolean includeImages, int imageCap) {
        long reportId = reportStore.create(writeJson(filterParams), user);
        long startAt = System.currentTimeMillis();
        try {
            String content = generate(ctx, user, filter, filterParams, startAt,
                    includeImages, imageCap);
            // 落库守卫：围栏平衡（渲染不塌方）+ 产物脱敏（报告正文不落凭据值）
            content = MdUtil.balanceFences(SensitiveDataSanitizer.redact(content));
            reportStore.markDone(reportId, content);
            ctx.progress(100, "完成");
            log.info("AI 报告生成完成 reportId={} user={} 耗时 {}ms",
                    reportId, user, System.currentTimeMillis() - startAt);
        } catch (Exception e) {
            reportStore.markFailed(reportId, e.getMessage() == null ? e.toString() : e.getMessage());
            throw e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e);
        }
    }

    private String generate(TaskExecutor.TaskContext ctx, String user,
                            TicketStatsStore.Filter filter, Map<String, Object> filterParams,
                            long startAt, boolean includeImages, int imageCap) {
        // ---- 语料与统计（口径与看板一致）----
        ctx.progress(5, "读取工单与统计");
        Map<String, Object> cards = statsStore.cards(filter);
        List<Map<String, Object>> trend = statsStore.monthlyTrend(filter);
        List<Map<String, Object>> products = statsStore.byProduct(filter, 15);
        List<Map<String, Object>> modules = statsStore.byModule(filter, 15);
        List<Map<String, Object>> customers = statsStore.byCustomer(filter, 15);
        List<Map<String, Object>> assignees = statsStore.byAssignee(filter, 15);
        List<Map<String, Object>> priorities = statsStore.byPriority(filter);
        List<Map<String, Object>> tickets = statsStore.reportTickets(filter, MAX_TICKETS);
        if (tickets.isEmpty()) {
            throw new IllegalArgumentException("筛选范围内没有工单，请调整时间范围或筛选条件后重试");
        }
        String statsText = SensitiveDataSanitizer.redact(
                buildStatsText(cards, trend, products, modules, customers, assignees, priorities));
        log.info("AI 报告语料就绪 user={}：工单 {} 张", user, tickets.size());

        // ---- 章节生成 ----
        ctx.progress(10, "AI 生成：工单情况总结");
        String summary = ai.chat(user, SYSTEM_PROMPT,
                "以下是某时段工单的整体统计（口径与看板一致）：\n\n" + statsText
                        + "\n\n请撰写报告的「工单情况总结」章节：概述总量与状态构成、趋势走向、"
                        + "工单集中在哪些产品线/客户，指出值得注意的变化。"
                        + "只输出该章节 Markdown，以二级标题「## 工单情况总结」开头。", CHAT_MAX_TOKENS);

        ctx.progress(25, "AI 生成：维度分析");
        String dimension = ai.chat(user, SYSTEM_PROMPT,
                "以下是某时段工单的整体统计：\n\n" + statsText
                        + "\n\n请撰写「维度分析」章节：按产品线、功能模块、客户、负责人、优先级分别分析"
                        + "分布特征与不均衡点，点出资源投入与业务量是否匹配。"
                        + "只输出该章节 Markdown，以二级标题「## 维度分析」开头。", CHAT_MAX_TOKENS);

        ctx.progress(40, "AI 生成：优化建议");
        String advice = ai.chat(user, SYSTEM_PROMPT,
                "以下是某时段工单的整体统计：\n\n" + statsText
                        + "\n\n请撰写「优化建议」章节，分两小节："
                        + "「### 项目优化建议」（流程、资源分配、响应机制层面）与"
                        + "「### 业务功能优化建议」（从高频工单反推产品功能可改进点）。每条建议给出依据。"
                        + "只输出该章节 Markdown，以二级标题「## 优化建议」开头。", CHAT_MAX_TOKENS);

        // ---- 截图分析（可选，spec §6.3）----
        String screenshots = null;
        if (includeImages) {
            screenshots = analyzeScreenshots(ctx, user, tickets, imageCap);
        }

        // ---- 相似工单簇：分批聚类 → 簇间归并 ----
        List<Cluster> clusters = clusterTickets(ctx, user, tickets);

        // ---- 组装落库 ----
        ctx.progress(92, "组装报告");
        return assemble(filterParams, cards, tickets.size(), clusters, user, startAt,
                summary, dimension, advice, screenshots);
    }

    // ---- 截图分析（spec §6.3）----

    /**
     * 截图分析章节：范围内纯图工单（描述只有 [image] 占位）的截图按筛选结果顺序
     * （时间优先）分批喂 AI 归纳问题现象，单报告上限 imageCap 张，超出截断并在章节注明。
     * Cookie 缺失或图片全不可用时降级为说明文字（不失败，报告其余章节照常）。
     */
    private String analyzeScreenshots(TaskExecutor.TaskContext ctx, String user,
                                      List<Map<String, Object>> tickets, int imageCap) {
        List<Map<String, Object>> pureImage = new ArrayList<>();
        for (Map<String, Object> t : tickets) {
            String desc = t.get("description_text") == null ? "" : String.valueOf(t.get("description_text"));
            if (isPureImage(desc)) {
                pureImage.add(t);
            }
        }
        if (pureImage.isEmpty()) {
            return "## 截图分析\n\n筛选范围内没有纯图工单（描述仅含截图占位），本章节无内容。\n";
        }
        String cookie = configStore.get(user).getOnesCookie();
        if (cookie == null || cookie.trim().isEmpty()) {
            log.warn("截图分析：触发者未配置 ONES Cookie，跳过");
            return "## 截图分析\n\n触发者未配置 ONES Cookie，无法获取工单截图，本章节跳过。\n";
        }

        // 附件列表一次批量拉取（ONES GraphQL 间歇抖动，批量+重试比逐单查可靠）；
        // 按筛选结果顺序（时间优先）逐单下载，总张数达 imageCap 即截断
        List<Map<String, Object>> selected = new ArrayList<>();
        Map<String, List<AiGatewayClient.AiImage>> images = new LinkedHashMap<>();
        int total = 0;
        int truncated = 0;
        Map<String, List<OnesClient.OnesAttachment>> attsByUuid =
                fetchAttachmentsBatch(cookie, pureImage);
        for (Map<String, Object> t : pureImage) {
            String uuid = String.valueOf(t.get("uuid"));
            if (total >= imageCap) {
                truncated++;
                continue;
            }
            List<OnesClient.OnesAttachment> atts = attsByUuid.get(uuid);
            if (atts == null) {
                log.warn("截图分析：纯图工单附件列表缺失（GraphQL 抖动或无附件），跳过：{}", uuid);
                continue;
            }
            List<AiGatewayClient.AiImage> imgs = downloadImages(cookie, uuid, atts);
            if (imgs.isEmpty()) {
                continue; // 无图附件或下载失败：该工单跳过（不占上限）
            }
            if (total + imgs.size() > imageCap) {
                truncated++;
                continue;
            }
            images.put(uuid, imgs);
            selected.add(t);
            total += imgs.size();
        }
        if (total == 0) {
            return "## 截图分析\n\n纯图工单的截图获取失败（附件不可达），本章节跳过。\n";
        }
        log.info("截图分析：纯图工单 {} 张，入选 {} 张 / {} 张截图（上限 {}）",
                pureImage.size(), selected.size(), total, imageCap);

        // 分批喂 AI（每批 IMAGES_PER_BATCH 张截图）
        ctx.progress(43, "截图分析：分批看图归纳");
        List<Map<String, Object>> batchTickets = new ArrayList<>();
        List<AiGatewayClient.AiImage> batchImages = new ArrayList<>();
        StringBuilder sec = new StringBuilder();
        int batchNo = 0;
        int batches = (total + IMAGES_PER_BATCH - 1) / IMAGES_PER_BATCH;
        for (int i = 0; i < selected.size(); i++) {
            Map<String, Object> t = selected.get(i);
            batchTickets.add(t);
            batchImages.addAll(images.get(String.valueOf(t.get("uuid"))));
            if (batchImages.size() >= IMAGES_PER_BATCH || i == selected.size() - 1) {
                batchNo++;
                ctx.progress(43 + 5 * batchNo / batches, "截图分析：批次 " + batchNo + "/" + batches);
                sec.append(ai.chat(user, SYSTEM_PROMPT,
                        "下面是若干张纯图工单的描述截图（工单号与标题如下），"
                                + "请逐张结合截图内容归纳问题现象与可能的排查线索。"
                                + "输出 Markdown：每张工单一小节「### #工单号 标题」，写 2~3 句，"
                                + "看不清或无法判断的小节写「截图信息不足」。\n\n"
                                + batchLines(batchTickets), batchImages, CHAT_MAX_TOKENS));
                sec.append('\n');
                batchTickets = new ArrayList<>();
                batchImages = new ArrayList<>();
            }
        }

        StringBuilder head = new StringBuilder("## 截图分析\n\n> 共分析 ")
                .append(total).append(" 张截图（").append(selected.size()).append(" 张纯图工单）");
        if (truncated > 0) {
            head.append("；已达单报告上限 ").append(imageCap)
                    .append(" 张，其余 ").append(truncated).append(" 张纯图工单未纳入本次分析");
        }
        head.append("。\n\n");
        return head.append(sec).toString();
    }

    /** 批量拉取工单附件列表；失败返回空 map（调用方按缺失跳过该工单，不阻断报告） */
    private Map<String, List<OnesClient.OnesAttachment>> fetchAttachmentsBatch(
            String cookie, List<Map<String, Object>> tickets) {
        List<String> uuids = new ArrayList<>();
        for (Map<String, Object> t : tickets) {
            uuids.add(String.valueOf(t.get("uuid")));
        }
        try {
            return onesClient.fetchTaskAttachmentsBatch(cookie, uuids);
        } catch (Exception e) {
            log.warn("截图分析：工单附件列表批量拉取失败：{}", e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /** 下载一张工单的图片附件（issue 15 缓存链路）；失败返回空列表（不阻断） */
    private List<AiGatewayClient.AiImage> downloadImages(String cookie, String ticketUuid,
                                                         List<OnesClient.OnesAttachment> atts) {
        List<AiGatewayClient.AiImage> result = new ArrayList<>();
        for (OnesClient.OnesAttachment a : atts) {
            if (isImageName(a.getName())) {
                try {
                    byte[] bytes = imageStore.getImage(cookie, ticketUuid, a.getUuid());
                    result.add(new AiGatewayClient.AiImage(mediaTypeOf(a.getName()),
                            Base64.getEncoder().encodeToString(bytes)));
                } catch (Exception e) {
                    log.warn("工单截图下载失败，跳过：{} {}：{}", ticketUuid, a.getUuid(), e.getMessage());
                }
            }
        }
        return result;
    }

    /** 纯图判定：描述含 [image] 占位且去掉占位与空白后无其他文字 */
    private static boolean isPureImage(String desc) {
        return desc.contains("[image]")
                && desc.replace("[image]", "").replaceAll("\\s+", "").isEmpty();
    }

    private static boolean isImageName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp");
    }

    private static String mediaTypeOf(String name) {
        if (name == null) {
            return "image/png";
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        return "image/png";
    }

    /**
     * 聚类模型覆盖请求体 model（issue 24）：glm/deepseek/kimi 对 JSON 归并语料思考失控
     * （thinking 吃满 max_tokens、正文为空），配置聚类模型后切可用模型；留空回落主模型。
     */
    private Map<String, Object> extraBodyFor(String user) {
        return ai.clusterModelBody();
    }

    /** 相似工单簇：分批聚类（每批一次 AI 调用）→ 簇间二次归并（一次调用） */
    private List<Cluster> clusterTickets(TaskExecutor.TaskContext ctx, String user,
                                         List<Map<String, Object>> tickets) {
        // 聚类/归并调用带聚类模型覆盖（glm/deepseek/kimi 对 JSON 归并语料思考失控时切 doubao）
        Map<String, Object> extraBody = extraBodyFor(user);
        Set<Long> knownNumbers = new HashSet<>();
        for (Map<String, Object> t : tickets) {
            knownNumbers.add(((Number) t.get("number")).longValue());
        }

        ctx.progress(50, "相似工单簇：分批聚类");
        List<Cluster> raw = new ArrayList<>();
        int batches = (tickets.size() + BATCH_SIZE - 1) / BATCH_SIZE;
        for (int i = 0; i < tickets.size(); i += BATCH_SIZE) {
            List<Map<String, Object>> batch = tickets.subList(i, Math.min(i + BATCH_SIZE, tickets.size()));
            int batchNo = i / BATCH_SIZE + 1;
            ctx.progress(50 + 30 * (batchNo - 1) / batches, "相似工单簇：聚类 " + batchNo + "/" + batches + " 批");
            String resp = ai.chat(user, SYSTEM_PROMPT,
                    "下面是工单列表（每行：工单号 | 客户 | 产品线 | 状态 | 标题 — 描述）：\n\n"
                            + batchLines(batch)
                            + "\n\n请把内容相似的工单归并成簇（主题相同的才归并，宁可少归并不要硬凑）。"
                            + "只输出 JSON 数组（不要代码块、不要解释），每个元素："
                            + "{\"topic\":\"簇主题（15字内）\",\"numbers\":[工单号数组],\"common\":\"共性问题一句话\"}。"
                            + "没有相似簇时输出 []。",
                    Collections.emptyList(), CHAT_MAX_TOKENS, extraBody);
            raw.addAll(parseClusters(resp, knownNumbers));
        }

        // 二次归并：簇太多时按工单数降序截断后送归并
        raw.sort((a, b) -> Integer.compare(b.numbers.size(), a.numbers.size()));
        List<Cluster> toMerge = raw.subList(0, Math.min(raw.size(), MERGE_MAX_CLUSTERS));
        if (toMerge.isEmpty()) {
            return new ArrayList<>();
        }
        // 归并输入转回 Map 形式（与批次输出的 JSON 结构一致）
        List<Map<String, Object>> mergeInput = new ArrayList<>();
        for (Cluster c : toMerge) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", c.topic);
            m.put("numbers", c.numbers);
            m.put("common", c.common);
            mergeInput.add(m);
        }
        ctx.progress(85, "相似工单簇：二次归并");
        String resp = ai.chat(user, SYSTEM_PROMPT,
                "以下是初步归并的工单簇（JSON 数组，numbers 为工单号）：\n\n"
                        + writeJson(mergeInput)
                        + "\n\n请把主题相近的簇归并（合并 numbers 并去重、重写 topic 与 common），"
                        + "无相近簇的原样保留。只输出 JSON 数组，格式与输入一致。",
                Collections.emptyList(), CHAT_MAX_TOKENS, extraBody);
        List<Cluster> merged = parseClusters(resp, knownNumbers);
        merged.sort((a, b) -> Integer.compare(b.numbers.size(), a.numbers.size()));
        return merged;
    }

    /** 聚类批次语料：每行「工单号 | 客户 | 产品线 | 状态 | 标题 — 描述截断」 */
    private static String batchLines(List<Map<String, Object>> tickets) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> t : tickets) {
            sb.append('#').append(t.get("number"))
                    .append(" | ").append(orDash(t.get("customer_name")))
                    .append(" | ").append(orDash(t.get("products")))
                    .append(" | ").append(orDash(t.get("status_name")))
                    .append(" | ").append(orDash(t.get("name")));
            String desc = t.get("description_text") == null ? "" : String.valueOf(t.get("description_text"));
            desc = desc.replaceAll("\\s+", " ").trim();
            if (desc.length() > DESC_MAX) {
                desc = desc.substring(0, DESC_MAX) + "…";
            }
            if (!desc.isEmpty()) {
                sb.append(" — ").append(desc);
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * 宽松解析 AI 返回的簇 JSON：剥掉代码块围栏、截取首个 [ 到最后一个 ]，
     * topic/common 取文本，numbers 只保留真实存在的工单号（其余丢弃）。
     */
    private List<Cluster> parseClusters(String resp, Set<Long> knownNumbers) {
        List<Cluster> result = new ArrayList<>();
        String text = resp == null ? "" : resp.trim();
        int l = text.indexOf('[');
        int r = text.lastIndexOf(']');
        if (l < 0 || r <= l) {
            log.warn("AI 簇输出无 JSON 数组，忽略：{}", abbreviate(text));
            return result;
        }
        try {
            JsonNode arr = mapper.readTree(text.substring(l, r + 1));
            if (!arr.isArray()) {
                return result;
            }
            for (JsonNode n : arr) {
                String topic = n.path("topic").asText("").trim();
                String common = n.path("common").asText("").trim();
                Cluster c = new Cluster(topic, common);
                for (JsonNode num : n.path("numbers")) {
                    String s = num.asText("").replace("#", "").trim();
                    try {
                        long v = Long.parseLong(s);
                        if (knownNumbers.contains(v) && !c.numbers.contains((int) v)) {
                            c.numbers.add((int) v);
                        }
                    } catch (NumberFormatException ignored) {
                        // 非工单号的元素直接丢弃
                    }
                }
                if (!c.numbers.isEmpty()) {
                    result.add(c);
                }
            }
        } catch (Exception e) {
            log.warn("AI 簇输出解析失败，忽略：{}（{}）", abbreviate(text), e.getMessage());
        }
        return result;
    }

    /** 组装完整报告 Markdown（screenshots 非 null 时插入截图分析章节，位置在优化建议之后） */
    private String assemble(Map<String, Object> filterParams, Map<String, Object> cards,
                            int ticketCount, List<Cluster> clusters, String user, long startAt,
                            String summary, String dimension, String advice, String screenshots) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 工单分析报告\n\n");
        sb.append("- 时间范围：").append(rangeText(filterParams)).append('\n');
        String conditions = conditionsText(filterParams);
        sb.append("- 筛选条件：").append(conditions.isEmpty() ? "无（全部工单）" : conditions).append('\n');
        sb.append("- 工单量：").append(ticketCount).append(" 张，其中已解决 ")
                .append(cards.get("resolved") == null ? 0 : cards.get("resolved")).append(" 张\n");
        sb.append("- 生成时间：").append(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .withZone(ZoneOffset.ofHours(8)).format(new Date(startAt).toInstant())).append('\n');
        sb.append("- 触发人：").append(user).append("；耗时 ")
                .append(Math.max(1, (System.currentTimeMillis() - startAt) / 1000)).append(" 秒\n");
        sb.append("- 相似工单簇：").append(clusters.size()).append(" 个\n");
        sb.append("\n---\n\n");
        sb.append(summary.trim()).append("\n\n");
        sb.append(dimension.trim()).append("\n\n");
        sb.append(advice.trim()).append("\n\n");
        if (screenshots != null && !screenshots.trim().isEmpty()) {
            sb.append(screenshots.trim()).append("\n\n");
        }
        sb.append(renderClusters(clusters));
        return sb.toString();
    }

    /** 相似工单簇章节渲染 */
    private static String renderClusters(List<Cluster> clusters) {
        StringBuilder sb = new StringBuilder("## 相似工单簇\n\n");
        if (clusters.isEmpty()) {
            sb.append("筛选范围内未发现明显的相似工单聚集。\n");
            return sb.toString();
        }
        sb.append("> 由 AI 对工单标题与描述分批聚类归并得出，工单号均已校验真实存在，供排查与改进参考。\n\n");
        for (Cluster c : clusters) {
            sb.append("### ").append(c.topic.isEmpty() ? "未命名簇" : c.topic)
                    .append("（").append(c.numbers.size()).append(" 单）\n");
            sb.append("- 涉及工单：");
            for (int i = 0; i < c.numbers.size(); i++) {
                if (i > 0) sb.append('、');
                sb.append('#').append(c.numbers.get(i));
            }
            sb.append('\n');
            if (!c.common.isEmpty()) {
                sb.append("- 共性问题：").append(c.common).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 统计摘要文本（喂给 AI 的结构化数据，与看板口径一致） */
    private static String buildStatsText(Map<String, Object> cards, List<Map<String, Object>> trend,
                                         List<Map<String, Object>> products, List<Map<String, Object>> modules,
                                         List<Map<String, Object>> customers, List<Map<String, Object>> assignees,
                                         List<Map<String, Object>> priorities) {
        StringBuilder sb = new StringBuilder();
        sb.append("【统计卡片】").append(writeJson(cards)).append('\n');
        sb.append("【按月新增与解决趋势】(月份, 新增, 解决)\n");
        for (Map<String, Object> r : trend) {
            sb.append(r.get("month")).append(", 新增 ").append(r.get("created"))
                    .append(", 解决 ").append(r.get("resolved")).append('\n');
        }
        appendDist(sb, "产品线分布", products);
        appendDist(sb, "功能模块分布", modules);
        appendDist(sb, "客户分布 Top15", customers);
        appendDist(sb, "负责人分布", assignees);
        appendDist(sb, "优先级分布", priorities);
        return sb.toString();
    }

    private static void appendDist(StringBuilder sb, String title, List<Map<String, Object>> rows) {
        sb.append("【").append(title).append("】");
        boolean first = true;
        for (Map<String, Object> r : rows) {
            if (!first) sb.append("；");
            first = false;
            sb.append(r.get("name")).append(" = ").append(r.get("n"));
        }
        sb.append('\n');
    }

    /** 时间范围人话描述（meta 与审计共用）：未设置时按默认「近六个月」 */
    public static String rangeText(Map<String, Object> params) {
        Long from = asLong(params.get("from"));
        Long to = asLong(params.get("to"));
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.ofHours(8));
        if (from == null && to == null) {
            return "近六个月";
        }
        String a = from == null ? "（起始不限）" : fmt.format(new Date(from).toInstant());
        String b = to == null ? "（至今）" : fmt.format(new Date(to).toInstant());
        return a + " ~ " + b;
    }

    /** 筛选条件人话描述（meta 与审计共用） */
    public static String conditionsText(Map<String, Object> params) {
        StringBuilder sb = new StringBuilder();
        appendCond(sb, "产品线", params.get("product"));
        appendCond(sb, "客户", params.get("customer"));
        appendCond(sb, "状态", params.get("status_name"));
        return sb.toString();
    }

    private static void appendCond(StringBuilder sb, String label, Object v) {
        if (v != null && !String.valueOf(v).trim().isEmpty()) {
            if (sb.length() > 0) sb.append("、");
            sb.append(label).append("=").append(v);
        }
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }

    private static Long asLong(Object o) {
        if (o == null || String.valueOf(o).trim().isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String writeJson(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String abbreviate(String s) {
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() > 120 ? flat.substring(0, 120) + "…" : flat;
    }
}
