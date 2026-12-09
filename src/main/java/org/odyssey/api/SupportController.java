package org.odyssey.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.AuthService;
import org.odyssey.service.SseHub;
import org.odyssey.service.SupportAgentService;
import org.odyssey.service.SupportAttachmentService;
import org.odyssey.service.SupportPrompts;
import org.odyssey.model.Environment;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.SupportAskStore;
import org.odyssey.store.TicketStore;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 智能支持接口（spec-smart-support-m1 Task 12）：会话按登录用户隔离（防泄露 404 照 QaController）。
 * - GET    /api/support/sessions                 会话列表（本人，kind=support）
 * - POST   /api/support/sessions                 新建会话
 * - DELETE /api/support/sessions/{id}            删除会话（级联删消息与附件目录）
 * - GET    /api/support/sessions/{id}/messages   会话消息（attachments 解析自 attachments_json；assistant 消息带 mark）
 * - POST   /api/support/sessions/{id}/ask        提问（AI 未配置提前拦截；user 消息先落库再交 agent 循环）
 * - GET    /api/support/asks/{askId}/events      提问事件 SSE 流（SseHub 断线回放）
 * - POST   /api/support/asks/{askId}/mark        标记问答结果（resolved/unresolved/not_issue 三档）
 */
@RestController
@RequestMapping("/api/support")
public class SupportController {

    /** mark 合法取值（三档） */
    private static final List<String> MARK_VALUES = Arrays.asList("resolved", "unresolved", "not_issue");

    /** /api/images 落盘图片名白名单（与 ImageController 同款，防路径穿越/任意文件读取） */
    private static final Pattern IMAGE_NAME_PATTERN =
            Pattern.compile("[0-9a-fA-F-]{36}\\.(jpg|jpeg|png|webp|gif)");

    /** 单次提问图片上限（防 token 爆炸），超出截断并在附件清单注明 */
    private static final int MAX_IMAGES_PER_ASK = 6;

