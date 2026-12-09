package com.wms.analyzer.web;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wms.analyzer.dsh.DshAcpClient;
import com.wms.analyzer.dsh.DshAskContext;
import com.wms.analyzer.dsh.DshAskRegistry;
import com.wms.analyzer.util.AskId;

/**
 * 内核反问用户时的接收端点（内核 → 平台这一半，决策见 docs/adr/0007-ask-user-over-acp.md）。
 *
 * <p>内核侧的回答方插件（{@code wms-ask-bridge}）把 {@code ask_user_question} 的问题转到这里，
 * 这里按<b>内核会话号</b>找到对应的那次提问、把问题推到页面，然后把答复还回内核 ——
 * 对模型来说这就是一次普通的工具调用，只是慢一点。
 *
 * <p><b>这里不阻塞等人</b>：第一次调用把问题挂到那次提问上（同时推 SSE 事件），返回
 * {@code 202 Accepted}；插件带着同一份请求每两秒来问一次，直到拿到 {@code 200} 的答复。
 * 等人的是内核那次工具调用本身，平台不需要为此占一个 Tomcat 线程，也不会撞上
 * Node {@code fetch} 默认 300 秒的响应超时（人能想多久就想多久）。
 *
 * <p><b>为什么按会话号找</b>：内核手上只有会话号（那是它唯一的身份），而平台是按提问组织上下文的，
 * 两者的对应关系在 {@code DshAgentEngine} 建会话时就绑好了（{@link DshAskRegistry#bindSession}）。
 *
 * <p><b>这个端点也是免登录的</b>（内核没有浏览器会话），所以门与 MCP 端点同一套路子，
 * 只是把"路径里的一次性令牌"换成"请求头里的进程令牌"：
 * <ol>
 *   <li>{@code X-Wms-Ask-Token} 必须等于当前内核进程的令牌（由 {@code DshAcpClient} 起进程时现生成、
 *       经环境变量交给内核）—— 令牌不在 URL 里，免得进访问日志；</li>
 *   <li>只接受来自回环地址的请求（内核只在本机跑）；</li>
 *   <li>会话号只在这次提问活着的时候有效，提问收尾即解绑。</li>
 * </ol>
 *
 * <p>路径刻意不在 {@code /api/**} 下（那条前缀上挂着"必须登录"），也刻意避开
 * {@code ReadOnlyGuardFilter} 的禁用词（{@code /patch} 等）。
 */
@RestController
public class KernelAskController {

    private static final Logger log = LoggerFactory.getLogger(KernelAskController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 令牌的请求头名；与内核侧桥插件里写死的那一个必须一致。 */
    private static final String TOKEN_HEADER = "X-Wms-Ask-Token";

    /** "还没人答"的 202 响应体；形状固定，插件只按状态码判断，带一个字段是为了人工排查时看得懂。 */
    private static final String PENDING = "{\"status\":\"pending\"}";

    private final DshAskRegistry registry;
    private final DshAcpClient acpClient;

    public KernelAskController(DshAskRegistry registry, DshAcpClient acpClient) {
        this.registry = registry;
        this.acpClient = acpClient;
    }

    @PostMapping(DshAcpClient.ASK_ENDPOINT_PATH)
    public ResponseEntity<String> ask(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                      @RequestBody(required = false) String body,
                                      HttpServletRequest request) {
        if (!McpToolController.isLoopback(request.getRemoteAddr())) {
            log.warn("拒绝非本机地址访问反问端点：{}", request.getRemoteAddr());
            return error(HttpStatus.FORBIDDEN, "只接受本机请求");
        }
        String expected = acpClient.getBridgeToken();
        if (expected == null || expected.isEmpty() || token == null || !expected.equals(token)) {
            // 不区分"没带令牌"和"令牌不对"：对外都是同一句话。令牌本身绝不进日志
            log.warn("反问端点收到令牌不对的请求，来自 {}", request.getRemoteAddr());
            return error(HttpStatus.FORBIDDEN, "令牌不对");
        }

        JsonNode frame;
        try {
            frame = body == null || body.trim().isEmpty() ? null : MAPPER.readTree(body);
        } catch (Exception e) {
            // 不打印原文（问题里可能带被分析仓库的上下文），只记长度
            log.warn("反问请求体不是合法 JSON（{} 字符）：{}", body == null ? 0 : body.length(), e.getMessage());
            return error(HttpStatus.BAD_REQUEST, "请求体不是合法 JSON");
        }
        if (frame == null || !frame.isObject()) {
            log.warn("反问请求体不是 JSON 对象");
            return error(HttpStatus.BAD_REQUEST, "请求体不是 JSON 对象");
        }

        String sessionId = text(frame, "sessionId");
        DshAskContext ctx = registry.findBySession(sessionId);
        if (ctx == null) {
            // 与 MCP 端点同一条口径：会话已经收尾（或压根不是本服务发起的会话）时，
            // 内核还在反问，说明它没有随着收尾停下来
            log.info("反问端点收到已失效会话号的请求（会话 {}），来自 {}",
                    sessionId == null || sessionId.isEmpty() ? "(没带)" : sessionId, request.getRemoteAddr());
            return error(HttpStatus.NOT_FOUND, "没有对应的提问");
        }

        // 反问走的是 Tomcat 线程，不在分析线程上：绑上这次提问的 askId，日志才能落到对应那次提问上
        // （线程池化，finally 必须清）。每次轮询都只花这一小段，不在这里等人 —— 见类注释
        AskId.bind(ctx.getAskId());
        try {
            String answers = ctx.fetchAnswer(frame.toString());
            if (answers == null) {
                // 问题已经挂到页面上（第一次就是这一次），还没人答：让插件过一会儿再来
                return ResponseEntity.status(HttpStatus.ACCEPTED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(PENDING);
            }
            return ResponseEntity.status(HttpStatus.OK)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(answers);
        } finally {
            AskId.clear();
        }
    }

    private static ResponseEntity<String> error(HttpStatus status, String message) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("message", message == null ? "" : message);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(node.toString());
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
