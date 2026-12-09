package com.wms.analyzer.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 代码防套取（第二层）：异常提取行为的检测与熔断。
 *
 * <p>正常排查和「批量搬代码」在行为上差别很明显：前者一次问一两句、读三五个文件；
 * 后者会短时间内反复提问、按目录一个个精读文件。这里就盯这几个特征，命中就留告警
 * （写进审计的 note，管理员在「操作审计」里看得到）。
 *
 * <p>只有「10 分钟提问次数」这一条会临时停掉提问（达到 2 倍阈值时）。<b>读代码多少不是安全边界</b>：
 * 代码安全靠的是输出侧配额（{@link AnswerCodeGuard}），读得多只留痕、不停用 —— 否则一次正常的
 * 全链路排查（顺手读了十几个文件）就会被误伤。
 *
 * <p>刻意只看行为、不看内容：不做关键词黑名单式的误杀。所有阈值都可配，0 表示关闭该规则。
 */
@Service
public class ExtractionWatch {

    private static final Logger log = LoggerFactory.getLogger(ExtractionWatch.class);

    /** 滑动窗口长度：10 分钟。 */
    private static final long WINDOW_MS = 10L * 60L * 1000L;
    /**
     * 单次回答的特征阈值：只读工具调用次数超过它算反常。
     *
     * <p>数值只跟"行为"有关，不跟读取量有关：阈值按"人反复问"来定，而不是按"模型读得多"。
     *
     * <p>注意本分支**没有轮数上限**（查几轮由模型自己判断），所以一次正常的深层提问，工具调用次数
     * 完全可能越过这条线：那只是留一条告警痕迹 —— 这条规则**按设计不熔断**（会熔断的只有"10 分钟内
     * 提问次数达到 2 倍阈值"那一条，它数的是提问次数，不是单次读了多少）。这是"没有轮数上限"的代价之一，
     * 不是 bug。真要调它是安全策略的决策，别顺手改这个常量。
     */
    private static final int ONCE_TOOL_CALLS = 40;
    /** 单次回答的特征阈值：回答达到这么多字符却一行代码都没有（疑似把代码拆成普通文本绕开统计）。 */
    private static final int ONCE_ANSWER_CHARS = 12000;
    /** 熔断倍数：窗口指标达到告警阈值的这个倍数就暂停提问。 */
    private static final int HARD_FACTOR = 2;

    private final CodeGuardSettingsService settings;
    private final ConcurrentMap<Long, Window> windows = new ConcurrentHashMap<Long, Window>();
    private final ConcurrentMap<Long, Long> blockedUntil = new ConcurrentHashMap<Long, Long>();

    public ExtractionWatch(CodeGuardSettingsService settings) {
        this.settings = settings;
    }

    /** 触发熔断时暂停提问的分钟数（配置里是 0 就只告警不停用）。 */
    public int blockMinutes() {
        return settings.current().getBlockMinutes();
    }

    /** 检查结果：{@code alarms} 只留痕，{@code hard} 触发熔断。 */
    public static class Check {
        public final List<String> alarms = new ArrayList<String>();
        public final List<String> hard = new ArrayList<String>();

        public boolean isEmpty() {
            return alarms.isEmpty() && hard.isEmpty();
        }

        /** 告警 + 熔断原因，按顺序拼好。 */
        public List<String> all() {
            List<String> l = new ArrayList<String>(alarms);
            l.addAll(hard);
            return l;
        }
    }

    /** 记录一次提问。 */
    public void onAsk(Long userId) {
        if (userId == null) {
            return;
        }
        Window w = window(userId);
        synchronized (w) {
            w.prune();
            w.asks.addLast(System.currentTimeMillis());
        }
    }

    /** 记录一次精读（read_file），用于识别"按目录一个个搬"的模式。 */
    public void onReadFile(Long userId, String target) {
        if (userId == null || target == null || target.trim().isEmpty()) {
            return;
        }
        Window w = window(userId);
        synchronized (w) {
            w.prune();
            String key = target.trim();
            // 先删再放：LinkedHashMap 对已存在的 key 只更新值、<b>不改变插入顺序</b>，
            // 于是重复精读同一个文件时它的位置一直停在第一次读的时间上。
            // 而 prune() 依赖"插入顺序 = 时间顺序"，遇到第一条未过期就 break ——
            // 结果就是早该被清掉的条目永远清不掉（窗口无上限增长，还会把
            // "10 分钟内读了 N 个文件"的告警数字算大，误伤正常分析）。
            w.files.remove(key);
            w.files.put(key, System.currentTimeMillis());
        }
    }

