package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.util.MdUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * AI 网关客户端（Anthropic Messages 协议，配置为全局配置的服务器专用 Key，
 * 全站所有 AI 调用统一走此配置，个人不再配置 AI，见 GlobalConfig）。
 *
 * 网关行为（2026-11-02 实测）：glm-5.3-flash 会先输出 thinking 块再输出 text 块——
 * 解析正文必须按 type=text 过滤，且 max_tokens 要给足，否则全消耗在思考上、正文为空。
 *
 * 正式调用 {@link #chat(String, String, String, int)}：每次调用前现读全局配置（热更新），
 * 带调用间隔限速、超时与重试（仅网络异常/5xx/429），stop_reason=max_tokens 时自动续写拼接。
 *
 * 单线路：服务器直连全局配置的 aiBaseUrl（网关 IP 白名单需包含服务器地址，
 * Key 请使用绑定 10.0.106.110 的「服务器专用虚拟Key」）。
 */
@Service
public class AiGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(AiGatewayClient.class);

    /** 缺省值：调用间隔 1s / 读超时 3min / 重试 2 次；续写最多 8 轮防死循环 */
    private static final int DEF_INTERVAL_MS = 1000;
    private static final int DEF_TIMEOUT_MS = 180_000;
    private static final int DEF_MAX_RETRIES = 2;
    private static final int MAX_CONTINUATIONS = 8;
    private static final long RETRY_BACKOFF_MS = 2000;

    /** 流式通道专用超时：连接 5s；读超时 60s（SSE 按块间隔计时，HttpURLConnection 读超时即单次 read 阻塞上限） */
    private static final int STREAM_CONNECT_TIMEOUT_MS = 5_000;
    private static final int STREAM_READ_TIMEOUT_MS = 60_000;

    private final ObjectMapper mapper = new ObjectMapper();
    private final GlobalConfigStore globalConfigStore;

    /** 全局共享的上次调用时刻（毫秒），实现跨调用的间隔限速 */
    private long lastCallAt = 0;

    public AiGatewayClient(GlobalConfigStore globalConfigStore) {
        this.globalConfigStore = globalConfigStore;
    }

    /** AI 配置不完整或密钥无效（可识别异常，供任务层给出明确失败提示） */
    public static class AiConfigException extends RuntimeException {
        public AiConfigException(String message) {
            super(message);
        }
    }

    /** AI 调用失败（重试耗尽/网关拒绝等非配置类错误） */
    public static class AiCallException extends RuntimeException {
        public AiCallException(String message) {
            super(message);
        }

        public AiCallException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 网关返回 HTTP 错误状态（区别于连接层失败，用于决定同线路重试还是换线路） */
    private static class HttpErrorException extends IOException {
        final int status;

        HttpErrorException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** 多模态输入的一张图片（base64 编码），mediaType 为 image/png 等 MIME 类型 */
    public static class AiImage {
        private final String mediaType;
        private final String base64Data;

        public AiImage(String mediaType, String base64Data) {
            this.mediaType = mediaType;
            this.base64Data = base64Data;
        }

        public String getMediaType() {
            return mediaType;
        }

        public String getBase64Data() {
            return base64Data;
        }
    }

    /**
     * 正式对话调用：系统提示词 + 用户正文 → 模型正文文本。
     * 长输出被 max_tokens 截断（stop_reason=max_tokens）时自动带上下文续写并拼接。
     *
     * @param user 触发用户（AI 配置按其个人配置解析）
     * @param maxTokens 单轮 max_tokens（网关会先消耗在 thinking 上，报告类建议 ≥4096）
     */
    public String chat(String user, String system, String userText, int maxTokens) {
        return chat(user, system, userText, Collections.emptyList(), maxTokens);
    }

    /** 多模态重载：images 非空时用户消息的 content 为块数组（image 块在前、text 块在后） */
    public String chat(String user, String system, String userText, List<AiImage> images, int maxTokens) {
        GlobalConfig cfg = requireConfig(user);
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(message("user", userText, images));

        StringBuilder all = new StringBuilder();
        long inTokens = 0;
        long outTokens = 0;
        for (int round = 0; ; round++) {
            JsonNode resp = postMessages(cfg, system, messages, maxTokens);
            String part = joinText(resp);
            all.append(part);
            // 围栏平衡保底（第一道闸，全局 choke point）：每轮拼接后修正未闭合代码块——
            // 续写模型自起新标题/重开围栏（生产 msg#57 乱版根因）时渲染不塌方；
            // 最终返回前的最后一次拼接即终止轮，此处一并覆盖
            MdUtil.balanceFences(all);
            inTokens += resp.path("usage").path("input_tokens").asLong(0);
            outTokens += resp.path("usage").path("output_tokens").asLong(0);
            String stop = resp.path("stop_reason").asText("");
            if (!"max_tokens".equals(stop) || all.length() == 0 || round >= MAX_CONTINUATIONS) {
                log.info("AI 调用完成（user={} {} {}）：轮数 {}，token in={} out={}",
                        user, cfg.getAiModel(), cfg.getAiBaseUrl(), round + 1, inTokens, outTokens);
                return all.toString();
            }
            // 续写：把已生成的部分作为 assistant 消息带回，要求从中断处继续
            messages.add(message("assistant", all.toString()));
            messages.add(message("user", "继续输出剩余内容，从中断处直接续写，不要重复已有内容。"));
            log.info("AI 输出被 max_tokens 截断（已 {} 字符），第 {} 次续写", all.length(), round + 1);
        }
    }

    /** 默认 max_tokens 的便捷重载 */
    public String chat(String user, String system, String userText) {
        return chat(user, system, userText, 4096);
    }

    /**
     * 指定思考预算的重载：thinking = {type: enabled, budget_tokens}，封顶模型思考篇幅，
     * 保证长正文有输出预算（glm 思考模式不限流时会吃满 max_tokens 导致正文为空）。
     * budget 最小 1024（网关限制）；null/小于 1024 视为不限制（保持默认行为）。
     */
    public String chat(String user, String system, String userText,
                       List<AiImage> images, int maxTokens, Integer thinkingBudget) {
        if (thinkingBudget == null || thinkingBudget < 1024) {
            return chat(user, system, userText, images, maxTokens);
        }
        Map<String, Object> thinking = new LinkedHashMap<>();
        thinking.put("type", "enabled");
        thinking.put("budget_tokens", thinkingBudget);
        return chat(user, system, userText, images, maxTokens,
                Collections.singletonMap("thinking", thinking));
    }

    /** 附加请求体字段的重载（如 thinking 控制），其余行为与基础版一致 */
    public String chat(String user, String system, String userText,
                       List<AiImage> images, int maxTokens, Map<String, Object> extraBody) {
        GlobalConfig cfg = requireConfig(user);
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(message("user", userText, images));

        StringBuilder all = new StringBuilder();
        long inTokens = 0;
        long outTokens = 0;
        for (int round = 0; ; round++) {
            JsonNode resp = postMessages(cfg, system, messages, maxTokens, extraBody);
            String part = joinText(resp);
            all.append(part);
            // 围栏平衡保底（第一道闸，全局 choke point，与基础版同口径）
            MdUtil.balanceFences(all);
            inTokens += resp.path("usage").path("input_tokens").asLong(0);
            outTokens += resp.path("usage").path("output_tokens").asLong(0);
            String stop = resp.path("stop_reason").asText("");
            if (!"max_tokens".equals(stop) || all.length() == 0 || round >= MAX_CONTINUATIONS) {
                log.info("AI 调用完成（user={} {} {}）：轮数 {}，token in={} out={}",
                        user, cfg.getAiModel(), cfg.getAiBaseUrl(), round + 1, inTokens, outTokens);
                return all.toString();
            }
            // 续写：把已生成的部分作为 assistant 消息带回，要求从中断处继续
            messages.add(message("assistant", all.toString()));
            messages.add(message("user", "继续输出剩余内容，从中断处直接续写，不要重复已有内容。"));
            log.info("AI 输出被 max_tokens 截断（已 {} 字符），第 {} 次续写", all.length(), round + 1);
        }
    }

    /**
     * tool_use 单轮通道（智能支持 M1）：发一次带 tools 定义的请求，原样返回网关完整响应 JSON
     * （含 content 块数组——tool_use 块为 {type,id,name,input}——与 stop_reason）。
     *
     * 与 {@link #chat} 的区别：不做 max_tokens 续写、不提取正文文本，tool_use 循环
     * （把 tool_result 回传再请求）由上层管理；messages 里的 map 直接作为 Anthropic
     * messages 数组元素，tool_result 的 user 消息与含 tool_use 的 assistant 消息由上层构造原始 map。
     *
     * 复用 postMessages 既有链路（限速/超时/重试/异常分类），tools 仅经 extraBody 并入请求体。
     *
     * @param user      触发用户（仅用于配置解析与日志归因）
     * @param tools     Anthropic 工具定义数组（{name,description,input_schema}），null 视为不带 tools
     */
    public JsonNode chatRound(String user, String system,
                              List<Map<String, Object>> messages,
                              List<Map<String, Object>> tools, int maxTokens) {
        return chatRound(user, system, messages, tools, maxTokens, null);
    }

    /**
     * tool_use 单轮通道重载（可带附加请求体字段）：与 5 参版行为一致，
     * extraBody（如 {"thinking":{"type":"enabled","budget_tokens":N}} 封顶思考预算）
     * 与 tools 一并并入请求体（tools 在前）；extraBody 为 null 且不带 tools 时与 5 参版完全一致。
     */
    public JsonNode chatRound(String user, String system,
                              List<Map<String, Object>> messages,
                              List<Map<String, Object>> tools, int maxTokens,
                              Map<String, Object> extraBody) {
        GlobalConfig cfg = requireConfig(user);
        Map<String, Object> body = new LinkedHashMap<>();
        if (tools != null) {
            body.put("tools", tools);
        }
        if (extraBody != null) {
            body.putAll(extraBody);
        }
        return postMessages(cfg, system, messages, maxTokens, body.isEmpty() ? null : body);
    }

    /**
     * 流式对话通道（AI 知识库问答 B2）：POST {base}/v1/messages（stream=true），逐行解析网关 SSE，
     * 每收到一个正文片段即回调 onDelta（true streaming），并返回拼接后的完整正文。
     *
     * 网关 SSE 格式（2026-12-23 实测）：event 为 message_start / ping / content_block_start /
     * content_block_delta / message_delta / message_stop；delta 分 thinking_delta 与 text_delta 两种，
     * 只透传 text_delta，thinking_delta 忽略不回调。
     *
     * 与 {@link #chat} 的关键差异——不做自动重试：流式期间部分内容已回调给上层（前端已展示），
     * 重试会导致内容重复输出，故任何失败（连接/HTTP 错误/流中 error 事件/中途断连）直接抛
     * {@link AiCallException}，由调用方决定提示与收尾；限速沿用既有 throttle（batch 类与交互类
     * 分离限速为后续任务）。
     *
     * @param model     模型名（覆盖全局配置的 aiModel，知识库问答走独立模型）
     * @param onDelta   正文片段回调（参数为 deltaType 与 text；仅 text_delta 会回调），可为 null
     * @return 全部 text_delta 拼接成的完整正文
     */
    public String streamChat(String model, String system, String userText, List<AiImage> images,
                             int maxTokens, BiConsumer<String, String> onDelta) {
        GlobalConfig cfg = requireConfig(null);
        String url = trimEnd(cfg.getAiBaseUrl(), '/') + "/v1/messages";
        throttle(cfg);
        StringBuilder all = new StringBuilder();
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(STREAM_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(STREAM_READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty("x-api-key", cfg.getAiApiKey());
            conn.setRequestProperty("anthropic-version", "2023-06-01");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            if (system != null && !system.isEmpty()) {
                body.put("system", system);
            }
            body.put("max_tokens", maxTokens);
            body.put("stream", true);
            body.put("messages", Collections.singletonList(message("user", userText, images)));
            try (OutputStream out = conn.getOutputStream()) {
                out.write(mapper.writeValueAsBytes(body));
            }

            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                String err = readStream(conn.getErrorStream());
                throw new AiCallException("AI 流式调用失败（HTTP " + status + "）："
                        + (err.length() > 200 ? err.substring(0, 200) : err));
            }

            boolean ended = false;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String eventName = "";
                String line;
                // SSE 逐行解析：event: 行记事件类型，data: 行取 JSON，空行为事件分隔
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith(":")) {
                        continue;
                    }
                    if (line.startsWith("event:")) {
                        eventName = line.substring("event:".length()).trim();
                        continue;
                    }
                    if (!line.startsWith("data:")) {
                        continue; // 其余行（如未来扩展字段）直接跳过
                    }
                    String data = line.substring("data:".length()).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) {
                        continue;
                    }
                    JsonNode node = mapper.readTree(data);
                    // 事件类型以 data JSON 的 type 字段为准，缺失时回退到 event: 行的值
                    String type = node.has("type") ? node.path("type").asText() : eventName;
                    if ("message_stop".equals(type)) {
                        ended = true; // 正常结束
                        break;
                    }
                    if ("error".equals(type)) {
                        // 事件流中的错误（如 overloaded）也要带上 message 抛出
                        String msg = node.path("error").path("message").asText("网关返回 error 事件");
                        throw new AiCallException("AI 流式调用失败：" + msg);
                    }
                    if ("content_block_delta".equals(type)) {
                        JsonNode delta = node.path("delta");
                        if ("text_delta".equals(delta.path("type").asText())) {
                            String text = delta.path("text").asText("");
                            if (onDelta != null) {
                                onDelta.accept("text_delta", text);
                            }
                            all.append(text);
                        }
                        // thinking_delta 等其他 delta 忽略，不回调不拼接
                    }
                }
            }
            // 连接在 message_stop 之前结束（服务端中断/非正常断开）视为失败，不悬挂也不静默截断
            if (!ended) {
                throw new AiCallException("AI 流式响应中断：连接在 message_stop 之前结束，已收到 "
                        + all.length() + " 字符");
            }
            log.info("AI 流式调用完成（model={}）：正文 {} 字符", model, all.length());
            return all.toString();
        } catch (IOException e) {
            // 流式不自动重试（部分内容已回调，重试会重复输出），连接层失败直接抛出
            throw new AiCallException("AI 流式调用失败：" + e.getMessage(), e);
        }
    }

    /**
     * 读取并校验全局 AI 配置（服务器专用 Key，每次调用现读，支持热更新）；缺失抛 AiConfigException。
     * user 参数仅用于日志归因（谁触发的调用），不再参与配置解析。
     */
    private GlobalConfig requireConfig(String user) {
        GlobalConfig cfg = globalConfigStore.get();
        if (isBlank(cfg.getAiBaseUrl()) || isBlank(cfg.getAiApiKey()) || isBlank(cfg.getAiModel())) {
            throw new AiConfigException(
                    "AI 配置不完整：请联系管理员在「系统管理 → 全局配置」中填写 AI Base URL、API Key 与模型名");
        }
        return cfg;
    }

    /** 全局 AI 配置是否完整（接口层预检查用，避免白起任务/白落消息） */
    public boolean isConfigured() {
        GlobalConfig cfg = globalConfigStore.get();
        return !isBlank(cfg.getAiBaseUrl()) && !isBlank(cfg.getAiApiKey()) && !isBlank(cfg.getAiModel());
    }

    /** 全局配置的主模型名（任务落库记 model 字段用） */
    public String configuredModel() {
        return globalConfigStore.get().getAiModel();
    }

    /** 摘要模型覆盖请求体（密集语料场景防思考失控；未配置摘要模型则空 map 不覆盖） */
    public Map<String, Object> summaryModelBody() {
        String m = globalConfigStore.get().getAiSummaryModel();
        return (m == null || m.trim().isEmpty()) ? Collections.<String, Object>emptyMap()
                : Collections.<String, Object>singletonMap("model", m.trim());
    }

    /** 聚类模型覆盖请求体（AI 报告相似工单簇批次用；未配置则空 map 不覆盖） */
    public Map<String, Object> clusterModelBody() {
        String m = globalConfigStore.get().getAiClusterModel();
        return (m == null || m.trim().isEmpty()) ? Collections.<String, Object>emptyMap()
                : Collections.<String, Object>singletonMap("model", m.trim());
    }

    /**
     * 单轮 HTTP 调用（含限速与重试），返回响应 JSON。
     * 单线路直连：5xx/429 同线路重试；连接层失败与 4xx（如 403 IP 白名单）直接抛出；
     * 密钥无效（401）为配置类错误，直接抛出。
     */
    private JsonNode postMessages(GlobalConfig cfg, String system,
                                  List<Map<String, Object>> messages, int maxTokens) {
        return postMessages(cfg, system, messages, maxTokens, null);
    }

    /** 带附加请求体字段的单轮调用（extraBody 为 null 时与基础版一致） */
    private JsonNode postMessages(GlobalConfig cfg, String system,
                                  List<Map<String, Object>> messages, int maxTokens,
                                  Map<String, Object> extraBody) {
        int timeout = of(cfg.getAiTimeoutMs(), DEF_TIMEOUT_MS);
        int maxRetries = of(cfg.getAiMaxRetries(), DEF_MAX_RETRIES);
        String url = trimEnd(cfg.getAiBaseUrl(), '/') + "/v1/messages";
        Exception last = null;
        for (int attempt = 1; attempt <= maxRetries + 1; attempt++) {
            throttle(cfg);
            try {
                return doOnce(cfg, url, system, messages, maxTokens, timeout, extraBody);
            } catch (AiConfigException e) {
                throw e; // 密钥无效/配置类错误，不重试
            } catch (HttpErrorException e) {
                last = e;
                if ((e.status >= 500 || e.status == 429) && attempt <= maxRetries) {
                    log.warn("AI 调用失败（第 {}/{} 次）：{}，{}ms 后重试",
                            attempt, maxRetries + 1, e.getMessage(), RETRY_BACKOFF_MS);
                    sleep(RETRY_BACKOFF_MS);
                    continue;
                }
                break; // 其余 HTTP 错误不再重试
            } catch (IOException e) {
                last = e;
                log.info("AI 网关连接失败：{}", e.getMessage());
                break; // 连接层失败不重试
            }
        }
        throw new AiCallException("AI 调用失败：" + last.getMessage(), last);
    }

    /** 真正发一次请求；非 2xx 按状态分类抛异常 */
    private JsonNode doOnce(GlobalConfig cfg, String url, String system,
                            List<Map<String, Object>> messages, int maxTokens, int timeout,
                            Map<String, Object> extraBody)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new java.net.URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(timeout);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("x-api-key", cfg.getAiApiKey());
        conn.setRequestProperty("anthropic-version", "2023-06-01");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", cfg.getAiModel());
        if (system != null && !system.isEmpty()) {
            body.put("system", system);
        }
        body.put("max_tokens", maxTokens);
        body.put("messages", messages);
        if (extraBody != null) {
            body.putAll(extraBody);
        }
        try (OutputStream out = conn.getOutputStream()) {
            out.write(mapper.writeValueAsBytes(body));
        }

        int status = conn.getResponseCode();
        String text = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
        if (status >= 400) {
            JsonNode node = parseOrEmpty(text);
            // 网关错误体兼容两种格式：{"error":{"message":..}} 与 {"message":..}
            String detail = node.path("error").path("message").asText(
                    node.path("message").asText(null));
            if (status == 401) {
                throw new AiConfigException("AI 密钥无效或无权限（HTTP 401）"
                        + (detail == null ? "" : "：" + detail));
            }
            // 403（如 IP 白名单）等 HTTP 错误视为线路/网关问题，参与换线
            throw new HttpErrorException(status,
                    "网关返回 HTTP " + status + (detail == null ? "" : "：" + detail));
        }
        return parseOrEmpty(text);
    }

    /** 调用间隔限速：距上次调用发起不足间隔则等待 */
    private void throttle(GlobalConfig cfg) {
        int interval = of(cfg.getAiCallIntervalMs(), DEF_INTERVAL_MS);
        if (interval <= 0) {
            return;
        }
        long wait;
        synchronized (this) {
            long now = System.currentTimeMillis();
            wait = lastCallAt + interval - now;
            lastCallAt = now + Math.max(0, wait);
        }
        if (wait > 0) {
            sleep(wait);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int of(Integer v, int def) {
        return v == null || v <= 0 ? def : v;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static JsonNode parseOrEmpty(String text) throws IOException {
        return new ObjectMapper().readTree(text == null || text.isEmpty() ? "{}" : text);
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    /** 用户消息构造：无图时 content 为字符串；有图时为块数组（image 块在前、text 块在后） */
    private static Map<String, Object> message(String role, String text, List<AiImage> images) {
        if (images == null || images.isEmpty()) {
            return message(role, text);
        }
        List<Map<String, Object>> blocks = new ArrayList<>();
        for (AiImage img : images) {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("type", "base64");
            source.put("media_type", img.getMediaType());
            source.put("data", img.getBase64Data());
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "image");
            block.put("source", source);
            blocks.add(block);
        }
        Map<String, Object> textBlock = new LinkedHashMap<>();
        textBlock.put("type", "text");
        textBlock.put("text", text);
        blocks.add(textBlock);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", blocks);
        return m;
    }

    /** 语义检索默认嵌入模型（网关已验证 text-embedding-3-small / 1536 维批量可用，issue 27） */
    public static final String EMBEDDING_MODEL = "text-embedding-3-small";

    /**
     * 批量文本嵌入（issue 27 语义检索）：POST {base}/v1/embeddings（OpenAI 兼容格式），
     * 返回与输入顺序一一对应的向量数组（按响应 index 归位）。沿用个人配置的超时与限速；
     * 失败抛 AiCallException / AiConfigException，调用方决定降级方式。
     */
    public float[][] embedBatch(String user, List<String> texts) {
        GlobalConfig cfg = requireConfig(user);
        String url = trimEnd(cfg.getAiBaseUrl(), '/') + "/v1/embeddings";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", EMBEDDING_MODEL);
        body.put("input", texts);
        throttle(cfg);
        try {
            HttpURLConnection conn = (HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(of(cfg.getAiTimeoutMs(), DEF_TIMEOUT_MS));
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + cfg.getAiApiKey());
            try (OutputStream out = conn.getOutputStream()) {
                out.write(mapper.writeValueAsBytes(body));
            }
            int status = conn.getResponseCode();
            String text = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (status >= 400) {
                throw new AiCallException("嵌入调用失败（HTTP " + status + "）："
                        + (text == null ? "" : text.length() > 200 ? text.substring(0, 200) : text));
            }
            JsonNode resp = parseOrEmpty(text);
            float[][] result = new float[texts.size()][];
            for (JsonNode item : resp.path("data")) {
                int index = item.path("index").asInt(-1);
                JsonNode arr = item.path("embedding");
                if (index < 0 || index >= result.length || !arr.isArray()) {
                    throw new AiCallException("嵌入响应格式异常：index=" + index);
                }
                float[] v = new float[arr.size()];
                for (int i = 0; i < arr.size(); i++) {
                    v[i] = (float) arr.get(i).asDouble();
                }
                result[index] = v;
            }
            for (int i = 0; i < result.length; i++) {
                if (result[i] == null) {
                    throw new AiCallException("嵌入响应缺少第 " + i + " 项向量");
                }
            }
            return result;
        } catch (AiCallException e) {
            throw e;
        } catch (IOException e) {
            throw new AiCallException("嵌入调用失败：" + e.getMessage(), e);
        }
    }

    /**
     * 连通性测试：向 {baseUrl}/v1/messages 发一次最小请求（max_tokens=64），
     * 根据网关返回判断配置是否可用。不抛异常，失败原因放入结果。
     *
     * @return ok=是否可用；message=人类可读说明（成功含模型回复与耗时）
     */
    public Map<String, Object> testConnectivity(String baseUrl, String apiKey, String model) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        long start = System.currentTimeMillis();
        String lastMessage;
        try {
            HttpURLConnection conn = (HttpURLConnection) new java.net.URL(
                    trimEnd(baseUrl, '/') + "/v1/messages").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("x-api-key", apiKey);
            conn.setRequestProperty("anthropic-version", "2023-06-01");

            Map<String, Object> message = new LinkedHashMap<>();
            message.put("role", "user");
            message.put("content", "连通测试，请只回复：pong");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            // 模型会先输出 thinking 块再输出 text 块，给足 token 保证有正文可回
            body.put("max_tokens", 64);
            body.put("messages", Collections.singletonList(message));

            try (OutputStream out = conn.getOutputStream()) {
                out.write(mapper.writeValueAsBytes(body));
            }

            int status = conn.getResponseCode();
            String text = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            JsonNode node = mapper.readTree(text == null || text.isEmpty() ? "{}" : text);

            if (status >= 200 && status < 300) {
                long latency = System.currentTimeMillis() - start;
                String reply = firstText(node);
                result.put("ok", true);
                result.put("message", "连通正常（" + latency + " ms）"
                        + (reply.isEmpty() ? "" : "，模型回复：" + reply));
                result.put("latency_ms", latency);
                log.info("AI 连通性测试（{} {}）：{}", baseUrl, model, result.get("message"));
                return result;
            }
            String detail = node.path("error").path("message").asText(
                    node.path("message").asText(null));
            lastMessage = "网关返回 HTTP " + status + (detail == null ? "" : "：" + detail);
        } catch (Exception e) {
            lastMessage = "连接失败：" + e.getMessage();
        }
        result.put("message", lastMessage);
        log.info("AI 连通性测试（{} {}）：{}", baseUrl, model, result.get("message"));
        return result;
    }

    /** 读取响应流为字符串；流为 null（无内容）时返回空串 */
    private static String readStream(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        in.close();
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 取 Anthropic 响应里的正文文本（第一个 type=text 的 content 块；thinking 块跳过），无则空串 */
    private static String firstText(JsonNode node) {
        JsonNode content = node.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asText())) {
                    return block.path("text").asText("");
                }
            }
        }
        return "";
    }

    /** 拼接响应里全部 type=text 的正文块（续写轮次中正文可能拆成多块），跳过 thinking 块 */
    private static String joinText(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        JsonNode content = node.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asText())) {
                    sb.append(block.path("text").asText(""));
                }
            }
        }
        return sb.toString();
    }

    private static String trimEnd(String s, char c) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == c) {
            end--;
        }
        return s.substring(0, end);
    }
}
