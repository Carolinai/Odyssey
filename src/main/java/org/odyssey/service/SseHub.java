package org.odyssey.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SSE 事件中心（spec-smart-support-m1）：按 askId 隔离的事件广播与断线回放。
 *
 * - publish：事件带全局递增 seq（每 askId 独立），推给该 askId 的所有在线订阅者，
 *   并写入环形缓冲（每 askId 上限 {@link #MAX_BUFFER_EVENTS} 条，超出丢最旧）；
 *   M2 新增事件类型（复用同一 publish 通道，无结构变化）：question（反问卡片内容）、
 *   question_answered（用户作答，前端收起卡片）；
 * - subscribe：从缓冲回放 seq &gt; sinceSeq 的事件（断线重连不丢事件），再注册为在线订阅者；
 * - 缓冲超 2 小时（无在线订阅者）惰性清理。
 *
 * 并发与阻塞控制：
 * - per-bus 锁内只做 seq 分配、入缓冲与订阅者快照，网络 I/O（send）一律在锁外——
 *   慢客户端的 send 阻塞不会拖住该 askId 的其他 publish/subscribe；
 * - emitter 用有限超时（{@link #EMITTER_TIMEOUT_MS}），超时/发送失败/onError 时从订阅
 *   集合移除并 complete，防止死连接泄漏。
 */
@Service
public class SseHub {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);

    /** 每 askId 环形缓冲上限 */
    static final int MAX_BUFFER_EVENTS = 1000;
    /** 缓冲保留时长 */
    static final long BUFFER_TTL_MS = 2 * 60 * 60 * 1000L;
    /** emitter 连接超时（有限值，防慢客户端/死连接挂死资源） */
    static final long EMITTER_TIMEOUT_MS = 30 * 60 * 1000L;

    /** 单个 askId 的事件总线：seq、环形缓冲、在线订阅者 */
    private static class Bus {
        final AtomicLong seq = new AtomicLong(0);
        final ArrayDeque<Map<String, Object>> buffer = new ArrayDeque<>();
        final List<SseEmitter> emitters = new ArrayList<>();
        volatile long lastActiveAt = System.currentTimeMillis();
    }

    private final Map<String, Bus> buses = new ConcurrentHashMap<>();

    /**
     * 发布一条事件 {seq, type, data}：入缓冲并推给该 askId 的全部在线订阅者。
     * 锁内只做 seq 分配/入缓冲/快照，发送在锁外；单个订阅者发送失败不影响其他订阅者。
     */
    public void publish(String askId, String type, Object data) {
        Bus bus = bus(askId);
        Map<String, Object> event = new LinkedHashMap<>();
        List<SseEmitter> targets;
        synchronized (bus) {
            event.put("seq", bus.seq.incrementAndGet());
            event.put("type", type);
            event.put("data", data);
            bus.buffer.addLast(event);
            while (bus.buffer.size() > MAX_BUFFER_EVENTS) {
                bus.buffer.removeFirst();
            }
            // 快照：发送在锁外进行，期间订阅者增删不影响本次遍历
            targets = new ArrayList<>(bus.emitters);
            bus.lastActiveAt = System.currentTimeMillis();
        }
        for (SseEmitter emitter : targets) {
            send(askId, emitter, event);
        }
        cleanupExpired();
    }

    /**
     * 订阅某次提问的事件流：先回放缓冲中 seq &gt; sinceSeq 的事件，再注册为在线订阅者。
     * emitter 用有限超时，超时/断开时自动从订阅集合移除。
     */
    public SseEmitter subscribe(String askId, long sinceSeq) {
        return subscribe(askId, sinceSeq, null);
    }

    /**
     * 订阅并可选补发合成终止事件（生产冒烟缺陷修复：SSE 缓冲 2h TTL——用户超时回到会话
     * 时回放可能为空/缺终止事件，真实 done 永不再来，前端 pending「分析中…」永挂）。
     * syntheticDoneOk 非 null 表示该 ask 已确认不在活跃注册表（已收口/中断/异常兜底结束）：
     * 回放末尾若无 done/error 终止事件，补发一条合成 done {ok: syntheticDoneOk,
     * reason: "本次排查已结束"}，并写入该 askId 的环形缓冲——后续重连的订阅者同样能
     * 立即收到终止事件（seq 取该 bus 全局递增，保持回放单调）；回放已有 done/error 时不补发
     * （防与真实终止事件重复）。syntheticDoneOk 取值由调用方按 support_ask 行终态给定。
     */
    public SseEmitter subscribe(String askId, long sinceSeq, Boolean syntheticDoneOk) {
        Bus bus = bus(askId);
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        List<Map<String, Object>> backlog;
        Map<String, Object> synthetic = null;
        synchronized (bus) {
            backlog = replayLocked(bus, sinceSeq);
            bus.emitters.add(emitter);
            bus.lastActiveAt = System.currentTimeMillis();
            if (syntheticDoneOk != null) {
                boolean terminated = false;
                for (Map<String, Object> event : backlog) {
                    if ("done".equals(event.get("type")) || "error".equals(event.get("type"))) {
                        terminated = true;
                        break;
                    }
                }
                if (!terminated) {
                    synthetic = new LinkedHashMap<>();
                    synthetic.put("seq", bus.seq.incrementAndGet());
                    synthetic.put("type", "done");
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("ok", syntheticDoneOk);
                    data.put("reason", "本次排查已结束");
                    synthetic.put("data", data);
                    bus.buffer.addLast(synthetic);
                    while (bus.buffer.size() > MAX_BUFFER_EVENTS) {
                        bus.buffer.removeFirst();
                    }
                }
            }
        }
        // 回调先注册再发送/complete：complete 会触发 onCompletion（摘除订阅者），
        // 后注册会漏掉本次完成事件
        Runnable remove = () -> removeEmitter(askId, emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(e -> remove.run());
        for (Map<String, Object> event : backlog) {
            send(askId, emitter, event);
        }
        if (synthetic != null) {
            send(askId, emitter, synthetic);
        }
        if (syntheticDoneOk != null) {
            // 终态 ask 统一口径：回放（含补发）发完即关——活跃 ask 才保持长连；
            // 重复 complete / 未初始化完成等异常防御性忽略
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        }
        return emitter;
    }

    /**
     * 包级可见：直接注册一个 emitter 为该 askId 的在线订阅者，返回注册后的订阅者数
     * （供测试注入慢/坏订阅者，验证发送失败移除与锁外发送）。
     */
    int register(String askId, SseEmitter emitter) {
        Bus bus = bus(askId);
        synchronized (bus) {
            bus.emitters.add(emitter);
            bus.lastActiveAt = System.currentTimeMillis();
            return bus.emitters.size();
        }
    }

    /** 包级可见：当前在线订阅者数（测试断言泄漏用） */
    int subscriberCount(String askId) {
        Bus bus = buses.get(askId);
        if (bus == null) {
            return 0;
        }
        synchronized (bus) {
            return bus.emitters.size();
        }
    }

    /** 回放缓冲中 seq &gt; sinceSeq 的事件（断线续看的公共回放能力，也供测试断言回放语义） */
    public List<Map<String, Object>> replay(String askId, long sinceSeq) {
        Bus bus = bus(askId);
        synchronized (bus) {
            return replayLocked(bus, sinceSeq);
        }
    }

    /** 锁内回放：调用方须已持有 bus 锁 */
    private static List<Map<String, Object>> replayLocked(Bus bus, long sinceSeq) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> event : bus.buffer) {
            if (((Number) event.get("seq")).longValue() > sinceSeq) {
                result.add(event);
            }
        }
        return result;
    }

    private Bus bus(String askId) {
        return buses.computeIfAbsent(askId, k -> new Bus());
    }

    private void removeEmitter(String askId, SseEmitter emitter) {
        Bus bus = buses.get(askId);
        if (bus == null) {
            return;
        }
        synchronized (bus) {
            bus.emitters.remove(emitter);
        }
    }

    /** 惰性清理：无在线订阅者且超 2 小时未活跃的缓冲直接丢弃 */
    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Bus> entry : buses.entrySet()) {
            Bus bus = entry.getValue();
            synchronized (bus) {
                if (bus.emitters.isEmpty() && now - bus.lastActiveAt > BUFFER_TTL_MS) {
                    buses.remove(entry.getKey());
                    log.debug("SSE 缓冲超时清理：askId={}", entry.getKey());
                }
            }
        }
    }

    /**
     * 发送单条事件（锁外调用）。发送失败：把该订阅者从集合移除并 complete，
     * 释放连接资源，防止死连接泄漏。
     */
    private void send(String askId, SseEmitter emitter, Map<String, Object> event) {
        try {
            emitter.send(event, MediaType.APPLICATION_JSON);
        } catch (Exception e) {
            log.debug("SSE 发送失败，移除订阅者：{}", e.getMessage());
            removeEmitter(askId, emitter);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 已断开的连接 complete 可能再抛，忽略
            }
        }
    }
}