    /**
     * 评估一次提问。
     *
     * @param toolCalls   本次回答调用只读工具的次数
     * @param answerChars 本次回答的字符数
     * @param codeLines   本次回答实际放行的代码行数
     */
    public Check check(Long userId, int toolCalls, int answerChars, int codeLines) {
        Check c = new Check();
        // 单次回答的反常特征：只留痕，不据此熔断（避免正常的长篇分析被误停）
        if (toolCalls > ONCE_TOOL_CALLS) {
            c.alarms.add("单次提问调用只读工具 " + toolCalls + " 次（阈值 " + ONCE_TOOL_CALLS + "）");
        }
        if (answerChars >= ONCE_ANSWER_CHARS && codeLines == 0) {
            c.alarms.add("单次回答 " + answerChars + " 字符却没有一行围栏代码，疑似把代码拆成普通文本");
        }

        if (userId == null) {
            return c;
        }
        // 阈值每次现读：管理员在页面上改完立即生效，不用重启
        CodeGuardSettingsService.Settings cfg = settings.current();
        int asksLimit = cfg.getAsksPer10Min();
        int filesLimit = cfg.getFilesPer10Min();
        Window w = window(userId);
        synchronized (w) {
            w.prune();
            if (asksLimit > 0) {
                int n = w.asks.size();
                if (n >= asksLimit * HARD_FACTOR) {
                    c.hard.add("10 分钟内提问 " + n + " 次（告警阈值 " + asksLimit + "）");
                } else if (n >= asksLimit) {
                    c.alarms.add("10 分钟内提问 " + n + " 次（阈值 " + asksLimit + "）");
                }
            }
            if (filesLimit > 0) {
                int n = w.files.size();
                // 只留痕、不熔断：这条盯的是"读取行为"，而读得多并不等于套取。
                // 真正拦住"搬代码"的是输出侧配额（AnswerCodeGuard），所以这里只写审计告警。
                if (n >= filesLimit) {
                    c.alarms.add("10 分钟内精读 " + n + " 个不同文件（阈值 " + filesLimit + "）");
                }
            }
        }
        return c;
    }

    /** 该账号是否正在被暂停提问。 */
    public boolean isBlocked(Long userId) {
        if (userId == null) {
            return false;
        }
        Long until = blockedUntil.get(userId);
        if (until == null) {
            return false;
        }
        if (until <= System.currentTimeMillis()) {
            blockedUntil.remove(userId);
            return false;
        }
        return true;
    }

    /** 还有几分钟解禁（向上取整，至少 1）。 */
    public long blockedMinutesLeft(Long userId) {
        Long until = blockedUntil.get(userId);
        if (until == null) {
            return 0;
        }
        long left = until - System.currentTimeMillis();
        return left <= 0 ? 0 : (left + 59999L) / 60000L;
    }

    /** 暂停该账号提问；返回是否真的暂停了。 */
    public boolean block(Long userId) {
        int minutes = blockMinutes();
        if (userId == null || minutes <= 0) {
            return false;
        }
        long until = System.currentTimeMillis() + minutes * 60000L;
        Long old = blockedUntil.put(userId, until);
        if (old == null || old <= System.currentTimeMillis()) {
            log.warn("代码防套取：账号 {} 触发熔断，暂停提问 {} 分钟（原因见审计日志）", userId, minutes);
            return true;
        }
        return false;
    }

    /**
     * 解除暂停（系统管理员在「用户与角色」页点「解除提问暂停」时调用）。
     *
     * <p>状态只在内存里，所以重启服务同样等于全员解除 —— 这两条都是"误判可救"的出口。
     */
    public boolean unblock(Long userId) {
        if (userId == null) {
            return false;
        }
        boolean was = isBlocked(userId);
        blockedUntil.remove(userId);
        if (was) {
            log.info("代码防套取：账号 {} 的提问暂停已解除", userId);
        }
        return was;
    }

    private Window window(Long userId) {
        Window w = windows.get(userId);
        if (w == null) {
            windows.putIfAbsent(userId, new Window());
            w = windows.get(userId);
            sweepWindows();
        }
        return w;
    }

    /** 顺手丢掉已经没有数据的窗口和过期的封禁，避免长期运行后一直涨。 */
    private void sweepWindows() {
        if (windows.size() <= 128) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<Long, Window> e : windows.entrySet()) {
            Window w = e.getValue();
            boolean empty;
            synchronized (w) {
                w.prune();
                empty = w.asks.isEmpty() && w.files.isEmpty();
            }
            if (empty) {
                windows.remove(e.getKey());
            }
        }
        for (Map.Entry<Long, Long> e : blockedUntil.entrySet()) {
            if (e.getValue() <= now) {
                blockedUntil.remove(e.getKey());
            }
        }
    }

    /** 单个账号的 10 分钟滑动窗口。 */
    private static class Window {
        final ArrayDeque<Long> asks = new ArrayDeque<Long>();
        final LinkedHashMap<String, Long> files = new LinkedHashMap<String, Long>();

        void prune() {
            long edge = System.currentTimeMillis() - WINDOW_MS;
            while (!asks.isEmpty() && asks.peekFirst() < edge) {
                asks.pollFirst();
            }
            java.util.Iterator<Map.Entry<String, Long>> it = files.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue() < edge) {
                    it.remove();
                } else {
                    break;
                }
            }
        }
    }
}
