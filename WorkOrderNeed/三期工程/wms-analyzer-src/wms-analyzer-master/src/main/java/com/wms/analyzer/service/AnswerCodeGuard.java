package com.wms.analyzer.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 代码防套取（第一层）：按账号限制「回答里能展示多少行代码」。
 *
 * <p>两道额度：单次回答上限 + 每人每天累计上限。当天额度用完后仍然可以提问（日志排查、行为分析照常），
 * 但回答里不再展示代码，只给结论 —— 把「坐在那儿整天搬代码」这条路掐掉。
 *
 * <p>计数按天分桶放在内存里，重启会清零当天计数（只有管理员能重启服务，可接受）；
 * 权威留痕在审计日志里：每次提问放行了多少行、当天累计多少行，都写在记录的 note 字段。
 */
@Service
public class AnswerCodeGuard {

    private static final Logger log = LoggerFactory.getLogger(AnswerCodeGuard.class);

    private final CodeGuardSettingsService settings;
    private final ConcurrentMap<String, AtomicInteger> daily = new ConcurrentHashMap<String, AtomicInteger>();

    public AnswerCodeGuard(CodeGuardSettingsService settings) {
        this.settings = settings;
    }

    /** 总开关：关掉后本层不生效（不推荐，页面上有提示）。 */
    public boolean enabled() {
        return settings.current().isEnabled();
    }

    public int perAskLimit() {
        return settings.current().getLinesPerAsk();
    }

    public int perDayLimit() {
        return settings.current().getLinesPerDay();
    }

    /** 今天这个账号还能看多少行代码；{@link Integer#MAX_VALUE} 表示不限。 */
    public int remainingToday(Long userId) {
        int perDay = perDayLimit();
        if (!enabled() || perDay <= 0) {
            return Integer.MAX_VALUE;
        }
        return Math.max(0, perDay - usedToday(userId));
    }

    public int usedToday(Long userId) {
        AtomicInteger v = daily.get(key(userId));
        return v == null ? 0 : v.get();
    }

    /** 本次回答允许放行的代码行数：单次上限与今日余额取小。 */
    public int budgetForAnswer(Long userId) {
        if (!enabled()) {
            return Integer.MAX_VALUE;
        }
        int perAsk = perAskLimit();
        int budget = perAsk > 0 ? perAsk : Integer.MAX_VALUE;
        return Math.min(budget, remainingToday(userId));
    }

    /** 截断时插给用户看的提示语。 */
    public String noticeFor(Long userId) {
        if (perDayLimit() > 0 && remainingToday(userId) <= 0) {
            return "……【代码安全】今天这个账号的代码查看额度已用完（上限 " + perDayLimit()
                    + " 行），本次回答只给结论，不再展示代码；确需查看请联系项目经理或系统管理员……";
        }
        return "……【代码安全】单次回答最多展示 " + perAskLimit()
                + " 行代码，后续代码已截断；需要定位具体位置可以缩小问题范围再问……";
    }

    /** 为一次提问创建闸门实例（流式解析与落库解析各用一个）。 */
    public AnswerCodeLimiter newLimiter(Long userId) {
        return new AnswerCodeLimiter(budgetForAnswer(userId), noticeFor(userId));
    }

    /** 记入当日用量。 */
    public void commit(Long userId, int lines) {
        if (!enabled() || userId == null || lines <= 0) {
            return;
        }
        String k = key(userId);
        AtomicInteger v = daily.get(k);
        if (v == null) {
            daily.putIfAbsent(k, new AtomicInteger());
            v = daily.get(k);
        }
        int total = v.addAndGet(lines);
        prune();
        int perDay = perDayLimit();
        if (perDay > 0 && total >= perDay) {
            log.warn("代码防套取：账号 {} 今日已展示代码 {} 行，达到每日上限 {} 行，本次之后不再展示代码",
                    userId, total, perDay);
        }
    }

    /** 今天这个账号的用量摘要，用于审计记录。 */
    public String describeToday(Long userId) {
        int perDay = perDayLimit();
        if (!enabled()) {
            return "代码额度：未启用";
        }
        if (perDay <= 0) {
            return "代码额度：不限";
        }
        return "今日代码 " + usedToday(userId) + "/" + perDay + " 行";
    }

    /** 顺手清掉昨天以前的桶，避免长期运行后 map 一直涨。 */
    private void prune() {
        if (daily.size() <= 64) {
            return;
        }
        String today = today();
        for (String k : daily.keySet()) {
            if (!k.endsWith(today)) {
                daily.remove(k);
            }
        }
    }

    private String key(Long userId) {
        return userId + "@" + today();
    }

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd").format(new Date());
    }
}
