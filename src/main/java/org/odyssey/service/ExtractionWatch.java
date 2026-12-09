package org.odyssey.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 防套取监控（spec-smart-support-m1，Q22=B：只告警不拦截）：
 * 10 分钟滑动窗口内按用户统计——
 * - 单次提问工具调用 &gt;{@link #TOOL_CALL_ALERT_THRESHOLD} 次；
 * - 10 分钟提问 &ge;{@link #ASK_ALERT_THRESHOLD} 次；
 * 触阈值时返回告警描述文本（由 agent 循环追加进 support_ask.note 与审计 description），否则返回 null。
 */
@Component
public class ExtractionWatch {

    private static final Logger log = LoggerFactory.getLogger(ExtractionWatch.class);

    /** 滑动窗口 10 分钟 */
    static final long WINDOW_MS = 10 * 60 * 1000L;
    /** 窗口内提问次数告警阈值（&ge; 触发） */
    static final int ASK_ALERT_THRESHOLD = 20;
    /** 单次提问工具调用告警阈值（&gt; 触发） */
    static final int TOOL_CALL_ALERT_THRESHOLD = 40;

    /** 单个用户的窗口状态：提问时刻队列 + 本次提问的工具调用计数 */
    private static class Rec {
        final Deque<Long> askTimes = new ArrayDeque<>();
        int toolCalls;
    }

    private final Map<String, Rec> byUser = new ConcurrentHashMap<>();

    /**
     * 记录一次提问（同时清零该用户单次提问的工具调用计数）。
     * 10 分钟窗口内提问次数达到阈值时返回告警描述，否则返回 null。
     */
    public String recordAsk(String user) {
        Rec rec = rec(user);
        synchronized (rec) {
            prune(rec);
            rec.toolCalls = 0;
            rec.askTimes.addLast(System.currentTimeMillis());
            if (rec.askTimes.size() >= ASK_ALERT_THRESHOLD) {
                String alert = "防套取告警：用户 " + user + " 10 分钟内提问达 "
                        + rec.askTimes.size() + " 次";
                log.warn(alert);
                return alert;
            }
            return null;
        }
    }

    /** 工具调用告警的前缀（同类告警识别用，调用方按此前缀去重合并为一条计数式记录） */
    public static final String TOOL_CALL_ALERT_PREFIX = "防套取告警：单次提问工具调用";

    /**
     * 记录一次工具调用。本次提问的工具调用数超过阈值时返回告警描述（只告警不拦截），否则返回 null。
     * 告警为计数式文本（含触发时的调用次数）；同一 ask 内会多次触发，
     * 调用方按 {@link #TOOL_CALL_ALERT_PREFIX} 去重合并，note 只保留最新一条。
     */
    public String recordToolCall(String user) {
        Rec rec = rec(user);
        synchronized (rec) {
            prune(rec);
            rec.toolCalls++;
            if (rec.toolCalls > TOOL_CALL_ALERT_THRESHOLD) {
                String alert = "防套取告警：单次提问工具调用超过阈值 " + TOOL_CALL_ALERT_THRESHOLD
                        + " 次（本次提问共调用 " + rec.toolCalls + " 次）";
                log.warn(alert);
                return alert;
            }
            return null;
        }
    }

    private Rec rec(String user) {
        return byUser.computeIfAbsent(user == null ? "" : user, k -> new Rec());
    }

    /** 清理 10 分钟窗口外的提问时刻（须持有 rec 锁） */
    private static void prune(Rec rec) {
        long threshold = System.currentTimeMillis() - WINDOW_MS;
        while (!rec.askTimes.isEmpty() && rec.askTimes.peekFirst() < threshold) {
            rec.askTimes.removeFirst();
        }
    }
}
