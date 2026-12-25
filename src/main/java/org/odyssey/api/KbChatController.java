package org.odyssey.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.odyssey.service.AuthService;
import org.odyssey.service.kb.KbChatService;
import org.odyssey.store.kb.KbConversationStore;
import org.odyssey.store.kb.KbDocumentStore;
import org.odyssey.store.kb.KbMessageStore;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库问答 REST 接口（AI 知识库 B2 Task 13）：会话 / 消息 / 反馈 / SSE 流式问答端点。
 * B2 期间登录即可访问（不登记权限点，权限收紧在 B4 统一做），响应字段 snake_case 与全站一致。
 *
 * <p>端点全景：
 * <ul>
 *   <li>POST /api/kb/chats                        新建会话 {scope_folder_id}（"ALL"=全部知识库，
 *       F-011；为空 400「请先选择知识库文件夹」EX-10——提问前必须先选定范围）→
 *       {conversation_id, title}（title 首轮提问后落「首条提问前 30 字符」）；</li>
 *   <li>GET  /api/kb/chats                        本人会话列表（Store 排序：置顶在前，
 *       未置顶按 last_ask_at 倒序）；</li>
 *   <li>GET  /api/kb/chats/{id}/messages          本人消息列表（citations 已解析为对象数组；
 *       会话不存在 404 / 非本人 403）；</li>
 *   <li>POST /api/kb/chats/{id}/ask               提问 → <b>SSE 流式响应</b>
 *       （Content-Type text/event-stream;charset=UTF-8）。校验全部在流建立前完成：
 *       会话不存在 404 / 非本人 403 / scope 为空 400「请先选择知识库文件夹」（EX-10，
 *       不产生任何模型调用）。事件序列：delta（{text:片段}，逐条）→ citations（引用数组）
 *       → done（{}）；流中途异常 → error（{message}）。usage_log 与消息落库在
 *       {@link KbChatService#chatStream} 内与流式并行完成；</li>
 *   <li>POST /api/kb/messages/{id}/feedback       答案反馈回写 {feedback, note?}
 *       （有用/无用/空=清空，其他值 400）；</li>
 *   <li>GET  /api/kb/documents/{id}/file          原始文件下载流（引用预览前置，B2 Task 14 用；
 *       PDF inline 内嵌预览（#page=N 页码定位）/其余 attachment，文件名按 RFC 5987 UTF-8 编码）。</li>
 * </ul>
 *
 * <p>SSE 实现口径：与「单请求同步流式」最贴合的做法是<b>直接写 HttpServletResponse + 逐事件
 * flush</b>（智能支持 SupportController 的 SseEmitter/SseHub 是「后台任务 + 订阅回放」模式，
 * 不适用于问答在同一请求内同步完成的场景）。事件 data 均为单行 JSON（Jackson 序列化
 * 转义换行），符合 SSE data 行不可含裸换行的约束。
 */
@RestController
@RequestMapping("/api/kb")
public class KbChatController {

    private static final Logger log = LoggerFactory.getLogger(KbChatController.class);

    /** 建会话 / 提问的入参兼容键（前端传 snake_case，兼容 camelCase） */
    private static final String KEY_SCOPE = "scope_folder_id";
    private static final String KEY_SCOPE_CAMEL = "scopeFolderId";
    private static final String KEY_QUESTION = "question";

    private final KbChatService chatService;
    private final KbConversationStore conversationStore;
    private final KbMessageStore messageStore;
    private final KbDocumentStore docStore;
    private final AuthService authService;
    /** 数据根目录（原始文件下载以此为基准解析 data/kb/{folderId}/{docId}/{fileName}） */
    private final Path dataDir;
    private final ObjectMapper mapper = new ObjectMapper();

    public KbChatController(KbChatService chatService,
                            KbConversationStore conversationStore,
                            KbMessageStore messageStore,
                            KbDocumentStore docStore,
                            AuthService authService,
                            OdysseyProperties properties) {
        this.chatService = chatService;
        this.conversationStore = conversationStore;
        this.messageStore = messageStore;
        this.docStore = docStore;
        this.authService = authService;
        this.dataDir = Paths.get(properties.getDataDir());
    }

    // ========== 会话 ==========

    /**
     * 新建会话：{scope_folder_id}（"ALL"=全部知识库，F-011）。归属人 = 当前登录人。
     * scope 为空 400「请先选择知识库文件夹」（EX-10：提问前必须先选定检索范围）。
     * 返回 {conversation_id, title}（title 首轮提问后由 ask 落库，此处为 null）。
     */
    @PostMapping("/chats")
    public Map<String, Object> createChat(@RequestBody(required = false) Map<String, Object> body,
                                          HttpServletRequest request) {
        String scope = str(firstOf(body, KEY_SCOPE, KEY_SCOPE_CAMEL)).trim();
        if (scope.isEmpty()) {
            throw new IllegalArgumentException("请先选择知识库文件夹");
        }
        String conversationId = conversationStore.create(authService.currentUser(request), scope);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("conversation_id", conversationId);
        result.put("title", null);
        return result;
    }

    /** 本人会话列表（snake_case；排序由 Store 负责：置顶在前 + last_ask_at 倒序） */
    @GetMapping("/chats")
    public List<Map<String, Object>> listChats(HttpServletRequest request) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> chat : conversationStore.listByOwner(authService.currentUser(request))) {
            result.add(toSnake(chat));
        }
        return result;
    }

    /**
     * 本人消息列表（citations 已由 Store 还原为对象数组；键名 toSnake 转换，
     * 含 message_id/feedback_note 等 PRD 5.4 字段）：会话不存在 404 / 非本人 403。
     */
    @GetMapping("/chats/{id}/messages")
    public List<Map<String, Object>> listMessages(@PathVariable String id,
                                                  HttpServletRequest request) {
        requireOwnConversation(id, request);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> message : messageStore.listByConversation(id)) {
            result.add(toSnake(message));
        }
        return result;
    }

    // ========== 问答（SSE 流式） ==========

    /**
     * 提问（SSE 流式）：校验（404/403/EX-10 空 scope/空问题）全部在流建立前完成——
     * SSE 一旦建立 HTTP 状态码已定（200），错误只能走 error 事件，故前置校验兜住所有
     * 可预期分支。流内：chatStream 的 onDelta 回调逐条转 delta 事件（与模型生成并行），
     * 返回后 citations + done 收尾；意外 RuntimeException 以 error 事件收尾（尽力而为）。
     * 首轮提问后落会话标题（首条提问前 30 字符，Store 的 deriveTitle 统一口径）。
     */
    @PostMapping("/chats/{id}/ask")
    public void ask(@PathVariable String id,
                    @RequestBody(required = false) Map<String, Object> body,
                    HttpServletRequest request,
                    HttpServletResponse response) throws IOException {
        String user = authService.currentUser(request);
        // ① 归属校验（SSE 建立前）：不存在 404，非本人 403
        Map<String, Object> conv = requireOwnConversation(id, request);
        // ② EX-10：未选知识库范围 400，不产生任何模型/检索调用
        String scope = str(conv.get("scopeFolderId")).trim();
        if (scope.isEmpty()) {
            throw new IllegalArgumentException("请先选择知识库文件夹");
        }
        String question = str(firstOf(body, KEY_QUESTION)).trim();
        if (question.isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }

        // ③ 建立 SSE 流（校验全部通过后才设置流式响应头）
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        response.flushBuffer();

        // 客户端断连标记：置位后后续 delta 直接丢弃、收尾事件也不再写——让 chatStream
        // 正常走完 usage_log 与消息落库。回抛 IOException 会使问答统计系统性少记
        //（refused 路径在 usage append 前炸出 / answered 路径 error 收尾二次写仍失败，
        // 模型与检索调用已发生但零统计，PRD 统计红线）
        boolean[] disconnected = {false};
        try {
            // ④ 流式问答：onDelta（正文增量，含拒答/错误固定文案）逐条转 delta 事件；
            //    usage_log 与消息落库在 chatStream 内与流式并行完成（Task 12 契约）
            KbChatService.ChatResult result = chatService.chatStream(
                    new KbChatService.ChatContext(user, id, scope, question),
                    delta -> {
                        if (disconnected[0]) {
                            return;
                        }
                        try {
                            writeSseEvent(response, "delta", json(Collections
                                    .singletonMap("text", delta == null ? "" : delta)));
                        } catch (IOException e) {
                            // 客户端断连：记一次日志 + 停止后续转发，不回抛——
                            // chatStream 必须正常走完落库（统计红线）
                            disconnected[0] = true;
                            log.warn("SSE delta 写入失败（客户端可能已断连），问答继续完成落库：conversation={}",
                                    id, e);
                        }
                    });
            // ⑤ 引用回填（拒答/错误为空数组）+ 正常收尾；断连后写响应已无意义，直接跳过
            if (!disconnected[0]) {
                try {
                    writeSseEvent(response, "citations", json(result.citations));
                    writeSseEvent(response, "done", "{}");
                } catch (IOException e) {
                    // 收尾事件写出失败与 delta 同口径：记日志结束响应，不影响已完成的落库
                    log.warn("SSE 收尾事件写入失败：conversation={}", id, e);
                }
            }
            // ⑥ 首轮提问落会话标题（仅当前标题为空才设，手动改名不被覆盖；断连也照常落）
            Object title = conv.get("title");
            if (title == null || String.valueOf(title).trim().isEmpty()) {
                conversationStore.setTitle(id, KbConversationStore.deriveTitle(question));
            }
        } catch (RuntimeException e) {
            // ⑦ 流内意外异常（校验竞态等）：HTTP 状态已定，尽力以 error 事件收尾
            log.warn("知识库问答流内异常，以 error 事件尽力收尾：conversation={}", id, e);
            writeSseEventQuietly(response, "error",
                    json(Collections.singletonMap("message", "问答失败，请稍后重试")));
        }
    }

    // ========== 反馈 ==========

    /**
     * 答案反馈回写（PRD F-013）：{feedback, note?}。feedback ∈ 有用/无用/空（null/空串
     * =清空反馈），其他值 400（Store 校验）；消息不存在 400（Store 抛 IAE）。
     * note 为「无用」时的补充文字反馈，一并回写。
     */
    @PostMapping("/messages/{id}/feedback")
    public Map<String, Object> feedback(@PathVariable long id,
                                        @RequestBody(required = false) Map<String, Object> body) {
        String feedback = str(firstOf(body, "feedback"));
        messageStore.setFeedback(id, feedback.isEmpty() ? null : feedback,
                str(firstOf(body, "note")));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message_id", id);
        result.put("feedback", feedback.isEmpty() ? null : feedback);
        return result;
    }

    // ========== 原始文件下载（引用预览前置，B2 Task 14 用） ==========

    /**
     * 原始文件下载流：data/kb/{folderId}/{docId}/{fileName}（上传落盘约定，见
     * KbParseTaskHandler / KnowledgeBaseController）。文档不存在或物理文件缺失 404；
     * Content-Type 按扩展名推断（未识别 application/octet-stream）。
     * Content-Disposition：PDF 用 <b>inline</b>（浏览器内嵌打开，前端 #page=N 片段定位
     * 才能生效，PRD AC-012-1 引用定位到页码）；docx/xlsx 等其它格式维持 attachment。
     * 文件名按 RFC 5987 UTF-8 编码（中文名不乱码）。
     */
    @GetMapping("/documents/{id}/file")
    public ResponseEntity<FileSystemResource> downloadFile(@PathVariable String id) {
        Map<String, Object> doc = docStore.get(id);
        if (doc == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文档不存在：" + id);
        }
        Path file = dataDir.resolve("kb")
                .resolve(str(doc.get("folderId")))
                .resolve(str(doc.get("docId")))
                .resolve(str(doc.get("fileName")));
        if (!Files.isRegularFile(file)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原始文件缺失：" + str(doc.get("fileName")));
        }
        String fileName = str(doc.get("fileName"));
        // RFC 5987：filename*=UTF-8''编码值（中文文件名兼容），filename 兜底同一编码值
        String encoded;
        try {
            encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name())
                    .replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            // JVM 必带 UTF-8，理论不可达
            throw new IllegalStateException("JVM 缺少 UTF-8 编码", e);
        }
        // PDF 内嵌预览（引用点击定位到页码，AC-012-1；大小写不敏感）；其余格式下载
        String dispositionType = fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")
                ? "inline" : "attachment";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaTypes.of(fileName));
        headers.add("Content-Disposition", dispositionType + "; filename=\"" + encoded + "\""
                + "; filename*=UTF-8''" + encoded);
        try {
            headers.setContentLength(Files.size(file));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("文件大小读取失败：" + fileName, e);
        }
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(file.toFile()));
    }

    // ========== 内部辅助 ==========

    /**
     * 会话存在且当前用户为归属人，返回会话行；不存在 404（防存在性泄露的口径取
     * SupportController 的 404），非本人 403（本端点登录即可访问，无需 404 防泄露）。
     */
    private Map<String, Object> requireOwnConversation(String conversationId, HttpServletRequest request) {
        Map<String, Object> conv = conversationStore.get(conversationId);
        if (conv == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        String user = authService.currentUser(request);
        if (!user.equals(String.valueOf(conv.get("ownerId")))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问他人会话");
        }
        return conv;
    }

    /** SSE 事件写入：event/data 两行 + 空行 + flush（data 为单行 JSON，无裸换行） */
    private static void writeSseEvent(HttpServletResponse response, String event, String data)
            throws IOException {
        response.getWriter().write("event: " + event + "\n");
        response.getWriter().write("data: " + data + "\n\n");
        response.getWriter().flush();
    }

    /** SSE 事件尽力写入（流内异常收尾用，失败不再抛出——连接已不可写） */
    private static void writeSseEventQuietly(HttpServletResponse response, String event, String data) {
        try {
            writeSseEvent(response, event, data);
        } catch (IOException ignored) {
            // 连接已断开，无法收尾，静默
        }
    }

    /** 对象 → 单行 JSON（序列化失败视为编程错误，直接抛 IllegalStateException） */
    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException("SSE 数据序列化 JSON 失败", e);
        }
    }

    /** 多候选键取值（snake_case 优先，camelCase 兼容）：无命中返回 null */
    private static Object firstOf(Map<String, Object> body, String... keys) {
        if (body == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (body.containsKey(key) && body.get(key) != null) {
                return body.get(key);
            }
        }
        return null;
    }

    /** Map 取值转字符串（null → 空串） */
    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** Store 的 camelCase Map → snake_case（响应字段名与全站一致，照 KnowledgeBaseController 口径） */
    private static Map<String, Object> toSnake(Map<String, Object> camel) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : camel.entrySet()) {
            result.put(snakeKey(e.getKey()), e.getValue());
        }
        return result;
    }

    /** camelCase → snake_case 键名转换 */
    private static String snakeKey(String key) {
        StringBuilder sb = new StringBuilder(key.length() + 4);
        for (char c : key.toCharArray()) {
            if (Character.isUpperCase(c)) {
                sb.append('_').append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 按文件扩展名推断 Content-Type 的静态表辅助（Java 8 无 Map.of，用分支实现） */
    private static final class MediaTypes {
        private MediaTypes() {
        }

        static MediaType of(String fileName) {
            String lower = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ROOT);
            int dot = lower.lastIndexOf('.');
            String ext = dot >= 0 ? lower.substring(dot + 1) : "";
            if (ext.equals("pdf")) {
                return MediaType.APPLICATION_PDF;
            }
            if (ext.equals("txt") || ext.equals("md") || ext.equals("csv")) {
                return MediaType.parseMediaType("text/plain;charset=UTF-8");
            }
            if (ext.equals("png")) {
                return MediaType.IMAGE_PNG;
            }
            if (ext.equals("jpg") || ext.equals("jpeg")) {
                return MediaType.IMAGE_JPEG;
            }
            if (ext.equals("docx")) {
                return MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
            }
            if (ext.equals("xlsx")) {
                return MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            }
            if (ext.equals("pptx")) {
                return MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation");
            }
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}
