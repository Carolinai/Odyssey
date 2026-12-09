package com.wms.analyzer.dsh;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 按换行分帧的 JSON-RPC 2.0 端点，跑在一条子进程的 stdin/stdout 上。
 *
 * <p>这就是 DeepSeek Harness 的线格式（{@code @deepseek-ai/dsh-sdk-protocol} 的 transport 与
 * {@code @agentclientprotocol/sdk} 的 ndJsonStream 都是它）：一行一条 JSON-RPC 消息，
 * 带 {@code id} 与 {@code method} 的是请求，只有 {@code id} 的是响应，只有 {@code method} 的是通知。
 *
 * <p>几个刻意的设计：
 * <ul>
 *   <li><b>读线程只负责拆帧</b>：通知转交给单独的分发线程串行处理（顺序必须保住，
 *       而处理通知时可能要往浏览器写 SSE，压在读线程上会挡住后续帧）。</li>
 *   <li><b>请求同步应答</b>：内核发来的请求只有"要不要允许这个工具调用"这一类，
 *       答案不依赖内核，就地回掉不会绕回来死锁。</li>
 *   <li>{@link #flushNotifications()} 是给"这一轮结束了"用的屏障：保证在此之前收到的通知都已经推完，
 *       否则会出现"最终答案已经落库、工具事件才姗姗来迟"的倒序。</li>
 * </ul>
 */
public class JsonRpcConnection {

    private static final Logger log = LoggerFactory.getLogger(JsonRpcConnection.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 内核主动推来的通知（有 {@code method} 没有 {@code id}）。 */
    public interface NotificationHandler {
        void onNotification(String method, JsonNode params);
    }

    /** 内核发来的请求，返回值即响应里的 {@code result}；抛异常会变成错误响应。 */
    public interface RequestHandler {
        JsonNode onRequest(String method, JsonNode params);
    }

    private final InputStream input;
    private final OutputStream output;
    private final String label;

    private final Map<String, Pending> pending = new ConcurrentHashMap<String, Pending>();
    private final AtomicLong seq = new AtomicLong();
    private final Object writeLock = new Object();

    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "dsh-notify");
            t.setDaemon(true);
            return t;
        }
    });

    private volatile NotificationHandler notificationHandler;
    private volatile RequestHandler requestHandler;
    private volatile Thread reader;
    private volatile boolean closed = false;
    /** 内核 stdout 关掉时记下的原因，用来把"进程死了"和"我们主动关的"区分开。 */
    private volatile String endReason;

    public JsonRpcConnection(InputStream input, OutputStream output, String label) {
        this.input = input;
        this.output = output;
        this.label = label;
    }

    public void setNotificationHandler(NotificationHandler handler) {
        this.notificationHandler = handler;
    }

    public void setRequestHandler(RequestHandler handler) {
        this.requestHandler = handler;
    }

    public boolean isClosed() {
        return closed;
    }

    /** 内核那一侧结束的原因；为 null 表示还没结束。 */
    public String getEndReason() {
        return endReason;
    }

    /** 起读线程。幂等。 */
    public void start() {
        if (reader != null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "dsh-read-" + label);
        t.setDaemon(true);
        reader = t;
        t.start();
    }

    // ------------------------------------------------------------------ 发送

    /** 发一条请求并等响应；超时或内核报错都抛 {@link DshException}。 */
    public JsonNode request(String method, ObjectNode params, long timeoutMs) {
        if (closed) {
            throw new DshException("内核连接已关闭（" + describeEnd() + "），无法发送 " + method);
        }
        String id = "req_" + seq.incrementAndGet();
        Pending p = new Pending();
        pending.put(id, p);
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.put("method", method);
        if (params != null) {
            frame.set("params", params);
        }
        try {
            writeLine(frame);
        } catch (RuntimeException e) {
            pending.remove(id);
            throw e;
        }
        synchronized (p.lock) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!p.done) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                try {
                    p.lock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        pending.remove(id);
        if (!p.done) {
            throw new DshException("等内核应答 " + method + " 超时（" + timeoutMs + " ms）"
                    + (closed ? "，且内核连接已断开（" + describeEnd() + "）" : ""));
        }
        if (p.error != null) {
            throw new DshException("内核拒绝了 " + method + "：" + p.error);
        }
        return p.result;
    }

    /** 发一条通知（不等应答）。 */
    public void notify(String method, ObjectNode params) {
        if (closed) {
            return;
        }
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("method", method);
        if (params != null) {
            frame.set("params", params);
        }
        try {
            writeLine(frame);
        } catch (RuntimeException e) {
            log.debug("发通知 {} 失败：{}", method, e.getMessage());
        }
    }

    /**
     * 等所有已排队的通知处理完。
     *
     * <p>用在"这一轮已经结束"的时刻：内核的 prompt 响应可能先于最后几条 {@code session/update} 到达，
     * 不排空的话，前端会看到答案已经收尾、工具事件还在往外冒。
     */
    public void flushNotifications(long timeoutMs) {
        if (closed) {
            return;
        }
        final Object done = new Object();
        final boolean[] fired = new boolean[1];
        try {
            dispatcher.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (done) {
                        fired[0] = true;
                        done.notifyAll();
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            return;
        }
        synchronized (done) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!fired[0]) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return;
                }
                try {
                    done.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    // ------------------------------------------------------------------ 关闭

    /** 停掉读线程与分发线程，并让所有在等的请求立刻失败。 */
    public void close(String reason) {
        if (closed) {
            return;
        }
        closed = true;
        if (endReason == null) {
            endReason = reason;
        }
        // 内核连接没了是"提问为什么失败"里最重的一类原因，必须在默认级别上留痕：
        // 带上原因（stdout 结束 / 读失败 / 被替换 / 服务关闭）和有多少请求正在等它
        int waiting = pending.size();
        if (waiting > 0) {
            log.warn("内核连接关闭（{}）：{} 个在等的请求会一起被判为失败", reason, waiting);
        } else {
            log.info("内核连接关闭（{}）", reason);
        }
        dispatcher.shutdownNow();
        failAllPending("内核连接已关闭（" + reason + "）");
    }

    private void failAllPending(String message) {
        for (Map.Entry<String, Pending> e : pending.entrySet()) {
            Pending p = e.getValue();
            synchronized (p.lock) {
                if (!p.done) {
                    p.error = message;
                    p.done = true;
                    p.lock.notifyAll();
                }
            }
        }
    }

    private String describeEnd() {
        return endReason == null ? "原因未知" : endReason;
    }

    // ------------------------------------------------------------------ 接收

    private void readLoop() {
        BufferedReader br = new BufferedReader(new InputStreamReader(input, UTF8));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                JsonNode frame;
                try {
                    frame = MAPPER.readTree(trimmed);
                } catch (Exception e) {
                    // 内核不该往 stdout 写非协议内容；写了一定是某个插件污染了通道，记下来别吞掉
                    log.warn("内核 stdout 上出现无法解析的行（已忽略）：{}", abbreviate(trimmed));
                    continue;
                }
                if (frame == null || !frame.isObject()) {
                    continue;
                }
                dispatch(frame);
            }
            endReason = "内核 stdout 已关闭";
        } catch (IOException e) {
            if (!closed) {
                endReason = "读内核 stdout 失败：" + e.getMessage();
                // 读失败（管道断了/内核被杀）与"正常读到结尾"要分开记，否则排查时分不清
                log.warn("读取内核 stdout 失败：{}", e.getMessage());
            }
        } finally {
            close(endReason == null ? "内核 stdout 已关闭" : endReason);
        }
    }

    private void dispatch(JsonNode frame) {
        JsonNode id = frame.get("id");
        JsonNode method = frame.get("method");
        boolean hasId = id != null && !id.isNull() && (id.isTextual() || id.isNumber());
        if (hasId && method != null && method.isTextual()) {
            handleIncomingRequest(id, method.asText(), frame.get("params"));
            return;
        }
        if (hasId) {
            handleIncomingResponse(id.asText(), frame);
            return;
        }
        if (method != null && method.isTextual()) {
            handleIncomingNotification(method.asText(), frame.get("params"));
        }
    }

    private void handleIncomingRequest(JsonNode id, String method, JsonNode params) {
        RequestHandler handler = this.requestHandler;
        if (handler == null) {
            writeError(id, -32601, "method not found: " + method);
            return;
        }
        try {
            JsonNode result = handler.onRequest(method, params);
            ObjectNode response = MAPPER.createObjectNode();
            response.put("jsonrpc", "2.0");
            response.set("id", id);
            response.set("result", result == null ? MAPPER.createObjectNode() : result);
            writeLine(response);
        } catch (Exception e) {
            writeError(id, -32603, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private void handleIncomingResponse(String id, JsonNode frame) {
        Pending p = pending.get(id);
        if (p == null) {
            // 已经超时或连接关闭后迟到的响应，正常现象
            return;
        }
        JsonNode error = frame.get("error");
        synchronized (p.lock) {
            if (error != null && error.isObject()) {
                StringBuilder sb = new StringBuilder();
                JsonNode msg = error.get("message");
                sb.append(msg == null ? "未知错误" : msg.asText());
                JsonNode code = error.get("code");
                if (code != null && code.isNumber()) {
                    sb.append("（code ").append(code.asInt()).append("）");
                }
                JsonNode data = error.get("data");
                if (data != null && !data.isNull()) {
                    sb.append(" ").append(abbreviate(data.toString()));
                }
                p.error = sb.toString();
            } else {
                p.result = frame.get("result");
            }
            p.done = true;
            p.lock.notifyAll();
        }
    }

    private void handleIncomingNotification(String method, JsonNode params) {
        final NotificationHandler handler = this.notificationHandler;
        if (handler == null) {
            return;
        }
        final JsonNode payload = params == null || params.isNull() ? MAPPER.createObjectNode() : params;
        try {
            dispatcher.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        handler.onNotification(method, payload);
                    } catch (Exception e) {
                        // 一条通知处理失败不该拖垮整条连接
                        log.warn("处理内核通知 {} 失败：{}", method, e.toString());
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            // 连接正在关闭，丢弃即可
        }
    }

    // ------------------------------------------------------------------ 底层

    private void writeError(JsonNode id, int code, String message) {
        ObjectNode response = MAPPER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message);
        writeLine(response);
    }

    private void writeLine(JsonNode frame) {
        byte[] bytes;
        try {
            bytes = (MAPPER.writeValueAsString(frame) + "\n").getBytes(UTF8);
        } catch (Exception e) {
            throw new DshException("序列化 JSON-RPC 帧失败：" + e.getMessage(), e);
        }
        synchronized (writeLock) {
            if (closed) {
                throw new DshException("内核连接已关闭，写不进去");
            }
            try {
                output.write(bytes);
                output.flush();
            } catch (IOException e) {
                throw new DshException("写内核 stdin 失败：" + e.getMessage(), e);
            }
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }

    /** 一个在等的请求。 */
    private static final class Pending {
        final Object lock = new Object();
        JsonNode result;
        String error;
        boolean done;
    }
}
