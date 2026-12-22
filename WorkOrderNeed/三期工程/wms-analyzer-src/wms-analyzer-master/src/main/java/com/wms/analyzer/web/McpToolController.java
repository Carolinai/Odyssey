package com.wms.analyzer.web;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wms.analyzer.ai.AiToolDef;
import com.wms.analyzer.dsh.DshAskContext;
import com.wms.analyzer.dsh.DshAskRegistry;
import com.wms.analyzer.dsh.DshException;
import com.wms.analyzer.service.ToolService;
import com.wms.analyzer.util.AskId;

/**
 * 把 8 个只读工具经 MCP 回授给 DeepSeek Harness 内核（Streamable HTTP）。
 *
 * <p>内核是独立进程，够不着 Spring 的容器，所以工具执行只能走网络回来。这一层同时是
 * <b>工具层准入</b>的落点：预算、用户停止、工作副本漂移都在
 * {@link DshAskContext#execute} 里判，内核拿到的只是"工具返回了这么一段话"。
 *
 * <p><b>协议</b>：MCP Streamable HTTP 的最小子集 —— {@code initialize}、
 * {@code notifications/initialized}、{@code ping}、{@code tools/list}、{@code tools/call}，
 * 其余方法一律 {@code -32601}。请求回 {@code application/json}（规范允许服务端在
 * {@code application/json} 与 {@code text/event-stream} 之间二选一），通知回 202 空体。
 * 刻意不做 {@code Mcp-Session-Id}：本服务无状态，一次提问的上下文全部挂在 URL 的令牌上。
 *
 * <p>因为是手写的（官方 MCP Java SDK 要 JDK 17，本工程是 Java 8），协议修订号按客户端报的
 * 回显；认不出来就退回 {@code 2025-03-26}（MCP TypeScript SDK 的
 * {@code DEFAULT_NEGOTIATED_PROTOCOL_VERSION}）。这几个方法在该区间内形状稳定。
 *
 * <p><b>这个端点是免登录的</b>，所以门开得很小，三条一起才有意义：
 * <ol>
 *   <li>路径里带一次性令牌，只映射到"这一次提问的上下文"，拿不到用户、角色、别的项目；</li>
 *   <li>只接受来自回环地址的请求（内核只在本机跑）；</li>
 *   <li>令牌提问结束即注销，窗口只有这一轮提问那么长。</li>
 * </ol>
 * 这里也刻意不是 {@code /api/**}：那条前缀上挂着"必须登录"的拦截器，而内核没有会话。
 */
@RestController
public class McpToolController {

