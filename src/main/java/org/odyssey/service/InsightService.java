package org.odyssey.service;

import org.odyssey.security.SensitiveDataSanitizer;
import org.odyssey.store.InsightStore;
import org.odyssey.store.UserConfigStore;
import org.odyssey.util.MdUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 解决经验提炼（spec §5.2③ / D11③、D14）：
 * 对已解决且尚无经验的工单，取标题 + 描述 + 评论喂给触发用户的个人 AI，
 * 提炼一条结构化经验（问题现象 / 原因分析 / 解决方式）落 insight 表。
 * 描述含 [image] 占位的工单随文本一起吃描述截图走多模态（issue 15 缓存链路；
 * Cookie 缺失或图片下载失败降级为纯文本）。
 *
 * 幂等与分批（D14）：按工单粒度——已有经验的工单跳过、单张失败不入库下次重跑再试；
 * 每次任务只提炼 limit 张（默认 200），5k+ 张的全量靠多次触发跑完，任务可随时中断不丢进度。
 * 同步完成后按新增/变更的已解决工单自动增量（TicketSyncService 联动，受个人开关控制）。
 * 存量纯图工单重跑（{@link #rerunImages}）：即使已有经验也重新提炼覆盖。
 */
@Service
public class InsightService {

    private static final Logger log = LoggerFactory.getLogger(InsightService.class);

    /** 单次任务提炼工单上限：约 200 次 AI 调用（几十分钟内跑完，剩余下次继续） */
    public static final int DEFAULT_BATCH_LIMIT = 200;
    /** 描述进语料的截断长度 */
    private static final int DESC_MAX = 800;
    /** 单条评论进语料的截断长度 */
    private static final int COMMENT_MAX = 300;
    /** 单次 AI 调用 max_tokens */
    /** 单张提炼的输出上限：2048 会 glm 思考+正文一起撞顶导致正文为空（迈博 #360299 实测），放宽到 4096 */
    private static final int CHAT_MAX_TOKENS = 4096;
    /** 提炼思考预算封顶（网关最小 1024）：提炼是单轮结构化任务，思考无需放开 */
    private static final int INSIGHT_THINKING_BUDGET = 1024;
    /** 单张工单进语料的截图上限（防 token 爆炸） */
    private static final int MAX_IMAGES = 4;
    /** 语料快照目录（相对 dataDir）：<dataDir>/ai_corpus_snapshot/ */
    private static final String SNAPSHOT_DIR = "ai_corpus_snapshot";
    /** 快照保留期：30 天（每次写入前清理过期快照，防堆积） */
    private static final long SNAPSHOT_TTL_MS = 30L * 24 * 60 * 60 * 1000;

    private static final String SYSTEM_PROMPT =
            "你是质量部门的工单知识管理专家。输入是一张已解决工单的标题、描述与评论记录，"
                    + "可能附有描述中的工单截图，请结合截图内容提炼。"
                    + "输出为简体中文 Markdown 的「解决经验」，固定三个小节："
                    + "「## 问题现象」「## 原因分析」「## 解决方式」。"
                    + "只依据给出的内容提炼，不要编造；信息不足的小节写「记录中没有明确说明」。"
                    + "直接输出 Markdown 正文，不要代码块包裹，不要开场白。";

    private final InsightStore store;
    private final AiGatewayClient ai;
    private final UserConfigStore configStore;
    private final TicketImageStore imageStore;
    private final OnesClient onesClient;
    /** 数据根目录（语料快照落盘用：<dataDir>/ai_corpus_snapshot/） */
    private final Path dataRoot;

    /** 终止请求（协作式）：任务在下一张工单开始前检查到即提前收尾，当前这张跑完不浪费 */
    private final java.util.Set<Long> stopRequests = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 请求终止指定提炼任务（AI 调用不可中断，实际停在下一张开始前） */
    public void requestStop(long taskId) {
        stopRequests.add(taskId);
    }

    public InsightService(InsightStore store, AiGatewayClient ai, UserConfigStore configStore,
                          TicketImageStore imageStore, OnesClient onesClient, Path dataRoot) {
        this.store = store;
        this.ai = ai;
        this.configStore = configStore;
        this.imageStore = imageStore;
        this.onesClient = onesClient;
        this.dataRoot = dataRoot;
    }

    /**
     * 提炼任务体（TaskExecutor 串行调度）。
     *
     * @param onlyUuids 非 null 时只提炼这些工单（同步后自动增量），null = 全量取待提炼队列
     * @param limit     本次最多提炼张数，null 用默认（自动增量场景传 uuids.size() 语义上即可，仍受 DEFAULT 上限保护）
     * @return 本次提炼成功条数
     */
    public int run(TaskExecutor.TaskContext ctx, String user,
                   List<String> onlyUuids, Integer limit) {
        int cap = limit == null || limit <= 0 ? DEFAULT_BATCH_LIMIT : Math.min(limit, DEFAULT_BATCH_LIMIT);
        List<Map<String, Object>> tickets = onlyUuids == null
                ? store.pendingTickets(cap)
                : store.pendingForUuids(onlyUuids, cap);
        return extractAll(ctx, user, tickets);
    }

    /**
     * 存量纯图工单重跑：对已解决的纯图工单（描述只有 [image] 占位）重新提炼，
     * 即使已有经验也覆盖落库（一期纯文本口径提炼的质量不足，二期直接看图）。
     */
    public int rerunImages(TaskExecutor.TaskContext ctx, String user, Integer limit) {
        int cap = limit == null || limit <= 0 ? DEFAULT_BATCH_LIMIT : Math.min(limit, DEFAULT_BATCH_LIMIT);
        return extractAll(ctx, user, store.pureImageTickets(cap));
    }

    /** 提炼循环：逐张吃图/组语料/调 AI/落库，单张失败不中断；返回成功条数 */
    private int extractAll(TaskExecutor.TaskContext ctx, String user,
                           List<Map<String, Object>> tickets) {
        String model = ai.configuredModel();
        if (tickets.isEmpty()) {
            log.info("经验提炼：没有待提炼的已解决工单（user={}）", user);
            return 0;
        }
        int n = tickets.size();
        int ok = 0;
        boolean stopped = false;
        log.info("经验提炼开始：user={}，本批 {} 张", user, n);
        for (int i = 0; i < n; i++) {
            if (stopRequests.remove(ctx.taskId())) {
                stopped = true;
                break;
            }
            Map<String, Object> t = tickets.get(i);
            String uuid = (String) t.get("uuid");
            ctx.progress(100 * i / n, "提炼经验 " + (i + 1) + "/" + n + "（#" + t.get("number") + "）");
            try {
                // AI 语料脱敏（IT 整改）：工单描述/评论含客户明文凭据，进 AI 前先脱敏
                String text = SensitiveDataSanitizer.redact(buildTicketText(t));
                List<AiGatewayClient.AiImage> images = loadDescriptionImages(user, uuid, t);
                // 语料快照（观测需求）：redact 之后、ai.chat 之前的最终发送内容落盘留档
                writeCorpusSnapshot(uuid, text);
                // 思考预算封顶 1024：glm 多模态思考失控会吃满输出预算致正文为空
                //（迈博 #360299 实测 4096 上限下 70s 全是思考、正文空）
                String content = ai.chat(user, SYSTEM_PROMPT, text, images, CHAT_MAX_TOKENS,
                        INSIGHT_THINKING_BUDGET);
                // 落库守卫：围栏平衡（渲染不塌方）+ 产物脱敏（经验正文不落凭据值）
                content = MdUtil.balanceFences(SensitiveDataSanitizer.redact(content));
                if (content.trim().isEmpty()) {
                    // 空内容不入库（多模态场景 glm 思考耗尽输出预算时实测会返回空正文），
                    // 留待下次重跑再试，避免空经验覆盖/占位
                    log.warn("经验提炼空返回，跳过落库（#{}, {}）", t.get("number"), t.get("name"));
                    continue;
                }
                store.upsert(uuid, (String) t.get("customer_name"), (String) t.get("products"),
                        content, model);
                ok++;
            } catch (Exception e) {
                // 单张失败不入库（下次重跑再试），不中断整批
                log.warn("经验提炼失败（#{}, {}）：{}", t.get("number"), t.get("name"), e.getMessage());
            }
        }
        stopRequests.remove(ctx.taskId()); // 清残留（终止请求在最后一轮检查之后才到的场景）
        log.info("经验提炼{}：成功 {}/{} 张（user={}）", stopped ? "被终止" : "完成", ok, n, user);
        return ok;
    }

    /**
     * 语料快照（观测需求）：把实际发送给 AI 的完整语料写入
     * <dataDir>/ai_corpus_snapshot/extract_<ticketUuid>_<时间戳>.txt——
     * 调用点在 redact 之后、ai.chat 之前，快照即最终发送内容（已脱敏、可留档）。
     * 文件头一行元信息：ticketUuid + 时间 + 语料长度；每次写入前清理 30 天前的
     * 旧快照防堆积；快照失败仅记日志，不影响提炼主流程。
     */
    private void writeCorpusSnapshot(String ticketUuid, String corpus) {
        try {
            Path dir = dataRoot.resolve(SNAPSHOT_DIR);
            Files.createDirectories(dir);
            cleanupExpiredSnapshots(dir);
            Date now = new Date();
            String fileTs = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS").format(now);
            Path file = dir.resolve("extract_" + ticketUuid + "_" + fileTs + ".txt");
            String header = "ticketUuid=" + ticketUuid
                    + " time=" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(now)
                    + " length=" + corpus.length();
            String snapshot = header + "\n" + corpus;
            Files.write(file, snapshot.getBytes(StandardCharsets.UTF_8));
            log.info("提炼语料快照已写入：{}", file);
        } catch (Exception e) {
            log.warn("提炼语料快照写入失败（不影响提炼）：uuid={}：{}", ticketUuid, e.getMessage());
        }
    }

    /** 清理超过保留期（30 天）的旧快照文件（尽力而为，单个删除失败不影响其余） */
    private void cleanupExpiredSnapshots(Path dir) {
        long cutoff = System.currentTimeMillis() - SNAPSHOT_TTL_MS;
        java.io.File[] files = dir.toFile().listFiles();
        if (files == null) {
            return;
        }
        for (java.io.File f : files) {
            if (f.isFile() && f.lastModified() < cutoff && f.delete()) {
                log.info("提炼语料快照清理：{}（超 30 天）", f.getName());
            }
        }
    }

    /**
     * 描述截图加载：描述含 [image] 占位时拉取附件里的图片（经 issue 15 缓存链路），
     * 上限 {@link #MAX_IMAGES} 张；Cookie 缺失或任何失败降级为无图（不阻断提炼）。
     */
    private List<AiGatewayClient.AiImage> loadDescriptionImages(String user, String ticketUuid,
                                                                Map<String, Object> ticket) {
        String desc = ticket.get("description_text") == null
                ? "" : String.valueOf(ticket.get("description_text"));
        if (!desc.contains("[image]")) {
            return Collections.emptyList();
        }
        String cookie = configStore.get(user).getOnesCookie();
        if (cookie == null || cookie.trim().isEmpty()) {
            log.warn("描述含图但触发者未配置 ONES Cookie，跳过图片分析：{}", ticketUuid);
            return Collections.emptyList();
        }
        try {
            List<OnesClient.OnesAttachment> images = new ArrayList<>();
            for (OnesClient.OnesAttachment a : onesClient.fetchTaskAttachments(cookie, ticketUuid)) {
                if (isImageName(a.getName())) {
                    images.add(a);
                    if (images.size() >= MAX_IMAGES) {
                        break;
                    }
                }
            }
            List<AiGatewayClient.AiImage> result = new ArrayList<>();
            for (OnesClient.OnesAttachment a : images) {
                try {
                    byte[] bytes = imageStore.getImage(cookie, ticketUuid, a.getUuid());
                    byte[] compressed = compressImage(bytes);
                    // 压缩后统一按 JPEG 发送（JPEG 无透明通道，TYPE_INT_RGB 重编码）
                    String mediaType = compressed != bytes ? "image/jpeg" : mediaTypeOf(a.getName());
                    result.add(new AiGatewayClient.AiImage(mediaType,
                            Base64.getEncoder().encodeToString(compressed)));
                } catch (Exception e) {
                    log.warn("工单截图下载失败，跳过：{} {}：{}", ticketUuid, a.getUuid(), e.getMessage());
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("工单附件列表获取失败，跳过图片分析：{}：{}", ticketUuid, e.getMessage());
            return Collections.emptyList();
        }
    }

    private static boolean isImageName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp");
    }

    /** 截图压缩阈值：原图超过该字节数则降采样 + JPEG 重压缩（迈博 #360299 实测 3 张共 43MB，
     *  base64 后请求体超网关 nginx 上限吃 413 HTML 页，提炼永远失败） */
    static final int IMAGE_COMPRESS_THRESHOLD = 400 * 1024;
    /** 压缩起始最大边长（工单截图按此降采样，逐轮缩小直到达标） */
    static final int IMAGE_MAX_DIM = 1600;

    /**
     * 截图压缩：超过阈值的原图降采样到 IMAGE_MAX_DIM 内并重编码 JPEG，逐轮缩小
     * 边长直到 ≤ 阈值（识别不了的格式原样返回，宁大勿断）。返回新字节数组时调用方
     * 需将 mediaType 换成 image/jpeg。
     */
    static byte[] compressImage(byte[] raw) {
        if (raw == null || raw.length <= IMAGE_COMPRESS_THRESHOLD) {
            return raw;
        }
        try {
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(
                    new java.io.ByteArrayInputStream(raw));
            if (src == null) {
                return raw;
            }
            int w = src.getWidth();
            int h = src.getHeight();
            double scale = Math.min(1.0, (double) IMAGE_MAX_DIM / Math.max(w, h));
            byte[] last = raw;
            while (scale >= 0.12) {
                java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(
                        Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)),
                        java.awt.image.BufferedImage.TYPE_INT_RGB);
                java.awt.Graphics2D g = out.createGraphics();
                g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(src, 0, 0, out.getWidth(), out.getHeight(), null);
                g.dispose();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                javax.imageio.ImageIO.write(out, "jpg", bos);
                last = bos.toByteArray();
                if (last.length <= IMAGE_COMPRESS_THRESHOLD) {
                    return last;
                }
                scale *= 0.7;
            }
            return last; // 质量极限仍超阈值的极端大图：用最后一次压缩结果（聊胜于无）
        } catch (Exception e) {
            return raw; // 解码失败（非常规图片）：原样发送，与既有降级口径一致
        }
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

    /** 单张工单的提炼语料：标题 / 客户 / 产品线 / 状态 / 描述 / 评论 */
    private String buildTicketText(Map<String, Object> t) {
        StringBuilder sb = new StringBuilder();
        sb.append("【标题】").append(t.get("name")).append('\n');
        sb.append("【客户】").append(orDash(t.get("customer_name")))
                .append("【产品线】").append(orDash(t.get("products")))
                .append("【最终状态】").append(orDash(t.get("status_name"))).append('\n');
        String desc = t.get("description_text") == null ? "" : String.valueOf(t.get("description_text"));
        desc = desc.replaceAll("\\s+", " ").trim();
        if (desc.length() > DESC_MAX) {
            desc = desc.substring(0, DESC_MAX) + "…";
        }
        sb.append("【描述】").append(desc.isEmpty() ? "（无）" : desc).append('\n');
        List<Map<String, Object>> comments = store.comments(uuid(t));
        if (comments.isEmpty()) {
            sb.append("【评论】（无）");
        } else {
            sb.append("【评论记录】\n");
            for (Map<String, Object> c : comments) {
                String text = c.get("text") == null ? "" : String.valueOf(c.get("text"));
                text = text.replaceAll("\\s+", " ").trim();
                if (text.length() > COMMENT_MAX) {
                    text = text.substring(0, COMMENT_MAX) + "…";
                }
                sb.append("- ").append(orDash(c.get("from_name"))).append("：").append(text).append('\n');
            }
        }
        return sb.toString();
    }

    private static String uuid(Map<String, Object> t) {
        return String.valueOf(t.get("uuid"));
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }
}
