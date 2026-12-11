// 登录页：双通道登录（用户体系 Task 6）——Jenkins 账号校验（默认）或 Odyssey 本地账号密码。
// Jenkins 通道认证成功后自动建号/同步本地账号，会话存 Jenkins 凭据（有 Jenkins 视图入口）；
// 本地通道走 odyssey_user 密码校验，会话无 Jenkins 凭据（无 Jenkins 视图入口）。

// 登录成功后的去向：?next= 指定的来源页，默认首页。只允许站内路径
function nextUrl() {
    const next = new URLSearchParams(location.search).get('next');
    return next && next.startsWith('/') && !next.startsWith('//') ? next : '/';
}

// ---------- 登录方式切换 ----------

// 当前通道：缺省 Jenkins（老用户习惯，与旧版行为一致）
let loginMode = 'jenkins';

// 各通道文案与输入框提示
const LOGIN_MODE_TEXT = {
    jenkins: {
        hint: '使用 Jenkins 账号登录',
        userPh: 'Jenkins 用户名',
        credPh: '密码或 API Token'
    },
    local: {
        hint: '使用 Odyssey 本地账号登录',
        userPh: '本地账号',
        credPh: '密码'
    }
};

function setLoginMode(mode) {
    loginMode = LOGIN_MODE_TEXT[mode] ? mode : 'jenkins';
    const t = LOGIN_MODE_TEXT[loginMode];
    document.getElementById('login-hint').textContent = t.hint;
    document.getElementById('login-user').placeholder = t.userPh;
    document.getElementById('login-cred').placeholder = t.credPh;
    // 通道提示语随之切换
    document.getElementById('tip-jenkins').hidden = loginMode !== 'jenkins';
    document.getElementById('tip-local').hidden = loginMode !== 'local';
    // tab 高亮 + 清空上次错误
    document.querySelectorAll('.login-tab').forEach(btn => {
        btn.classList.toggle('active', btn.dataset.mode === loginMode);
    });
    document.getElementById('login-error').textContent = '';
}

document.querySelectorAll('.login-tab').forEach(btn => {
    btn.addEventListener('click', () => setLoginMode(btn.dataset.mode));
});

// ---------- 登录 ----------

async function doLogin() {
    const username = document.getElementById('login-user').value.trim();
    const credential = document.getElementById('login-cred').value.trim();
    const errBox = document.getElementById('login-error');
    const btn = document.getElementById('login-submit');

    if (!username || !credential) {
        errBox.textContent = loginMode === 'local' ? '请填写账号和密码' : '请填写账号和密码/Token';
        return;
    }

    errBox.textContent = '';
    btn.disabled = true;
    btn.textContent = '登录中…';

    try {
        await api('/api/auth/login', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            // mode：jenkins（缺省同义）/local，双通道由后端分发（用户体系 Task 2）
            body: JSON.stringify({ username: username, credential: credential, mode: loginMode })
        });
        // 新会话的权限快照必须重新拉取：清掉本标签页上一会话的缓存
        clearPermissionCache();
        location.href = nextUrl();
    } catch (e) {
        // 401 时显示后端 message（如「账号或密码错误」「账号已禁用」「Jenkins 账号或凭据错误」）
        errBox.textContent = e.message;
        btn.disabled = false;
        btn.textContent = '登录';
    }
}

document.getElementById('login-submit').addEventListener('click', doLogin);
// 输入框回车直接登录
['login-user', 'login-cred'].forEach(id => {
    document.getElementById(id).addEventListener('keydown', e => {
        if (e.key === 'Enter') doLogin();
    });
});

// 已登录则直接跳走
api('/api/auth/me').then(r => {
    if (r && r.user) location.href = nextUrl();
}).catch(() => { /* 未登录停留在本页 */ });
