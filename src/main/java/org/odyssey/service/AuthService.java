package org.odyssey.service;

import org.odyssey.store.SessionStore;
import org.odyssey.store.UserNameStore;
import org.springframework.stereotype.Service;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;

/**
 * 登录会话服务：基于「令牌 Cookie + 服务端会话文件」，
 * 登录态持久化在服务器数据目录，重启不丢，所有用户共享同一份会话存储。
 * 优化轮（Task 5）起登录成功同时 upsert 账号→姓名映射（UserNameStore），
 * 供全端展示点（会话/知识库/项目组成员等）输出中文姓名。
 */
@Service
public class AuthService {

    /** 登录令牌 Cookie 名 */
    public static final String TOKEN_COOKIE = "ODYSSEY_TOKEN";

    private final SessionStore store;
    private final UserNameStore userNameStore;

    public AuthService(SessionStore store, UserNameStore userNameStore) {
        this.store = store;
        this.userNameStore = userNameStore;
    }

    /**
     * 登录成功后创建会话，返回令牌；调用方负责把令牌写进 Cookie。
     * credential 允许 null（用户体系 Task 2 起：本地通道登录无 Jenkins 凭据，
     * 会话存 null，Jenkins 调用点的降级口径见计划 Global Constraints）；
     * jenkinsBound 标记会话账号是否 Jenkins 绑定（jenkins 通道恒 true，
     * 本地通道取 odyssey_user.jenkins_bound），随会话持久化，T3 权限下发用。
     * 同时 upsert 账号→姓名映射（fullName 来自 Jenkins authenticate 的 displayName
     * 或本地账号 name，空/全空白时跳过——保留旧映射，映射缺失处由展示点回显账号兜底）。
     */
    public String create(String user, String userName, String credential, boolean jenkinsBound) {
        if (userName != null && !userName.trim().isEmpty()) {
            userNameStore.upsert(user, userName.trim());
        }
        return store.create(user, userName, credential, jenkinsBound);
    }

    /** 从请求 Cookie 解析当前登录会话；未登录返回 null */
    public AuthSession resolve(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (TOKEN_COOKIE.equals(cookie.getName())) {
                SessionStore.SessionInfo info = store.get(cookie.getValue());
                if (info == null) {
                    return null;
                }
                return new AuthSession(info.getUser(), info.getUserName(),
                        info.getCredential(), info.isJenkinsBound());
            }
        }
        return null;
    }

    /** 当前登录账号；未登录返回 null */
    public String currentUser(HttpServletRequest request) {
        AuthSession session = resolve(request);
        return session == null ? null : session.getUser();
    }

    /** 当前登录用户显示名（中文姓名）；空时退回账号 */
    public String currentUserName(HttpServletRequest request) {
        AuthSession session = resolve(request);
        if (session == null) {
            return null;
        }
        return session.getUserName() == null || session.getUserName().trim().isEmpty()
                ? session.getUser() : session.getUserName().trim();
    }

    /** 注销：删除服务端会话 */
    public void logout(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return;
        }
        for (Cookie cookie : cookies) {
            if (TOKEN_COOKIE.equals(cookie.getName())) {
                store.remove(cookie.getValue());
            }
        }
    }

    /**
     * 登录态快照。credential 可为 null（本地通道会话，无 Jenkins 凭据）；
     * jenkinsBound 标记账号是否 Jenkins 绑定（T3 权限下发/hasJenkins 判断用）。
     */
    public static class AuthSession {
        private final String user;
        private final String userName;
        private final String credential;
        private final boolean jenkinsBound;

        public AuthSession(String user, String userName, String credential, boolean jenkinsBound) {
            this.user = user;
            this.userName = userName;
            this.credential = credential;
            this.jenkinsBound = jenkinsBound;
        }

        public String getUser() {
            return user;
        }

        public String getUserName() {
            return userName;
        }

        public String getCredential() {
            return credential;
        }

        public boolean isJenkinsBound() {
            return jenkinsBound;
        }
    }
}
