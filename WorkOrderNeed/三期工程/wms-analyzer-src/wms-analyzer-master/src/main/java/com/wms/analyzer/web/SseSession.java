package com.wms.analyzer.web;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.analyzer.util.AskId;

/**
 * SSE 推送封装。
 *
 * <p>{@link SseEmitter} 不是线程安全的，而分析线程可能同时收到正文增量与思考增量，
 * 因此这里所有发送都加锁串行化。
 *
 * <p>另外带一个心跳：模型思考阶段可能几十秒没有任何事件（上游排队时一个增量都没有），
 * 连接长时间静默会被中间的防火墙 / NAT / 反向代理按 idle 超时掐掉，表现就是"卡住不动然后失败"。
 *
 * <p><b>连接是怎么没的，这一层负责留下证据。</b>"页面连接已关闭，分析中止"这条失败记录
 * 全都源于这里的 {@link #isClosed()}，而它只可能因为两件事变成 true：往连接里写失败（浏览器
 * 关页面 / 刷新 / 网络中断 / 中间代理断流），或者服务端自己把这条流结束了（正常收尾、连接超时收口、
 * 线程池满拒绝）。这两类以前都只打 debug，出问题时什么都看不到 —— 现在第一类打 INFO、
 * 第二类打 WARN，并且把原因留在 {@link #getCloseReason()} 里，供收尾时一并记下。
 *
 * <p>断连那两行还带三样现场：<b>来源 IP:端口</b>（是哪台机器掉的）、<b>连接存活秒数</b>
 * （都集中在某个固定值就说明中间有东西在按空闲超时掐流）、<b>流量快照</b>
 * （{@link #traffic()}：静默期被掐，还是正推着数据被掐）。再加上页面自己用 sendBeacon 上报的
 * 那一条（见 {@code AskController.reportDisconnect}），"是网络还是人刷新/关页面"才分得开 ——
 * 服务端自己永远只看得到"写不进去了"。
 *
 * <p><b>连接断了不等于立刻中止。</b>断的是浏览器那一侧时，还给这次分析留一段宽限期
 * （{@code app.ai.disconnect-grace-seconds}，见 {@link #shouldAbortBecauseClosed()}）：
 * 宽限期内只是不再往这条连接写（{@link #send} 只进缓冲），模型与工具照常跑，
 * 跑完的答案照常落库 —— 网络抖一下、用户刷新一次，已经查了几分钟的这一轮不至于白跑。
 * 服务端自己收掉的流（正常收尾 / 兜底超时 / 线程池满）不在宽限之列，照旧立刻停。
 *
 * <p><b>断开之后还能回来接着看（续看）。</b>每次提问都留一份环形缓冲：推出去的每一条事件
 * 都带一个递增序号（{@code seq}）并留在缓冲里，页面断了之后改走短连接轮询
 * （{@code GET /api/ask/events?askId=…&since=…}，见 {@code AskController.pollAskEvents}），
 * 按序号把漏掉的那几条补齐 —— 答案接着往下长，断在"内核反问、等作答"时那张卡片也能重新出现。
 * 页面来续看时会刷新租约（{@link #notePoller()}），{@link #shouldAbortBecauseClosed()}
 * 认这个租约：**有人在看**（连接还在，或刚来续看过）就不按"页面断了"中止 ——
 * 这与"连接还在就不中止"是同一个口径，不是新语义。
 *
 * <p>这条路存在的理由：连接被中间设备 / 终端重置是网络层的事，平台改不了；
 * 但"一次重置就把几分钟的答案丢掉"是平台能避免的。判据、缓冲、序号都只在这一层，
 * 别在别处再各判一次。
 */
public class SseSession {

