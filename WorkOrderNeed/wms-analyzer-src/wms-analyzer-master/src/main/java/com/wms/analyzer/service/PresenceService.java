package com.wms.analyzer.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 「现在谁开着页面」的内存台账。
 *
 * <p>只活在内存里：不落库、不写审计、不占磁盘 —— 它描述的是"此刻"，不是历史
 * （历史那一份在审计日志与 {@code t_ask_record} 里）。所以这里刻意不引入任何持久化，
 * 也没有新增写接口：页面每 45 秒调一次已有的 {@code GET /api/auth/me?ping=1}
 * （那条分支一次库都不查），请求经过 {@code WebConfig} 里的在线拦截器落到 {@link #touch}。
 *
 * <p>一个账号一行。同一个人在两处开着（两个浏览器）时，后者的会话号覆盖前者：
 * 这个页面要回答的是"人在不在"，不是"开了几个页签"。
 */
@Component
public class PresenceService {

    /** 多久没有活动就当离线。心跳 45 秒一次，这里留了两倍多的余量。 */
    public static final long ONLINE_WINDOW_MS = 120000L;

    /** 台账里超过这么久没动静的记录直接扔掉（读的时候顺手清，不额外起线程）。 */
    private static final long KEEP_MS = 6 * 60 * 60 * 1000L;

    /** userId → 这个账号最近一次活动。值是只读对象，改的时候整体替换，读的人不必加锁。 */
    private final Map<Long, Entry> byUser = new ConcurrentHashMap<Long, Entry>();

    /**
     * 记一次活动：没有就建一条，有就把"最后活动"往后推。
     *
     * @param loginAt 这次会话的创建时间（由调用方从 {@code HttpSession} 取，这里不碰 web 层类型）
     */
    public void touch(Long userId, String sessionId, long loginAt, String ip, Long projectId) {
        if (userId == null) {
            return;
        }
        Entry old = byUser.get(userId);
        // 同一个会话沿用原来的登录时间；换了会话（重新登录、换浏览器）才用新会话的创建时间。
        // 否则每次心跳都会把"登录时间"刷新成"现在"，在线时长就永远是 0 了。
        long since = old != null && old.sessionId != null && old.sessionId.equals(sessionId)
                ? old.loginAt : loginAt;
        byUser.put(userId, new Entry(userId, sessionId, since, System.currentTimeMillis(), ip, projectId));
    }

    /** 退出登录：只清掉自己那一条，免得把同一账号后来在别处开的会话误删。 */
    public void signedOut(Long userId, String sessionId) {
        if (userId == null) {
            return;
        }
        Entry e = byUser.get(userId);
        if (e == null || e.sessionId == null || !e.sessionId.equals(sessionId)) {
            return;
        }
        // remove(k, v)：只在这个键上仍然是它时才删 —— 其间若有人重新登录写进了新会话，别误删
        byUser.remove(userId, e);
    }

    /** 当前在线的人，最近活动的排前面。 */
    public List<Entry> online() {
        long now = System.currentTimeMillis();
        List<Entry> out = new ArrayList<Entry>();
        for (Map.Entry<Long, Entry> e : byUser.entrySet()) {
            Entry v = e.getValue();
            if (now - v.lastSeen > KEEP_MS) {
                byUser.remove(e.getKey(), v);   // 顺手清掉早就没动静的：台账不会随时间只涨不落
                continue;
            }
            if (now - v.lastSeen <= ONLINE_WINDOW_MS) {
                out.add(v);
            }
        }
        out.sort((a, b) -> Long.compare(b.lastSeen, a.lastSeen));
        return out;
    }

    /** 一条在线记录：字段只读，要改就整体换一条（见 {@link #touch}）。 */
    public static final class Entry {

        private final Long userId;
        private final String sessionId;
        private final long loginAt;
        private final long lastSeen;
        private final String ip;
        private final Long projectId;

        Entry(Long userId, String sessionId, long loginAt, long lastSeen, String ip, Long projectId) {
            this.userId = userId;
            this.sessionId = sessionId;
            this.loginAt = loginAt;
            this.lastSeen = lastSeen;
            this.ip = ip;
            this.projectId = projectId;
        }

        public Long getUserId() {
            return userId;
        }

        public long getLoginAt() {
            return loginAt;
        }

        public long getLastSeen() {
            return lastSeen;
        }

        public String getIp() {
            return ip;
        }

        public Long getProjectId() {
            return projectId;
        }
    }
}
