package com.wms.analyzer.dsh;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 正在跑的那些提问，按一次性令牌索引。
 *
 * <p>内核是一个独立进程，它回调本服务的 MCP 端点时，除了 URL 上的令牌之外没有任何身份信息 ——
 * 这正是不让它碰账号体系的做法：令牌只映射到一次提问的上下文（项目、分支、工作副本、预算、
 * SSE 通道），拿不到用户、角色、别的项目。
 *
 * <p>令牌每次提问现生成、提问结束立刻注销（成功、失败、用户中止都走同一个 finally），
 * 而且只在本机回环地址上被使用。
 */
@Component
public class DshAskRegistry {

    private final Map<String, DshAskContext> active = new ConcurrentHashMap<String, DshAskContext>();

    /**
     * 内核会话号 → 这次提问。
     *
     * <p>内核侧反问时只能报出会话号（那是它唯一的身份），而平台是按提问组织上下文的，
     * 所以要有这张对应表。会话号与提问一对一：会话用完就关，不复用。
     */
    private final Map<String, DshAskContext> bySession = new ConcurrentHashMap<String, DshAskContext>();

    public void register(DshAskContext context) {
        active.put(context.getToken(), context);
    }

    /** 注销并返回原上下文；没有则返回 null。 */
    public DshAskContext unregister(String token) {
        return token == null ? null : active.remove(token);
    }

    /** 按令牌找上下文；找不到返回 null（令牌过期、拼错、或提问已结束）。 */
    public DshAskContext find(String token) {
        return token == null ? null : active.get(token);
    }

    /** 记住"这个内核会话是哪次提问"。必须在反问可能发生之前调用。 */
    public void bindSession(String sessionId, DshAskContext context) {
        if (sessionId != null && !sessionId.isEmpty()) {
            bySession.put(sessionId, context);
        }
    }

    /** 解除绑定；只解自己那一条（传上下文比对），免得把后来者的绑定误删。 */
    public void unbindSession(String sessionId, DshAskContext context) {
        if (sessionId != null) {
            bySession.remove(sessionId, context);
        }
    }

    /** 按内核会话号找这次提问；找不到返回 null（会话已关、或不是本服务发起的会话）。 */
    public DshAskContext findBySession(String sessionId) {
        return sessionId == null || sessionId.isEmpty() ? null : bySession.get(sessionId);
    }

    /**
     * 按取件号找回正在等作答的那次提问。
     *
     * <p>这里是扫一遍而不是再维护一张 {@code 取件号 → 上下文} 的索引：同时在跑的提问只有个位数
     * （分析线程池就那么大），而那种索引得在反问开始/结束时插入与拔除 —— 拔早了作答会丢、
     * 拔晚了作答会打到下一次提问上，多一份需要同步的状态就多一处会错的地方。
     */
    public DshAskContext findByQuestion(String questionId) {
        if (questionId == null || questionId.isEmpty()) {
            return null;
        }
        for (DshAskContext context : active.values()) {
            if (questionId.equals(context.getPendingQuestionId())) {
                return context;
            }
        }
        return null;
    }

    public int size() {
        return active.size();
    }

    /**
     * 正在提问的账号 id（只读快照，可能为空）。
     *
     * <p>给「在线用户」页判断"谁正在提问"用。**不复用 {@link #findBySession}**：那张表的键是
     * 内核会话号，与 HTTP 会话不是一回事，拿它当"这个人在提问"会张冠李戴。
     */
    public Set<Long> askingUserIds() {
        Set<Long> out = new HashSet<Long>();
        for (DshAskContext context : active.values()) {
            Long userId = context.getUserId();
            if (userId != null) {
                out.add(userId);
            }
        }
        return out;
    }
}