    private static final Logger log = LoggerFactory.getLogger(SseSession.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 心跳间隔：只往连接里写一个 SSE 注释，浏览器和前端解析器都会忽略它。 */
    private static final long PING_INTERVAL_MS = 15000L;

    /** 日志里异常描述的截断长度：Tomcat 的断连消息有时很长，别把日志行撑爆。 */
    private static final int REASON_MAX = 200;

    /** 续看缓冲最多留多少条事件（环形，超了丢最老的）。 */
    private static final int BUFFER_MAX_EVENTS = 2000;

    /** 续看缓冲最多占多少字符（另一个上限：内容事件很碎时先撞到的是它）。 */
    private static final int BUFFER_MAX_CHARS = 262144;

    /** 一次续看最多交回多少条（剩下的下一次接着取，别让一个响应无限大）。 */
    public static final int POLL_MAX_EVENTS = 500;

    /** 续看租约：多少秒内有页面来续看，就当"还有人在看"，不因断线中止（与"连接还在"同义）。 */
    private static final long POLL_LEASE_MS = 30000L;

    /** 共享的心跳线程（守护线程），避免每问一个都新建线程。 */
    private static final ScheduledExecutorService PINGER = Executors.newScheduledThreadPool(1, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "sse-ping");
            t.setDaemon(true);
            return t;
        }
    });

    private final SseEmitter emitter;
    /** 这次提问的关联 id：心跳线程是共享的，MDC 里没有，所以这里自己存一份。 */
    private final String askId;
    /** 这条连接是谁的（IP:端口）：断连时要能和"哪台机器"对上号，日志里必须有它。 */
    private final String client;
    /** 页面断了之后还给这次分析留多少秒把答案跑完（0 = 不宽限，负数 = 跑到本轮预算用完）。 */
    private final int graceSeconds;
    /** 这次提问是哪个账号发起的：续看端点只认本人那一次（见 {@code AskController.pollAskEvents}）。 */
    private final Long ownerUserId;
    private final long startedAt = System.currentTimeMillis();
    private final Object lock = new Object();
    private volatile boolean closed = false;
    /** 连接是怎么被判成关掉的（人看的描述）；还开着时为 null。 */
    private volatile String closeReason;
    /** 关掉的是"浏览器那一侧"（写连接失败）还是服务端自己收的流；只有前者享受宽限期。 */
    private volatile boolean droppedByClient;
    /** 判成"连接没了"的时刻：宽限期从这里算起。 */
    private volatile long closedAt;
    /** 用户主动点了「停止」：不再调用工具，用已经拿到的证据收口作答。 */
    private volatile boolean stopRequested = false;
    /** 这次提问是不是已经收尾了（{@link #complete} 调过）：收尾之后不再进缓冲、也不用再停。 */
    private volatile boolean finished = false;
    /** 收尾时刻：已结束的提问靠它决定续看缓冲再留多久。 */
    private volatile long finishedAt;
    /** 页面最后一次来续看的时刻（0 = 从来没续看过）：续看租约靠它。 */
    private volatile long lastPollAt;
    /** 这次断线之后"页面回来续看"记过日志没有（再断一次会重新记）。 */
    private volatile boolean reattachLogged;
    private final ScheduledFuture<?> pingTask;
    // 下面这些只在持锁时读写（send / ping / markClosed / eventsSince 都在锁里）
    /** 已成功推送的普通事件数（心跳不算）：能看出"刚连上就断"还是"推了几百条才断"。 */
    private int sentEvents;
    /** 已成功推送的心跳数。 */
    private int sentPings;
    /** 最后一条普通事件的推送时刻；还没推过事件时为 0。 */
    private long lastEventAt;
    /** 已发出的事件总数（= 最新那条的序号）：页面续看时把它当游标（since）。 */
    private long seq;
    /** 续看缓冲：推出去的每一条都在这里留一份，断了之后页面按序号补取。 */
    private final ArrayDeque<Event> buffered = new ArrayDeque<Event>();
    /** 缓冲里现在大概占多少字符。 */
    private int bufferedChars;

    public SseSession(SseEmitter emitter, String askId, String client, int graceSeconds, Long ownerUserId) {
        this.emitter = emitter;
        this.askId = askId == null ? "" : askId;
        this.client = client == null || client.isEmpty() ? "未知" : client;
        this.graceSeconds = graceSeconds;
        this.ownerUserId = ownerUserId;
        this.pingTask = PINGER.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                ping();
            }
        }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /** 续看缓冲里的一条事件：序号 + 类型 + 载荷（与当初推给页面的那份完全一样）。 */
    private static final class Event {
        final long seq;
        final String type;
        final Object data;

        Event(long seq, String type, Object data) {
            this.seq = seq;
            this.type = type;
            this.data = data;
        }
    }

    /** 发起这次提问的账号；页面续看时用它做归属校验。 */
    public Long getOwnerUserId() {
        return ownerUserId;
    }

    /** 这次提问是不是这个账号发起的（别人的提问一律不给续看）。 */
    public boolean ownedBy(Long userId) {
        return ownerUserId != null && ownerUserId.equals(userId);
    }

    /** 这次提问收尾了没有（收尾之后续看只会拿到已经留下的事件，不会再有新的）。 */
    public boolean isFinished() {
        return finished;
    }

    /** 收尾时刻（没结束时为 0）。 */
    public long getFinishedAt() {
        return finishedAt;
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * 这次分析是否**现在就该**按"页面已经断了"中止。
     *
     * <p>连接断了不等于立刻中止：断的是浏览器那一侧时，还给这次分析留一段宽限期
     * （{@code app.ai.disconnect-grace-seconds}）把答案跑完 —— 宽限期内只是不再往连接里写，
     * 模型与工具照常，跑完的答案照常落库，用户重新打开会话就能看到。
     *
     * <p>服务端自己收掉的流（正常收尾 / 兜底超时 / 线程池满，以及"结束之后还在推"这类内部时序问题）
     * 不宽限：那些情况下这条流本来就已经不该再跑了，照旧立刻停。
     *
     * <p>调用点只有两处 —— 工具准入 {@code DshAskContext.admission()} 与看门线程
     * {@code DshAgentEngine.Watcher.loop()}；两处都走这一个方法，判据才不会分叉。
     */
    public boolean shouldAbortBecauseClosed() {
        if (!closed) {
            return false;
        }
        if (!droppedByClient) {
            return true;
        }
        if (graceSeconds < 0) {
            // 配成负数 = 断线也不中止：跑到本轮预算用完为止（到点仍按"暂停 + 继续查"收口）
            return false;
        }
        if (System.currentTimeMillis() - lastPollAt < POLL_LEASE_MS) {
            // 连接断了，但页面马上又回来续看了（前端在轮询）：这和"连接还在"是同一件事 ——
            // 还有人在看，就别中止。页面真走了租约自然会过期，下面的宽限期照旧生效
            return false;
        }
        return System.currentTimeMillis() - closedAt >= graceSeconds * 1000L;
    }

    /**
     * 页面来续看了一次：刷新租约（{@link #shouldAbortBecauseClosed()} 认它），
     * 并回报"这是不是断线之后第一次回来"—— 是的话调用方记一行 INFO，那行就是"这次提问被救回来了"的证据。
     *
     * <p>续看本身不改任何状态：不上库、不碰收尾、不推进模型，只是把已经推过的事件再交一遍。
     */
    public boolean notePoller() {
        lastPollAt = System.currentTimeMillis();
        if (closed && !reattachLogged) {
            reattachLogged = true;
            return true;
        }
        return false;
    }

    /**
     * 把序号大于 {@code since} 的事件按顺序交出来（最多 {@code max} 条）。
     *
     * <p>返回值三个字段各说各的事，别混用：{@code events} 是事件数组（每条 {@code {seq,type,data}}，
     * 与推给页面的那份一样）；{@code truncated=true} 表示**真丢了一段**（要的那几条已经被缓冲淘汰，
     * 页面据此提示中间有断档，而不是假装答案完整）；{@code more=true} 表示这次没取完（还有更新的没给，
     * 页面立刻再来一次即可，不算丢）。
     */
    public Map<String, Object> eventsSince(long since, int max) {
        synchronized (lock) {
            List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
            long first = buffered.isEmpty() ? seq + 1 : buffered.peekFirst().seq;
            // since 之后、缓冲最早那条之前的事件已经被淘汰：那一段是真丢了
            boolean truncated = since + 1 < first;
            boolean more = false;
            for (Event e : buffered) {
                if (e.seq <= since) {
                    continue;
                }
                if (out.size() >= max) {
                    more = true;
                    break;
                }
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("seq", e.seq);
                m.put("type", e.type);
                m.put("data", e.data);
                out.add(m);
            }
            Map<String, Object> r = new LinkedHashMap<String, Object>();
            r.put("events", out);
            r.put("truncated", truncated);
            r.put("more", more);
            r.put("lastSeq", seq);
            return r;
        }
    }

    /** 这次提问的页面是不是已经断了（宽限期里也返回 true：连接确实没了，只是还没中止）。 */
    public boolean wasDroppedByClient() {
        return closed && droppedByClient;
    }

    /** 这次提问的关联 id，日志里与 MDC 里的值是同一个（见 {@link AskId}）。 */
    public String getAskId() {
        return askId;
    }

    /**
     * 连接被判成关闭的原因；还开着返回 null。
     *
     * <p>排查用：收尾时把这句话记进日志，就能区分"浏览器真的断开了"（写失败）
     * 与"服务端自己结束的"（正常收尾 / 超时收口 / 线程池满）—— 两者都会让这次分析中止，
     * 但责任方完全不同。
     */
    public String getCloseReason() {
        return closeReason;
    }

    public boolean isStopRequested() {
        return stopRequested;
    }

    /**
     * 请求停止本次分析。返回 false 表示这次分析已经结束（不用再停了）。
     *
     * <p>停止在"轮与轮之间"生效：正在跑的那一轮模型调用不会被打断，
     * 所以点了停止后最多还要等一轮的时间才会开始收口。
     *
     * <p>判据是 {@link #isFinished()}（这次提问真的结束了），**不是** {@code closed}：
     * 页面断线之后这一轮还可能在跑（宽限期里、或页面正在续看），那时用户仍然该能把它停掉。
     */
    public boolean requestStop() {
        if (finished) {
            return false;
        }
        stopRequested = true;
        return true;
    }

    /** 关掉心跳（连接已结束或已断开，再定时就没意义了）。 */
    private void stopPing() {
        if (pingTask != null) {
            pingTask.cancel(false);
        }
    }

    /**
     * 记下"连接没了"以及原因；只能在持锁时调用。第一个原因胜出（后面的都是它的后果）。
     *
     * @param clientDrop 是不是"浏览器那一侧走了"（往连接里写失败）。<b>只有这一种</b>享受宽限期；
     *                   服务端自己收掉的流与"结束之后还在推"这类内部时序问题都照旧立刻中止。
     */
    private void markClosed(String reason, boolean clientDrop) {
        closed = true;
        if (closeReason == null) {
            closeReason = reason;
            // 第一个原因才是真原因，宽限期的起算点也跟着它定：后面的原因都只是它的后果
            droppedByClient = clientDrop;
            closedAt = System.currentTimeMillis();
            // 断线那两行日志里要说清楚"这条流现在还能不能被救回来"，所以每次断都重置一次
            reattachLogged = false;
        }
        stopPing();
    }

    /** 记下"这次提问收尾了"：之后不再进缓冲，已结束的提问只留一份缓冲给页面补取。 */
    private void markFinished() {
        if (!finished) {
            finished = true;
            finishedAt = System.currentTimeMillis();
        }
    }

    /** 异常 → 一行可读的原因（类名 + 消息，截断）。 */
    private static String describe(Throwable e) {
        if (e == null) {
            return "未知原因";
        }
        String msg = e.getMessage();
        String s = msg == null || msg.isEmpty() ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + msg;
        return s.length() <= REASON_MAX ? s : s.substring(0, REASON_MAX) + "…";
    }

    /** 这条连接活了多久（秒）。断连类问题第一个要看的就是它：若都集中在某个固定值，就是中间有东西在按空闲超时掐流。 */
    private long aliveSeconds() {
        return (System.currentTimeMillis() - startedAt) / 1000L;
    }

    /**
     * 断连那一刻的流量快照（只能在持锁时调）。
     *
     * <p>用来分清两种断法：<b>刚连上、一条事件都还没推就被掐</b>（更像链路/中间设备的问题），
     * 与<b>已经推了很多条、断前才静默了几秒</b>（那就不像是"空闲被超时掐掉"）。
     */
    private String traffic() {
        if (sentEvents == 0) {
            return "还没推过任何事件（只发过 " + sentPings + " 次心跳）";
        }
        long ago = Math.max(0L, (System.currentTimeMillis() - lastEventAt) / 1000L);
        return "已推送 " + sentEvents + " 条事件（最后一条 " + ago + " 秒前）、心跳 " + sentPings + " 次";
    }

    /** 连接断了之后会发生什么。写进断连那一行，省得排查的人还要去翻配置才知道有没有宽限。 */
    private String afterDrop() {
        if (graceSeconds == 0) {
            return "本次分析随即中止（没开宽限，页面也来不及续看）";
        }
        if (graceSeconds < 0) {
            return "本次分析不再有实时输出，但会跑到本轮预算用完，答案照常落库；页面回来续看还能接着收";
        }
        return "本次分析不再有实时输出，宽限 " + graceSeconds + " 秒把答案跑完（跑不完才中止）；"
                + "页面回来续看（GET /api/ask/events）期间不中止";
    }

    private void ping() {
        if (closed) {
            stopPing();
            return;
        }
        // 心跳线程是全局共享的，日志格式里的 askId 取自 MDC，所以这里临时绑一下
        AskId.bind(askId);
        try {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                    sentPings++;
                } catch (Exception e) {
                    // 连接断了才会走到这里，这是"浏览器那边已经不在了"的第一手证据：
                    // 必须留在默认级别上（以前是 debug，等于出问题时没有证据）
                    markClosed("心跳写失败（" + describe(e) + "）", true);
                    log.info("SSE 心跳写失败，判定浏览器连接已断开（{}）（来源 {}、连接存活 {} 秒、{}）；{}",
                            describe(e), client, aliveSeconds(), traffic(), afterDrop());
                }
            }
        } finally {
            AskId.clear();
        }
    }

    public void status(String message) {
        send("status", single("message", message));
    }

    public void content(String delta) {
        send("content", single("text", delta));
    }

    public void reasoning(String delta) {
        send("reasoning", single("text", delta));
    }

    /**
     * 丢弃本轮已推送的正文。
     *
     * <p>正常路径下用不到：工具调用标记在 {@code AnalysisService} 的流式监听器里就被拦住了，
     * 不会推给前端。这是留给"已经推出去、又要撤回"的兜底能力。
     */
    public void discard() {
        send("discard", new LinkedHashMap<String, Object>());
    }

    /**
     * 推送一次工具调用。
     *
     * @param preview 只放**不含内容**的摘要（例如"返回 812 字符"）。工具读到的文件原文绝不能出现在这里：
     *                事件是推到浏览器的，任何人打开 DevTools 就能看到，等于绕开模型直接抄代码。
     */
    public void tool(String name, String describe, int round, long elapsedMs, String preview) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("describe", describe);
        m.put("round", round);
        m.put("elapsedMs", elapsedMs);
        m.put("preview", preview);
        send("tool", m);
    }

    public void error(String message) {
        send("error", single("message", message));
    }

    /**
     * 推送一次"内核在反问用户"（第 8 个事件，见 docs/adr/0007-ask-user-over-acp.md）。
     *
     * <p>载荷是 {@code {id, questions:[{id, question, header?, options?, multiSelect}]}}。
     * 其中 {@code id} 是**取件号**：页面作答时把它原样带回 {@code POST /api/ask/answer} ——
     * 页面既不需要知道内核会话号，也拿不到 MCP 的那个一次性令牌。
     *
     * <p>与其余事件一样，这里只承载"给用户看的"内容（问题与选项），不夹带任何工具结果原文。
     */
    public void question(Map<String, Object> data) {
        send("question", data);
    }

    public void done(Map<String, Object> data) {
        send("done", data);
    }

    public void send(String type, Object data) {
        synchronized (lock) {
            if (finished) {
                // 这次提问已经收尾：不会再有新的东西可看（缓冲也不再增长）。
                // 收尾之后还推过来的调用属于内部时序问题，与以前一样丢掉
                return;
            }
            long mySeq = buffer(type, data);
            if (closed) {
                // 浏览器那一侧已经断了：这一条只进缓冲，等页面回来续看时补给它 ——
                // 断线期间推出去的（包括最后那条 done）不能丢，否则续看回去还是一个半截答案
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(type)
                        .data(MAPPER.writeValueAsString(payload(type, data, mySeq))));
                sentEvents++;
                lastEventAt = System.currentTimeMillis();
            } catch (IOException e) {
                // 浏览器关掉页面 / 刷新 / 网络中断会走到这里，属于正常情况；
                // 但它是"这次提问为什么失败"的关键证据，所以要留在默认级别上
                markClosed("推送 " + type + " 时连接已断（" + describe(e) + "）", true);
                log.info("SSE 连接已断开（推送 {} 失败：{}）（来源 {}、连接存活 {} 秒、{}）；{}",
                        type, describe(e), client, aliveSeconds(), traffic(), afterDrop());
            } catch (IllegalStateException e) {
                // 服务端自己已经结束过这条流。与"浏览器断开"完全是两回事，单独 warn：
                // 出现它说明有人在流结束之后还在推，属于内部时序问题，值得看一眼
                markClosed("服务端已结束这条流（" + describe(e) + "）", false);
                log.warn("SSE 已由服务端结束，之后的推送会被丢弃（{}）", describe(e));
            } catch (Exception e) {
                // 写失败但不是 IOException：原因不明，按"服务端侧问题"处理（不宽限），
                // 免得一个正常的宽限期把这种"每条都推不出去"的毛病拖成跑满预算
                markClosed("推送失败（" + describe(e) + "）", false);
                log.warn("SSE 推送失败: {}", describe(e));
            }
        }
    }

    /** 组一个事件载荷：{@code {type,data,seq}}。{@code seq} 是续看用的游标（页面按它报 since）。 */
    private static Map<String, Object> payload(String type, Object data, long seq) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("type", type);
        payload.put("data", data);
        payload.put("seq", seq);
        return payload;
    }

    /**
     * 把一条事件放进续看缓冲，返回它的序号（只能在持锁时调用）。
     *
     * <p>环形：超过条数或字符上限就从最老的开始丢 —— 丢掉的后果只是"页面回来后中间少一段"，
     * 会被 {@link #eventsSince} 标成 truncated 说清楚，不会假装完整。
     */
    private long buffer(String type, Object data) {
        long mySeq = ++seq;
        buffered.addLast(new Event(mySeq, type, data));
        bufferedChars += weight(type, data);
        while (!buffered.isEmpty()
                && (buffered.size() > BUFFER_MAX_EVENTS
                    || (bufferedChars > BUFFER_MAX_CHARS && buffered.size() > 1))) {
            Event dropped = buffered.pollFirst();
            bufferedChars -= weight(dropped.type, dropped.data);
        }
        return mySeq;
    }

    /** 一条事件大概占多少字符：只用来给缓冲设上限，不求精确。 */
    private static int weight(String type, Object data) {
        int n = (type == null ? 0 : type.length()) + 32;
        if (data instanceof String) {
            n += ((String) data).length();
        } else if (data != null) {
            n += String.valueOf(data).length();
        }
        return n;
    }

    /**
     * 结束这条流。
     *
     * @param reason 收尾原因，只进日志与 {@link #getCloseReason()}，不改变任何行为。
     *               三种收尾（分析正常结束 / 连接兜底超时 / 线程池满拒绝）用不同的话说清楚，
     *               否则收尾时只能看到一句"连接已关闭"，分不清是浏览器走了还是服务端自己收的。
     */
    public void complete(String reason) {
        if (closed) {
            // 已经因为断连或超时关过了：第一个原因才是真原因，这里不再覆盖。
            // 但"这次提问结束了"要记下来 —— 续看端点靠它回"还在跑 / 已结束"
            stopPing();
            markFinished();
            return;
        }
        synchronized (lock) {
            closed = true;
            closeReason = reason;
            closedAt = System.currentTimeMillis();
            markFinished();
            stopPing();
            try {
                emitter.complete();
            } catch (Exception ignore) {
                // ignore
            }
        }
        log.debug("SSE 收尾：{}（连接存活 {} ms）", reason, System.currentTimeMillis() - startedAt);
    }

    public void complete() {
        complete("分析结束");
    }

    private static Map<String, Object> single(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put(key, value);
        return m;
    }
}