    /** 图片扩展名 → Anthropic image 块 media_type（Java 8 无 Map.of，用静态表） */
    private static final Map<String, String> IMAGE_MEDIA_TYPES;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("png", "image/png");
        m.put("gif", "image/gif");
        m.put("webp", "image/webp");
        m.put("bmp", "image/bmp");
        m.put("svg", "image/svg+xml");
        m.put("ico", "image/x-icon");
        IMAGE_MEDIA_TYPES = m;
    }

    private final ChatStore chatStore;
    private final SupportAskStore askStore;
    private final SupportAttachmentService attachmentService;
    private final SupportAgentService agentService;
    private final SseHub sseHub;
    private final AiGatewayClient ai;
    private final SupportPrompts supportPrompts;
    private final EnvironmentStore environmentStore;
    private final TicketStore ticketStore;
    private final AuthService authService;
    private final OdysseyProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();

    public SupportController(ChatStore chatStore, SupportAskStore askStore,
                             SupportAttachmentService attachmentService,
                             SupportAgentService agentService, SseHub sseHub,
                             AiGatewayClient ai, SupportPrompts supportPrompts,
                             EnvironmentStore environmentStore, TicketStore ticketStore,
                             AuthService authService, OdysseyProperties properties) {
        this.chatStore = chatStore;
        this.askStore = askStore;
        this.attachmentService = attachmentService;
        this.agentService = agentService;
        this.sseHub = sseHub;
        this.ai = ai;
        this.supportPrompts = supportPrompts;
        this.environmentStore = environmentStore;
        this.ticketStore = ticketStore;
        this.authService = authService;
        this.properties = properties;
    }

    @GetMapping("/sessions")
    public Map<String, Object> listSessions(HttpServletRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", chatStore.listSessions(authService.currentUser(request), "support"));
        return result;
    }

    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody(required = false) Map<String, Object> body,
                                             HttpServletRequest request) {
        String user = authService.currentUser(request);
        String title = body == null || body.get("title") == null
                ? null : String.valueOf(body.get("title"));
        long id = chatStore.createSession(user, title == null || title.trim().isEmpty()
                ? null : title.trim(), "support");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        return result;
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> deleteSession(@PathVariable long id, HttpServletRequest request) {
        requireOwnSession(id, request);
        chatStore.deleteSession(id);
        // 附件目录删除尽力而为：失败（文件占用等）不影响会话删除结果
        try {
            attachmentService.deleteAll(id);
        } catch (Exception ignored) {
            // 清理失败不回滚会话删除
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    @GetMapping("/sessions/{id}/messages")
    public Map<String, Object> messages(@PathVariable long id, HttpServletRequest request) {
        requireOwnSession(id, request);
        // support_ask 与 assistant 消息按序一一对应；失败/空回答的 ask（agent 循环 update answer
        // 为空、不落 assistant 消息）必须过滤掉，否则其后所有标注整体前移错位
        List<Map<String, Object>> asks = new ArrayList<>();
        for (Map<String, Object> ask : askStore.bySession(id)) {
            Object answer = ask.get("answer");
            if (answer == null || String.valueOf(answer).trim().isEmpty()) {
                continue;
            }
            asks.add(ask);
        }
        int askIdx = 0;
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> m : chatStore.messages(id)) {
            Map<String, Object> out = new LinkedHashMap<>(m);
            out.remove("session_id");
            out.remove("attachments_json");
            out.put("attachments", parseAttachments(m.get("attachments_json")));
            if ("assistant".equals(String.valueOf(m.get("role")))) {
                // 标注按顺序对应；条数不齐时多余标注忽略，不报错
                String mark = null;
                if (askIdx < asks.size()) {
                    Object v = asks.get(askIdx).get("mark");
                    mark = v == null ? null : String.valueOf(v);
                }
                out.put("mark", mark);
                askIdx++;
            }
            messages.add(out);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("messages", messages);
        return result;
    }

    /**
     * 提问：AI 未配置提前拦截（不白落消息）；否则附件按 uuid 找回
     * （图片转 image 块、其余列进附件清单文本），user 消息先落库，再交 agent 循环异步执行。
     */
    @PostMapping("/sessions/{id}/ask")
    public Map<String, Object> ask(@PathVariable long id,
                                   @RequestBody Map<String, Object> body,
                                   HttpServletRequest request) throws IOException {
        String user = authService.currentUser(request);
        requireOwnSession(id, request);

        Map<String, Object> result = new LinkedHashMap<>();
        String question = body.get("question") == null ? "" : String.valueOf(body.get("question"));
        if (question.trim().isEmpty()) {
            result.put("answered", false);
            result.put("message", "提问内容不能为空");
            return result;
        }
        if (!ai.isConfigured()) {
            result.put("answered", false);
            result.put("need_ai_config", true);
            result.put("message", "系统还没有配置 AI：请联系管理员在「系统管理 → 全局配置」中填写 AI 配置（服务器专用 Key，全站共用）");
            return result;
        }

        // 附件找回：图片转 base64 image 块；office/文本/归档列进附件清单文本（AI 用 read_attachment 读）
        List<Map<String, Object>> imageBlocks = new ArrayList<>();
        List<Map<String, Object>> attachmentMetas = new ArrayList<>();
        List<String> attachmentNames = new ArrayList<>();
        StringBuilder manifest = new StringBuilder();
        Object ids = body.get("attachmentIds");
        if (ids instanceof List) {
            for (Object idObj : (List<?>) ids) {
                Map<String, Object> att = attachmentService.lookup(id, String.valueOf(idObj));
                attachmentMetas.add(att);
                attachmentNames.add(String.valueOf(att.get("name")));
                if (SupportAttachmentService.KIND_IMAGE.equals(att.get("kind"))) {
                    // 会话附件目录图片（未来若放开上传，优先于 /api/images 来源）
                    imageBlocks.add(imageBlock(id, att));
                } else {
                    appendManifest(manifest, att);
                }
            }
        }
        // /api/images 来源的截图（imageNames），追加在会话附件目录图片之后
        appendImageNames(body, imageBlocks, attachmentMetas, attachmentNames, manifest);

        // user 消息先落库：content_md = 提问文本 + 附件名清单；attachments_json = 附件元数据数组
        StringBuilder contentMd = new StringBuilder(question);
        if (!attachmentNames.isEmpty()) {
            contentMd.append('\n').append("[附件] ").append(String.join("、", attachmentNames));
        }
        String attachmentsJson = attachmentMetas.isEmpty()
                ? null : mapper.writeValueAsString(attachmentMetas);
        chatStore.insertMessage(id, "user", contentMd.toString(), null, attachmentsJson);

        // 系统提示词：按提问文本命中的客户环境/产品线组装排查套路
        String systemPrompt = supportPrompts.systemPrompt(
                extractCustomer(question), extractProducts(question));

        long askId = agentService.ask(user, authService.currentUserName(request),
                credential(request), id, question,
                imageBlocks.isEmpty() ? null : imageBlocks,
                manifest.length() == 0 ? null : manifest.toString(),
                systemPrompt);
        result.put("asked", true);
        result.put("askId", askId);
        return result;
    }

    /** 提问事件流：SseHub 回放 seq &gt; since 的缓冲事件并保持在线订阅 */
    @GetMapping(value = "/asks/{askId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable long askId,
                             @RequestParam(defaultValue = "0") long since,
                             HttpServletRequest request) {
        requireOwnAsk(askId, request);
        return sseHub.subscribe(String.valueOf(askId), since);
    }

    /** 标记问答结果：mark 三档枚举校验（非法 400）；他人提问 404 防泄露 */
    @PostMapping("/asks/{askId}/mark")
    public Map<String, Object> mark(@PathVariable long askId,
                                    @RequestBody Map<String, Object> body,
                                    HttpServletRequest request) {
        requireOwnAsk(askId, request);
        String mark = body.get("mark") == null ? "" : String.valueOf(body.get("mark"));
        if (!MARK_VALUES.contains(mark)) {
            throw new IllegalArgumentException("mark 取值非法（仅支持 resolved / unresolved / not_issue）");
        }
        askStore.mark(askId, mark);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("marked", true);
        return result;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 会话存在且属于当前用户，否则 404（不泄露他人会话的存在性） */
    private void requireOwnSession(long id, HttpServletRequest request) {
        Map<String, Object> session = chatStore.findSession(id);
        String user = authService.currentUser(request);
        if (session == null || !String.valueOf(session.get("created_by")).equals(user)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
    }

    /** 提问记录存在且属于当前用户，否则 404（不泄露他人提问的存在性） */
    private void requireOwnAsk(long askId, HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        String user = authService.currentUser(request);
        if (row == null || !String.valueOf(row.get("user")).equals(user)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
    }

    /** 当前请求登录用户的 Jenkins 凭据（jenkins 类工具专用） */
    private String credential(HttpServletRequest request) {
        AuthService.AuthSession session = authService.resolve(request);
        return session == null ? null : session.getCredential();
    }

    /** 图片附件 → Anthropic image 块：读原始文件 → base64，media_type 按扩展名 */
    private Map<String, Object> imageBlock(long sessionId, Map<String, Object> att) throws IOException {
        String name = String.valueOf(att.get("name"));
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String mediaType = IMAGE_MEDIA_TYPES.getOrDefault(ext, "application/octet-stream");
        String relPath = att.get("relPath") + "/" + name;
        byte[] bytes = attachmentService.readFile(sessionId, relPath);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("type", "base64");
        source.put("media_type", mediaType);
        source.put("data", Base64.getEncoder().encodeToString(bytes));
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "image");
        block.put("source", source);
        return block;
    }

    /**
     * /api/images 来源的截图处理（body.imageNames）：合法名读字节转 base64 image 块追加给 agent。
     * - 名字不符合 ImageController 落盘命名白名单的（含 ../ 等）直接忽略，不抛 500；
     * - 单次提问图片总数（含会话附件目录图片）超 {@link #MAX_IMAGES_PER_ASK} 截断并在清单注明；
     * - 文件读不到的跳过并在清单注明「图片 xxx 缺失」；
     * - 全部合法名记入 attachments_json（source=images），前端消息流可回显。
     */
    private void appendImageNames(Map<String, Object> body,
                                  List<Map<String, Object>> imageBlocks,
                                  List<Map<String, Object>> attachmentMetas,
                                  List<String> attachmentNames,
                                  StringBuilder manifest) {
        Object names = body.get("imageNames");
        if (!(names instanceof List)) {
            return;
        }
        List<String> truncated = new ArrayList<>();
        for (Object o : (List<?>) names) {
            String name = o == null ? "" : String.valueOf(o).trim();
            // 非法名直接忽略（防路径穿越/任意文件读取），不让提问失败
            if (name.isEmpty() || !IMAGE_NAME_PATTERN.matcher(name).matches()) {
                continue;
            }
            // 元数据与附件名清单：回显用（与是否真的送入 AI 无关）
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("name", name);
            meta.put("kind", SupportAttachmentService.KIND_IMAGE);
            meta.put("source", "images");
            attachmentMetas.add(meta);
            attachmentNames.add(name);

            if (imageBlocks.size() >= MAX_IMAGES_PER_ASK) {
                truncated.add(name);
                continue;
            }
            Path file = Paths.get(properties.getDataDir(), "data", "images", name);
            try {
                if (!Files.isRegularFile(file)) {
                    if (manifest.length() > 0) {
                        manifest.append('\n');
                    }
                    manifest.append("- 图片 ").append(name).append(" 缺失");
                    continue;
                }
                String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                String mediaType = IMAGE_MEDIA_TYPES.getOrDefault(ext, "image/png");
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("type", "base64");
                source.put("media_type", mediaType);
                source.put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "image");
                block.put("source", source);
                imageBlocks.add(block);
            } catch (IOException e) {
                // 读取失败同缺失处理，不阻断提问
                if (manifest.length() > 0) {
                    manifest.append('\n');
                }
                manifest.append("- 图片 ").append(name).append(" 缺失");
            }
        }
        if (!truncated.isEmpty()) {
            if (manifest.length() > 0) {
                manifest.append('\n');
            }
            manifest.append("- 图片超出 ").append(MAX_IMAGES_PER_ASK)
                    .append(" 张上限已截断：").append(String.join("、", truncated));
        }
    }

    /** 非图片附件的清单文本：列出可读文件相对路径，AI 用 read_attachment 工具读取 */
    private void appendManifest(StringBuilder manifest, Map<String, Object> att) {
        if (manifest.length() > 0) {
            manifest.append('\n');
        }
        manifest.append("- ").append(att.get("name"))
                .append("（").append(att.get("kind")).append("）可读文件：");
        Object files = att.get("files");
        if (files instanceof List && !((List<?>) files).isEmpty()) {
            for (Object f : (List<?>) files) {
                // archive/office 的派生产物路径（已带 {uuid} 前缀，与会话附件根相对路径一致）
                manifest.append('\n').append("  - ").append(att.get("relPath")).append('/').append(f);
            }
        } else {
            // 纯文本：原始文件本身即可读
            manifest.append('\n').append("  - ").append(att.get("relPath")).append('/').append(att.get("name"));
        }
    }

    /** 客户环境提取：环境名/别名出现在提问文本中（取首个命中，无命中返回 null） */
    private String extractCustomer(String question) {
        try {
            for (Environment env : environmentStore.list()) {
                if (env.getName() != null && !env.getName().trim().isEmpty()
                        && question.contains(env.getName())) {
                    return env.getName();
                }
                if (env.getAlias() != null) {
                    for (String alias : env.getAlias()) {
                        String key = alias == null ? null : alias.trim();
                        if (key != null && !key.isEmpty() && question.contains(key)) {
                            // 别名命中也返回环境主键名（SupportPrompts 客户段按 scope_key 精确匹配客户名）
                            return env.getName();
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            // 环境读取失败（UncheckedIOException 等）不影响提问主流程，只是少注入客户段套路
            return null;
        }
        return null;
    }

    /** 产品线提取：库中出现过的产品线名出现在提问文本中的全部命中 */
    private List<String> extractProducts(String question) {
        List<String> hits = new ArrayList<>();
        try {
            for (String product : ticketStore.listProductNames()) {
                if (product != null && !product.isEmpty() && question.contains(product)) {
                    hits.add(product);
                }
            }
        } catch (Exception e) {
            // 产品线查询失败不影响提问主流程
        }
        return hits;
    }

    /** attachments_json → 附件元数据对象列表（解析失败返回空列表） */
    private List<Map<String, Object>> parseAttachments(Object attachmentsJson) {
        if (attachmentsJson == null || String.valueOf(attachmentsJson).isEmpty()) {
            return new ArrayList<>();
        }
        try {
            return mapper.readValue(String.valueOf(attachmentsJson),
                    mapper.getTypeFactory().constructCollectionType(List.class, Map.class));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