    private static final Logger log = LoggerFactory.getLogger(McpToolController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 认得的 MCP 协议修订号：仅在客户端报的版本不在这里时才回退。 */
    private static final Set<String> KNOWN_PROTOCOL_VERSIONS = new LinkedHashSet<String>();
    static {
        KNOWN_PROTOCOL_VERSIONS.add("2024-11-05");
        KNOWN_PROTOCOL_VERSIONS.add("2025-03-26");
        KNOWN_PROTOCOL_VERSIONS.add("2025-06-18");
        KNOWN_PROTOCOL_VERSIONS.add("2025-11-25");
    }
    /** 认不出来时的回退版本（MCP TypeScript SDK 的 DEFAULT_NEGOTIATED_PROTOCOL_VERSION）。 */
    private static final String FALLBACK_PROTOCOL_VERSION = "2025-03-26";

    private static final String M_INITIALIZE = "initialize";
    private static final String M_INITIALIZED = "notifications/initialized";
    private static final String M_CANCELLED = "notifications/cancelled";
    private static final String M_PING = "ping";
    private static final String M_TOOLS_LIST = "tools/list";
    private static final String M_TOOLS_CALL = "tools/call";

    private final DshAskRegistry registry;
    private final ToolService toolService;

    public McpToolController(DshAskRegistry registry, ToolService toolService) {
        this.registry = registry;
        this.toolService = toolService;
    }

    /**
     * MCP Streamable HTTP 规范里的 {@code GET}：客户端可以拿它开一条「服务端 → 客户端」的推送流。
     *
     * <p>本服务没有服务端发起的东西（没有采样请求、没有服务端通知），按规范就<b>明确回 405</b> ——
     * 这正是规范给"不提供这条流"规定的答复，客户端收到后会继续用 POST 走请求/应答。
     * 不显式接住它的话，Spring 会走"方法不支持"的异常通道，而这类客户端的
     * {@code Accept} 通常只有 {@code text/event-stream}：连错误体都写不出去，
     * 于是每次提问都在日志里留下一屏 406 堆栈（{@code HttpMediaTypeNotAcceptableException}），
     * 把真正的故障淹掉。所以这里只回状态码、<b>不带任何响应体</b>。
     */
    @GetMapping("/mcp/ask/{token}")
    public ResponseEntity<Void> noServerStream(@PathVariable("token") String token,
                                              javax.servlet.http.HttpServletRequest request) {
        if (!isLoopback(request.getRemoteAddr())) {
            log.warn("拒绝非本机地址访问 MCP 端点：{}", request.getRemoteAddr());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        log.debug("MCP 客户端请求开「服务端 → 客户端」推送流（GET）：本服务没有服务端推送，按规范回 405");
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }

    @PostMapping(value = "/mcp/ask/{token}")
    public ResponseEntity<String> rpc(@PathVariable("token") String token,
                                      @RequestBody(required = false) String body,
                                      javax.servlet.http.HttpServletRequest request) {
        if (!isLoopback(request.getRemoteAddr())) {
            log.warn("拒绝非本机地址访问 MCP 端点：{}", request.getRemoteAddr());
            return json(HttpStatus.FORBIDDEN, error(null, -32000, "只接受本机请求"));
        }
        DshAskContext ctx = registry.find(token);
        if (ctx == null) {
            // 令牌过期或提问已结束：不解释、不区分，直接说没有。
            // 但这说明内核在"这次提问已经收尾"之后还在调工具，是"内核没停下来"的直接证据
            log.info("MCP 端点收到已失效令牌的请求（提问已结束或令牌已注销），来自 {}", request.getRemoteAddr());
            return json(HttpStatus.NOT_FOUND, error(null, -32000, "没有这个提问上下文"));
        }
        // 工具调用走的是 Tomcat 线程，不在分析线程上：从这里开始绑上这次提问的 askId，
        // 工具层（DshAskContext / ToolService）打的日志才能落到对应那次提问上
        AskId.bind(ctx.getAskId());
        try {
            return dispatch(body, request, ctx);
        } finally {
            AskId.clear();
        }
    }

    private ResponseEntity<String> dispatch(String body,
                                            javax.servlet.http.HttpServletRequest request, DshAskContext ctx) {
        if (body == null || body.trim().isEmpty()) {
            log.warn("MCP 端点收到空请求体（{}）", request.getRemoteAddr());
            return json(HttpStatus.BAD_REQUEST, error(null, -32700, "空请求体"));
        }

        JsonNode frame;
        try {
            frame = MAPPER.readTree(body);
        } catch (Exception e) {
            // 内核不该发出坏 JSON：这是协议层的问题，写清原文前 200 字便于定位
            log.warn("MCP 请求体不是合法 JSON：{}", abbreviate(body));
            return json(HttpStatus.OK, error(null, -32700, "解析 JSON 失败：" + e.getMessage()));
        }
        if (frame == null || !frame.isObject()) {
            return json(HttpStatus.OK, error(null, -32600, "不是合法的 JSON-RPC 帧"));
        }

        JsonNode id = frame.get("id");
        boolean isNotification = id == null || id.isNull();
        JsonNode methodNode = frame.get("method");
        if (methodNode == null || !methodNode.isTextual()) {
            return json(HttpStatus.OK, error(id, -32600, "缺少 method"));
        }
        String method = methodNode.asText();
        JsonNode params = frame.get("params");

        try {
            if (isNotification) {
                // 通知没有响应体：initialized 是握手收尾，cancelled 表示内核那边取消了某次调用
                if (!M_INITIALIZED.equals(method) && !M_CANCELLED.equals(method)) {
                    log.debug("收到不关心的 MCP 通知：{}", method);
                }
                return ResponseEntity.status(HttpStatus.ACCEPTED).build();
            }
            if (M_INITIALIZE.equals(method)) {
                return json(HttpStatus.OK, result(id, initializeResult(params)));
            }
            if (M_PING.equals(method)) {
                return json(HttpStatus.OK, result(id, MAPPER.createObjectNode()));
            }
            if (M_TOOLS_LIST.equals(method)) {
                return json(HttpStatus.OK, result(id, toolsListResult()));
            }
            if (M_TOOLS_CALL.equals(method)) {
                return json(HttpStatus.OK, result(id, toolsCallResult(ctx, params)));
            }
            return json(HttpStatus.OK, error(id, -32601, "不支持的方法：" + method));
        } catch (DshException e) {
            // 页面断了、工作副本被切走了：这一类是致命的，但仍然用合法的 MCP 错误回，
            // 免得内核把"协议坏了"和"这次分析结束了"混在一起
            log.info("MCP 工具调用中止：{}", e.getMessage());
            return json(HttpStatus.OK, error(id, -32001, e.getMessage()));
        } catch (RuntimeException e) {
            log.warn("处理 MCP 请求 {} 失败：{}", method, e.toString());
            return json(HttpStatus.OK, error(id, -32603, "服务端错误：" + e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ 方法与载荷

    private ObjectNode initializeResult(JsonNode params) {
        String requested = params == null ? null : text(params, "protocolVersion");
        String version = requested != null && KNOWN_PROTOCOL_VERSIONS.contains(requested)
                ? requested : FALLBACK_PROTOCOL_VERSION;
        ObjectNode out = MAPPER.createObjectNode();
        out.put("protocolVersion", version);
        ObjectNode caps = out.putObject("capabilities");
        ObjectNode tools = caps.putObject("tools");
        // 工具表是固定的 8 个，不会中途变
        tools.put("listChanged", false);
        ObjectNode info = out.putObject("serverInfo");
        info.put("name", "wms-analyzer");
        info.put("version", "1.0");
        return out;
    }

    private ObjectNode toolsListResult() {
        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode tools = out.putArray("tools");
        List<AiToolDef> defs = toolService.definitions();
        for (AiToolDef def : defs) {
            ObjectNode item = tools.addObject();
            item.put("name", def.getName());
            item.put("description", def.getDescription() == null ? "" : def.getDescription());
            JsonNode schema = null;
            if (def.getParameters() != null) {
                schema = MAPPER.valueToTree(def.getParameters());
            }
            if (schema == null || !schema.isObject()) {
                ObjectNode empty = MAPPER.createObjectNode();
                empty.put("type", "object");
                empty.putObject("properties");
                schema = empty;
            }
            item.set("inputSchema", schema);
        }
        return out;
    }

    private ObjectNode toolsCallResult(DshAskContext ctx, JsonNode params) {
        String name = params == null ? null : text(params, "name");
        if (name == null || name.isEmpty()) {
            return toolText("错误：没有指定工具名", true);
        }
        // 内核侧的工具名可能带 mcp 前缀（mcp__wms__read_file），这里按原名或末段匹配
        String resolved = resolveToolName(name);
        if (resolved == null) {
            // 内核侧工具表没挂上时，模型会自己编出工具名来调 —— 这条日志是那个故障的第一手证据
            // （见 DshAcpClient.httpMcpServer 的注释：mcpServers 条目形状不对会被静默丢掉）
            log.warn("内核请求了一个不存在的工具：{}（已按工具错误回给模型）", name);
            return toolText("错误：不存在名为 " + name + " 的工具", true);
        }
        JsonNode args = params.get("arguments");
        String argsJson = args == null || args.isNull() ? "{}" : args.toString();
        try {
            return toolText(ctx.execute(resolved, argsJson), false);
        } catch (DshException e) {
            // 到这一层说明这一轮已经没有意义了，让模型看到原因并收口
            return toolText(e.getMessage(), true);
        }
    }

    /** 把内核侧的工具名映射回 ToolService 认得的名字。 */
    private String resolveToolName(String raw) {
        List<AiToolDef> defs = toolService.definitions();
        for (AiToolDef def : defs) {
            if (def.getName().equals(raw)) {
                return raw;
            }
        }
        int cut = raw.lastIndexOf("__");
        if (cut > 0 && cut + 2 < raw.length()) {
            String tail = raw.substring(cut + 2);
            for (AiToolDef def : defs) {
                if (def.getName().equals(tail)) {
                    return tail;
                }
            }
        }
        return null;
    }

    private ObjectNode toolText(String text, boolean isError) {
        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode content = out.putArray("content");
        ObjectNode block = content.addObject();
        block.put("type", "text");
        block.put("text", text == null ? "" : text);
        out.put("isError", isError);
        return out;
    }

    // ------------------------------------------------------------------ 帧与工具

    private static ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id == null ? MAPPER.nullNode() : id);
        frame.set("result", result == null ? MAPPER.createObjectNode() : result);
        return frame;
    }

    private static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id == null ? MAPPER.nullNode() : id);
        ObjectNode err = frame.putObject("error");
        err.put("code", code);
        err.put("message", message == null ? "" : message);
        return frame;
    }

    private static ResponseEntity<String> json(HttpStatus status, JsonNode body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body == null ? "{}" : body.toString());
    }

    /**
     * 只认回环地址：内核只在本机跑，这个端点没有理由被别处访问。
     *
     * <p>包内可见是因为有两个"内核回调"的端点共用它 —— 本类与 {@code KernelAskController}
     * （内核反问用户）。这是它们共同的第一道门，两份实现迟早会走偏。
     */
    static boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null) {
            return false;
        }
        String a = remoteAddr.trim();
        if ("127.0.0.1".equals(a) || "::1".equals(a) || "0:0:0:0:0:0:0:1".equals(a)) {
            return true;
        }
        // 127.0.0.0/8 整段都算本机
        return a.startsWith("127.");
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    /** 日志里的请求原文摘要：压成一行并截断，坏 JSON 往往很长。 */
    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replace("\r", " ").replace("\n", " ");
        return one.length() <= 200 ? one : one.substring(0, 200) + "…";
    }
}
