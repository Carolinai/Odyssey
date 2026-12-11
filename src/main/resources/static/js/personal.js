// 个人中心：展示当前登录用户信息（身份来源动态渲染）
// 工单助手配置已全部全局化（三期改造：ONES Cookie 与经验提炼开关均在全局配置页维护），
// 本页不再承载任何个人配置读写

let currentUsername = '';

api('/api/auth/me').then(r => {
    document.getElementById('profile-name').textContent = r && (r.name || r.user) ? (r.name || r.user) : '未知';
    document.getElementById('profile-user').textContent = r && r.user ? r.user : '未知';
    currentUsername = r && r.user ? r.user : '';
    // 身份来源三态（/api/auth/me 的 identitySource + jenkinsBound）：
    // jenkins=会话带 Jenkins 凭据（经 Jenkins 认证）；local=本地账号登录，
    // 其中 jenkinsBound=true 表示该本地账号与 Jenkins 同源绑定
    const source = r && r.identitySource;
    const bound = !!(r && r.jenkinsBound === true);
    document.getElementById('profile-identity').textContent =
        source === 'jenkins' ? 'Jenkins 账号（会话经 Jenkins 认证）'
            : (source === 'local' && bound ? 'Odyssey 账号（Jenkins 同源绑定）'
                : (source === 'local' ? 'Odyssey 本地账号' : '未知'));
    // 凭据保存行：仅 Jenkins 会话（带服务凭据）展示保存说明；本地账号无需服务凭据
    document.getElementById('profile-credential').textContent =
        source === 'jenkins' ? '仅保存在服务器会话中，注销或会话过期即失效'
            : '本地账号，无需服务凭据';
}).catch(() => { /* 401 已由 api() 统一跳登录页 */ });
