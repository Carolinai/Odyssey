/* global fetch, TextDecoder, EventSource */
'use strict';

const state = {
    me: null,
    repos: [],         // 仓库注册表
    overview: null,    // 当前项目的仓库/分支绑定与空间状态
    allProjects: [],   // 管理页用的项目全量列表
    roles: [],
    users: [],
    userRoleFilter: null, // 「用户与角色」页：上面角色表选中的角色（null = 全部账号）
    userSearch: '',       // 「用户与角色」页：用户搜索关键字
    branches: {},      // repoKey -> 已选分支（当前项目）
    branchLists: {},   // repoKey -> 分支列表缓存
    branchLoading: {},
    branchSwitching: {}, // repoKey -> 正在切换到的分支
    bindingProject: null, // 绑定弹窗打开时的项目详情（里面是已绑定的仓库与分支）
    bindingRows: [],      // 绑定弹窗里每个仓库一行的状态（输入框 + 状态徽标）
    models: [],
    meta: { apiFormats: [], thinkingLevels: [] },
    sessionKey: null,
    attachments: [],
    sessions: [],
    sessionSearch: '',    // 「历史会话」搜索关键字：只按标题过滤前端已加载的那份列表，不发请求
    askboxCollapsed: false, // 提问输入区（问题 / 附件 / 上传日志 / 那颗圆按钮）是否折叠成一行
    asking: false,
    askSubmitting: false, // 已进入 ask() 但还没置 asking：挡住 Ctrl+Enter 连击造成的重复提交
    /**
     * 正在流式中的那一轮提问：`{ sessionKey, userEl, round }`。
     *
     * <p>为什么要留一份：这一轮的消息服务端要到**结束时**才落库，而切换会话会把 `#messages`
     * 整个清空。用户在中途切走再切回来时，历史里查不到这一问一答，两个气泡却是"刚被清掉的 DOM 节点"
     * —— 留着它们的引用，切回来时重新挂上，就不会出现"问题不见了、回答也看不见"。
     * 一轮结束即置空（那时消息已落库，重开会话会从服务端取到）。
     */
    pending: null,
    syncing: false,      // 正在手动拉取代码
    freshness: null,     // 代码新鲜度：{ state, repos:[{repoKey,displayName,branch,localHead,remoteHead,state,updatedAt}] }
    freshnessError: false, // 上一次读代码版本失败（按钮显示红点，点一下重试）
    abort: null,
    stopRequested: false, // 本次提问是否已请求过"停止"：第一次是软停（服务端收口作答），第二次才是直接断开
    codeGuardDefaults: null, // 「代码防套取」的推荐值（页面上的「恢复推荐值」用）
    codeGuardLimits: null,   // 各字段上限（写进输入框的 max，服务端还会再校验一次）
    members: null            // 成员弹窗的当前数据（成员名单 + 可加入的人）
};

/* 在线相关：心跳（页面每 45 秒报一次到）与「在线用户」页的自动刷新。
   两者都只在内存里转，服务端那份台账见 PresenceService，进程重启即清空。 */
let presenceTimer = null;
let onlineTimer = null;

/* ============================================================ 基础工具 */

function $(id) {
    return document.getElementById(id);
}

function escapeHtml(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
        return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
}

function inlineMd(s) {
    return escapeHtml(s)
        .replace(/`([^`]+)`/g, '<code>$1</code>')
        .replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>')
        .replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<i>$2</i>');
}

/** 表格的一行：只要含竖线就算候选，真正的判据是"下一行是分隔行"（见 isTableSep）。 */
function isTableRow(line) {
    return line.indexOf('|') >= 0;
}

/**
 * 表格分隔行（`|---|---|`、`| :-- | ---: |`、`---|---`）。
 * **必须含竖线**：否则单独的 `---` 会被抢成表格、而不是分割线。
 */
function isTableSep(line) {
    return line.indexOf('|') >= 0 && /^\s*\|?(\s*:?-+:?\s*\|)+(\s*:?-+:?\s*)?\s*$/.test(line);
}

/** 拆一行格子：去掉首尾那一个竖线，再按竖线切、逐格 trim。 */
function tableCells(line) {
    let s = line.trim();
    if (s.charAt(0) === '|') { s = s.slice(1); }
    if (s.charAt(s.length - 1) === '|') { s = s.slice(0, -1); }
    return s.split('|').map(function (c) { return c.trim(); });
}

/** 组装表格：格数按表头对齐，短行补空、多出来的格子丢掉。 */
function tableHtml(head, body) {
    let html = '<table><thead><tr>';
    head.forEach(function (c) { html += '<th>' + inlineMd(c) + '</th>'; });
    html += '</tr></thead><tbody>';
    body.forEach(function (row) {
        html += '<tr>';
        for (let j = 0; j < head.length; j++) {
            html += '<td>' + inlineMd(row[j] == null ? '' : row[j]) + '</td>';
        }
        html += '</tr>';
    });
    return html + '</tbody></table>';
}

/** 极简 Markdown 渲染：标题、列表、引用、代码块、行内样式足够用了。 */
function renderMarkdown(src) {
    if (!src) {
        return '';
    }
    const codes = [];
    const text = src.replace(/```[^\n]*\n?([\s\S]*?)```/g, function (m, code) {
        codes.push(code);
        return '\u0000' + (codes.length - 1) + '\u0000';
    });
    const lines = text.split(/\r?\n/);
    let html = '';
    let inUl = false;
    let inOl = false;
    let para = [];

    function flushPara() {
        if (para.length) {
            html += '<p>' + para.map(inlineMd).join('<br>') + '</p>';
            para = [];
        }
    }

    function closeLists() {
        if (inUl) { html += '</ul>'; inUl = false; }
        if (inOl) { html += '</ol>'; inOl = false; }
    }

    for (let i = 0; i < lines.length; i++) {
        const line = lines[i];
        const ph = /^\s*\u0000(\d+)\u0000\s*$/.exec(line);
        if (ph) {
            flushPara(); closeLists();
            html += '<pre><code>' + escapeHtml(codes[+ph[1]].replace(/\n$/, '')) + '</code></pre>';
            continue;
        }
        if (!line.trim()) { flushPara(); closeLists(); continue; }
        let m = /^(#{1,6})\s+(.*)$/.exec(line);
        if (m) {
            flushPara(); closeLists();
            const lvl = Math.min(m[1].length + 1, 4);
            html += '<h' + lvl + '>' + inlineMd(m[2]) + '</h' + lvl + '>';
            continue;
        }
        if (/^\s*[-*+]\s+/.test(line)) {
            flushPara();
            if (inOl) { html += '</ol>'; inOl = false; }
            if (!inUl) { html += '<ul>'; inUl = true; }
            html += '<li>' + inlineMd(line.replace(/^\s*[-*+]\s+/, '')) + '</li>';
            continue;
        }
        if (/^\s*\d+[.)]\s+/.test(line)) {
            flushPara();
            if (inUl) { html += '</ul>'; inUl = false; }
            if (!inOl) { html += '<ol>'; inOl = true; }
            html += '<li>' + inlineMd(line.replace(/^\s*\d+[.)]\s+/, '')) + '</li>';
            continue;
        }
        if (/^\s*>\s?/.test(line)) {
            flushPara(); closeLists();
            html += '<blockquote>' + inlineMd(line.replace(/^\s*>\s?/, '')) + '</blockquote>';
            continue;
        }
        if (/^\s*(---|\*\*\*|___)\s*$/.test(line)) {
            flushPara(); closeLists(); html += '<hr>'; continue;
        }
        // 表格：只有"本行像表格行 + 下一行是分隔行"才认。少了分隔行就当普通文字，
        // 免得正文里偶尔出现的竖线把后面的句子吞进表格。
        if (isTableRow(line) && i + 1 < lines.length && isTableSep(lines[i + 1])) {
            flushPara(); closeLists();
            const head = tableCells(line);
            const body = [];
            let j = i + 2;
            while (j < lines.length && isTableRow(lines[j]) && !isTableSep(lines[j])) {
                body.push(tableCells(lines[j]));
                j++;
            }
            html += tableHtml(head, body);
            i = j - 1;
            continue;
        }
        para.push(line);
    }
    flushPara(); closeLists();
    return html.replace(/\u0000(\d+)\u0000/g, function (m, i) {
        return '<pre><code>' + escapeHtml(codes[+i].replace(/\n$/, '')) + '</code></pre>';
    });
}

function toast(message, type) {
    // 提示条挂在页面最外层（#toast 的 z-index 比铺满层高），铺满看回答时提示照样看得见。
    // 别再往"铺满的那个元素"里挂一份：那是给浏览器原生全屏用的，而全屏现在走页面内浮层（见 toggleFullscreen）
    const box = $('toast');
    const el = document.createElement('div');
    el.className = 'toast-item' + (type ? ' ' + type : '');
    el.textContent = message;
    box.appendChild(el);
    setTimeout(function () {
        el.style.opacity = '0';
        el.style.transition = 'opacity .3s';
        setTimeout(function () { el.remove(); }, 320);
    }, type === 'err' ? 7000 : 3500);
}

async function api(method, url, body, isForm, signal) {
    const opt = { method: method, headers: {} };
    if (signal) { opt.signal = signal; }
    if (body !== undefined && body !== null) {
        if (isForm) {
            opt.body = body;
        } else {
            opt.headers['Content-Type'] = 'application/json';
            opt.body = JSON.stringify(body);
        }
    }
    let res;
    try {
        res = await fetch(url, opt);
    } catch (e) {
        if (e && e.name === 'AbortError') {
            throw new Error('操作超时，已中止（后端可能仍在后台继续，稍后可重试）');
        }
        throw e;
    }
    if (res.status === 401) {
        showLogin();
        throw new Error('尚未登录');
    }
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) {
        // 服务端用业务码告诉我们该去哪一屏：先改初始密码 / 先选项目
        if (data && data.code === 'MUST_CHANGE_PASSWORD') { showPasswordDialog(true); }
        if (data && data.code === 'NEED_PROJECT') { showProjectPicker(); }
        throw new Error((data && data.message) || ('请求失败 HTTP ' + res.status));
    }
    return data;
}

/**
 * 下载一个"有内容的接口"（目前是审计里的问答原文与导出的 Excel）。
 *
 * <p>为什么不直接挂个 `<a href>`：那两个接口在"没有可下载的问答"时回的是 404 + 一句中文说明。
 * 普通链接会把这个 JSON 存成一个叫 `.zip` 的文件，用户双击打不开、也看不懂 —— 而这里能把它
 * 读出来、用 toast 说清楚"为什么没有"。
 *
 * @param {string} url      接口地址（GET）
 * @param {string} fallback 服务端没给文件名时用的名字
 */
async function downloadBlob(url, fallback) {
    let res;
    try {
        res = await fetch(url);
    } catch (e) {
        toast('下载失败：' + e.message, 'err');
        return;
    }
    if (res.status === 401) { showLogin(); return; }
    if (!res.ok) {
        let msg = '下载失败 HTTP ' + res.status;
        try {
            const text = await res.text();
            const data = JSON.parse(text);
            if (data && data.message) { msg = data.message; }
        } catch (e) { /* 不是 JSON 就用兜底那句话 */ }
        toast(msg, 'err');
        return;
    }
    let name = fallback;
    const cd = res.headers.get('Content-Disposition') || '';
    const m = /filename\*=UTF-8''([^;]+)/i.exec(cd);
    if (m) {
        try { name = decodeURIComponent(m[1]); } catch (e) { /* 解不开就用兜底名 */ }
    }
    saveBlob(await res.blob(), name);
}

/**
 * 把一个 Blob 交给浏览器存成文件。
 *
 * <p>`downloadBlob`（服务端给的字节）与回答下面那颗「导出图片」（浏览器自己画出来的 PNG）共用这一段 ——
 * 别在两处各写一份 `<a download>` 的收尾：漏掉 `revokeObjectURL` 就把内存一直攥着。
 *
 * @param {Blob}   blob 要存的内容
 * @param {string} name 文件名
 */
function saveBlob(blob, name) {
    const href = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = href;
    a.download = name;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    // 立刻回收：文件已经交给浏览器了，这个地址再留着只是占内存
    setTimeout(function () { URL.revokeObjectURL(href); }, 1000);
}

function fmtTime(ts) {
    if (!ts) { return '-'; }
    const d = new Date(ts);
    const p = function (n) { return n < 10 ? '0' + n : String(n); };
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
}

/* ============================================================ 登录 / 改密 / 选项目 */

function showLogin() {
    leaveFullscreen();
    $('login-mask').classList.remove('hidden');
}

function hideLogin() {
    $('login-mask').classList.add('hidden');
}

async function doLogin() {
    const username = $('login-username').value.trim();
    if (!username) {
        $('login-error').textContent = '请输入登录名';
        return;
    }
    if (!$('login-password').value) {
        $('login-error').textContent = '请输入密码';
        return;
    }
    try {
        const me = await api('POST', '/api/auth/login', {
            username: username,
            accessCode: $('login-code').value,
            password: $('login-password').value
        });
        state.me = me;
        $('login-password').value = '';
        $('login-error').textContent = '';
        hideLogin();
        applyUser();
        await afterAuth();
    } catch (e) {
        $('login-error').textContent = e.message;
    }
}

async function logout() {
    try { await api('POST', '/api/auth/logout'); } catch (e) { /* ignore */ }
    state.me = null;
    location.reload();
}

/** 登录成功后决定去哪：先用初始密码改密 → 再选项目 → 最后进主界面。 */
async function afterAuth() {
    const me = state.me;
    if (!me) { return; }
    if (me.mustChangePassword) {
        showPasswordDialog(true);
        return;
    }
    hidePasswordDialog();
    if (!me.currentProject) {
        const projects = me.projects || [];
        if (!projects.length && me.isAdmin) {
            // 全新部署：一个项目都还没有，直接把管理员送到「项目与分支」去建第一个
            hideProjectPicker();
            await bootLight();
            switchTab('projects');
            toast('还没有项目，先在这里创建一个', 'ok');
            return;
        }
        showProjectPicker();
        await bootLight();
        return;
    }
    hideProjectPicker();
    await boot();
}

/* ------------------------------------------------------------ 修改密码 */

function showPasswordDialog(forced) {
    if (forced) { leaveFullscreen(); }
    state.forcedPassword = !!forced;
    $('password-title').textContent = forced ? '首次登录，请先修改密码' : '修改密码';
    $('pwd-cancel').classList.toggle('hidden', !!forced);
    $('pwd-old').value = '';
    $('pwd-new').value = '';
    $('pwd-confirm').value = '';
    $('password-error').textContent = '';
    $('password-mask').classList.remove('hidden');
    if (forced) { $('pwd-old').value = '123456'; }
}

function hidePasswordDialog() {
    $('password-mask').classList.add('hidden');
}

function openPasswordDialog() {
    showPasswordDialog(false);
}

function closePasswordDialog() {
    // 初始密码还没改掉时不允许关掉这个弹窗，否则什么都做不了
    if (state.forcedPassword && state.me && state.me.mustChangePassword) { return; }
    hidePasswordDialog();
}

async function submitPassword() {
    const err = $('password-error');
    const oldPwd = $('pwd-old').value;
    const newPwd = $('pwd-new').value;
    if (!oldPwd) { err.textContent = '请输入当前密码'; return; }
    if (newPwd.length < 6) { err.textContent = '新密码至少 6 位'; return; }
    if (newPwd.length > 64) { err.textContent = '新密码不能超过 64 位'; return; }
    if (newPwd !== $('pwd-confirm').value) { err.textContent = '两次输入的新密码不一致'; return; }
    try {
        await api('POST', '/api/account/password', { oldPassword: oldPwd, newPassword: newPwd });
        hidePasswordDialog();
        state.forcedPassword = false;
        toast('密码已修改', 'ok');
        state.me = await api('GET', '/api/auth/me');
        applyUser();
        await afterAuth();
    } catch (e) {
        err.textContent = e.message;
    }
}

/* ------------------------------------------------------------ 选择 / 切换项目 */

function showProjectPicker() {
    leaveFullscreen();
    const box = $('project-pick-list');
    box.innerHTML = '';
    const me = state.me;
    const list = (me && me.projects) || [];
    const isAdmin = !!(me && me.isAdmin);
    const empty = $('project-pick-empty');
    if (!list.length) {
        // 全新部署时一个项目都还没有：管理员要能直接去建，别把人关在这个弹窗里
        empty.textContent = isAdmin
            ? '还没有任何项目。点「去创建项目」新建一个，再回来把仓库和分支绑上去。'
            : '还没有可进入的项目。请联系系统管理员把你绑定到某个项目。';
    }
    empty.classList.toggle('hidden', list.length > 0);
    $('project-pick-create').classList.toggle('hidden', !isAdmin);
    list.forEach(function (p) {
        const b = document.createElement('button');
        b.className = 'project-pick';
        b.innerHTML = '<span class="t">' + escapeHtml(p.displayName) + '</span>' +
            '<span class="hint mono">' + escapeHtml(p.projectKey) + '</span>';
        b.addEventListener('click', function () { pickProject(p.id); });
        box.appendChild(b);
    });
    $('project-mask').classList.remove('hidden');
}

function hideProjectPicker() {
    $('project-mask').classList.add('hidden');
}

/** 关掉选项目弹窗：没有项目时也得让人能去别的页签（否则全新部署会被卡死在这一屏）。 */
function closeProjectPicker() {
    hideProjectPicker();
}

/** 从「选择项目」直接跳到建项目：只有系统管理员看得到这个按钮。 */
function gotoCreateProject() {
    hideProjectPicker();
    switchTab('projects');
    openProjectDialog(null);
}

async function pickProject(id) {
    try {
        const me = await api('POST', '/api/auth/project', { projectId: id });
        const changed = !state.me || !state.me.currentProject || state.me.currentProject.id !== id;
        state.me = me;
        hideProjectPicker();
        applyUser();
        if (changed) {
            // 换了项目：会话、附件、聊天区都属于上一个项目，全部作废重来（搜索关键字也一起清掉）
            state.sessionKey = null;
            state.attachments = [];
            state.sessions = [];
            clearSessionSearch();
            const box = $('messages');
            if (box) { box.innerHTML = ''; }
            renderAttachments();
        }
        await boot();
        toast('已进入项目：' + (me.currentProject ? me.currentProject.displayName : ''), 'ok');
    } catch (e) {
        toast('进入项目失败：' + e.message, 'err');
    }
}

async function switchProject(id) {
    if (state.asking) {
        toast('分析进行中，等它结束再切换项目', 'err');
        renderProjectSwitch();
        return;
    }
    if (!id) {
        // 选到了「请选择项目…」这一项：直接弹选择框
        renderProjectSwitch();
        showProjectPicker();
        return;
    }
    await pickProject(parseInt(id, 10));
}

/* ------------------------------------------------------------ 身份与页签可见性 */

function applyUser() {
    const me = state.me;
    const roles = ((me && me.roles) || []).map(function (r) { return r.name; });
    $('whoami').textContent = me ? (me.displayName || me.username) : '';
    const roleEl = $('whoami-roles');
    roleEl.textContent = roles.join(' · ');
    roleEl.classList.toggle('hidden', !roles.length);
    const isAdmin = !!(me && me.isAdmin);
    $('whoami-admin').classList.toggle('hidden', !isAdmin);
    // 只有系统管理员看得到这些页签
    ['tab-users-btn', 'tab-online-btn', 'tab-repos-btn', 'tab-models-btn', 'tab-codeguard-btn', 'tab-admin-btn', 'tab-audit-btn', 'tab-stats-btn'].forEach(function (id) {
        const el = $(id);
        if (el) { el.classList.toggle('hidden', !isAdmin); }
    });
    if ($('btn-new-project')) { $('btn-new-project').classList.toggle('hidden', !isAdmin); }
    renderProjectSwitch();

    const allowed = ['ask', 'projects', 'workspace'];
    if (isAdmin) { allowed.push('users', 'online', 'repos', 'models', 'codeguard', 'admin', 'audit', 'stats'); }
    const cur = document.querySelector('nav.tabs button.active');
    if (cur && allowed.indexOf(cur.dataset.tab) < 0) { switchTab('ask'); }

    // 登录态已经有了，开始报"我还在"（已经在报就什么都不做）
    startPresenceHeartbeat();
}

function renderProjectSwitch() {
    const sel = $('project-switch');
    const box = $('project-switch-box');
    const me = state.me;
    if (!sel || !box) { return; }
    if (!me) {
        box.classList.add('hidden');
        sel.innerHTML = '';
        return;
    }
    // 一个项目都没有时也把选择器露出来，好让人知道去哪建/找管理员绑
    box.classList.remove('hidden');
    sel.innerHTML = '';
    const projects = me.projects || [];
    if (!projects.length) {
        const o = document.createElement('option');
        o.value = '';
        o.textContent = me.isAdmin ? '还没有项目（去「项目与分支」新建）' : '没有被绑定任何项目';
        sel.appendChild(o);
        sel.disabled = true;
        return;
    }
    sel.disabled = false;
    if (!me.currentProject) {
        const o = document.createElement('option');
        o.value = '';
        o.textContent = '请选择项目…';
        o.selected = true;
        sel.appendChild(o);
    }
    projects.forEach(function (p) {
        const o = document.createElement('option');
        o.value = p.id;
        o.textContent = p.displayName;
        if (me.currentProject && p.id === me.currentProject.id) { o.selected = true; }
        sel.appendChild(o);
    });
}

/* ============================================================ 标签页 */

function switchTab(tab) {
    if (tab !== 'ask') { leaveFullscreen(); }
    document.querySelectorAll('nav.tabs button').forEach(function (b) {
        b.classList.toggle('active', b.dataset.tab === tab);
    });
    ['repos', 'ask', 'models', 'workspace', 'admin', 'audit', 'stats', 'projects', 'users', 'online', 'codeguard'].forEach(function (t) {
        $('tab-' + t).classList.toggle('hidden', t !== tab);
    });
    if (tab === 'workspace') { loadWorkspace(); }
    if (tab === 'admin') { loadAdminWorkspace(); }
    if (tab === 'audit') { loadAudit(); }
    if (tab === 'stats') { loadStats(); }
    if (tab === 'models') { loadModels(); }
    if (tab === 'codeguard') { loadCodeGuard(); }
    if (tab === 'repos') { loadProjects(); }
    if (tab === 'projects') { loadProjectAdmin(); }
    if (tab === 'users') { loadUsers(); }
    if (tab === 'online') { loadOnline(); startOnlineRefresh(); } else { stopOnlineRefresh(); }
}

document.querySelectorAll('nav.tabs button').forEach(function (btn) {
    btn.addEventListener('click', function () { switchTab(btn.dataset.tab); });
});

/* ============================================================ 问答配置折叠 / 全屏看回答 */

/** 分支弹层：点右上角那颗分支图标展开，点别处 / 再点一次 / Esc 收起。 */
function toggleBranchPop(force) {
    const box = $('branch-pop');
    if (!box) { return; }
    const show = typeof force === 'boolean' ? force : box.classList.contains('hidden');
    closePopovers();
    box.classList.toggle('hidden', !show);
    const btn = $('btn-branch');
    if (btn) { btn.setAttribute('aria-expanded', show ? 'true' : 'false'); }
    if (show) { renderBranchChips(); }
}

/** 问答配置浮层：默认收起，点输入框右下角那颗「问答配置」展开；点别处 / 再点一次 / Esc 收起
 *  （原先它是消息区上面那条可折叠的配置栏，现在挪到了输入框右下角 —— 见 index.html 的 .cfg-wrap）。 */
function toggleAskSetup(force) {
    const box = $('ask-setup');
    if (!box) { return; }
    const show = typeof force === 'boolean' ? force : box.classList.contains('hidden');
    closePopovers();
    box.classList.toggle('hidden', !show);
    const btn = $('btn-ask-cfg');
    if (btn) { btn.setAttribute('aria-expanded', show ? 'true' : 'false'); }
    if (show) { updateAskSummary(); }
}

/** 统一收起问答区的两个弹层，避免点「模型」又冒出「分支」。 */
function closePopovers() {
    ['ask-setup', 'branch-pop'].forEach(function (id) {
        const box = $(id);
        if (box) { box.classList.add('hidden'); }
    });
    ['btn-ask-cfg', 'btn-branch'].forEach(function (id) {
        const btn = $(id);
        if (btn) { btn.setAttribute('aria-expanded', 'false'); }
    });
}

/**
 * 那颗「模型 · 思考级别」按钮的字面：从两个下拉框现读，改了模型 / 思考级别就刷一下。
 *
 * <p>用户要的是"直接显示模型名，然后思考等级就好了…不要很复杂"，所以**那颗按钮上就是这两样**，
 * 不再写「问答配置」四个字、浮层里也不再单独放一行摘要；分支不进按钮，只放进它的 `title`
 * （浮层里仍然能选分支）。思考级别的选项文案是"中（默认）"这种，取"（"前面那段当短名。
 */
function updateAskSummary() {
    const el = $('cfg-label');
    if (!el) { return; }
    const msel = $('model-select');
    const tsel = $('thinking-select');
    const short = function (sel) {
        if (!sel || sel.selectedIndex < 0) { return ''; }
        return sel.options[sel.selectedIndex].textContent.split('（')[0].trim();
    };
    const mtext = msel && msel.value ? short(msel) : '未配置模型';
    el.textContent = [mtext, short(tsel)].filter(Boolean).join(' · ');
    const btn = $('btn-ask-cfg');
    if (!btn) { return; }
    btn.title = '切换 AI 模型 / 思考级别';
}

/* ------------------------------------------------------------ 提问输入区折叠 */

/**
 * 折叠 / 展开提问输入区（那条框：问题、附件、上传日志与那颗圆按钮）。
 *
 * <p>回答很长时这块占的高度很值钱，折起来只剩框里那一行（双箭头 + 摘要 + 右下角那几颗）；
 * 展开态是默认值，状态只放在 `state` 里（刷新页面回到展开，不做持久化）。
 */
function toggleAskbox(force) {
    state.askboxCollapsed = typeof force === 'boolean' ? force : !state.askboxCollapsed;
    syncAskbox();
}

/**
 * 同步折叠态、那颗小箭头与那一行摘要。
 *
 * <p>折叠开关是框右上角那颗轻量图标（`#btn-collapse`）：收起后框里只剩"图标 + 摘要 + 右下角那几颗"，
 * 圆按钮**留在这一行上**，所以折起来照样停得掉 —— 不需要再单独留一颗「停止」。
 * 收起时隐藏哪几样由 CSS 的 `.askbox.collapsed` 说了算（这里只切类）。
 */
function syncAskbox() {
    const box = $('askbox');
    if (!box) { return; }
    const collapsed = !!state.askboxCollapsed;
    box.classList.toggle('collapsed', collapsed);
    const btn = $('btn-collapse');
    if (btn) {
        const label = collapsed ? '展开提问输入区' : '收起提问输入区（只留这一行）';
        btn.title = label;
        btn.setAttribute('aria-label', label);
    }
    updateAskboxSummary();
}

/** 折叠态那一行摘要：正在分析 / 输入框里还留着的问题 / 附件数（展开态留空，不跟下面重复）。 */
function updateAskboxSummary() {
    const el = $('askbox-sum');
    if (!el) { return; }
    if (!state.askboxCollapsed) {
        el.textContent = '';
        return;
    }
    if (state.asking) {
        el.textContent = '正在分析…';
        return;
    }
    const q = $('question');
    const text = q ? q.value.trim().replace(/\s+/g, ' ') : '';
    const parts = [text ? (text.length > 40 ? text.slice(0, 40) + '…' : text) : '还没填问题'];
    if (state.attachments.length) { parts.push('附件 ' + state.attachments.length + ' 个'); }
    el.textContent = parts.join(' · ');
}

/** 铺满看问答：把面板铺满**浏览器内容区**，不调浏览器原生全屏 API。
    原生全屏（requestFullscreen）会把浏览器页签、地址栏和系统任务栏一起吞掉 —— 想切个页签、
    瞄一眼别的窗口都得先退出全屏，多出来的那几十像素不值这个代价（用户为此提过意见）。
    要连任务栏一起藏起来的"真·满屏"，按浏览器自带的 F11 就是（再按一次退出），平台不代劳。 */
function toggleFullscreen() {
    const el = $('ask-panel');
    if (!el) { return; }
    setPanelFull(!el.classList.contains('panel-full'));
}

/** 铺满视口：position:fixed 铺满浏览器内容区（z-index 低于各弹窗，弹窗仍能盖上来）。 */
function setPanelFull(on) {
    const el = $('ask-panel');
    if (!el) { return; }
    el.classList.toggle('panel-full', on);
    syncFullscreenButton();
}

/** 右上角那颗全屏图标的形态跟着铺满状态走：铺满时挂 .active 染主色、说法换成"退出全屏"。
 *  按钮里只有一颗图标，所以不能再往 textContent 里写文案 —— 那会把图标抹掉。 */
function syncFullscreenButton() {
    const el = $('ask-panel');
    const btn = $('btn-fullscreen');
    if (!el || !btn) { return; }
    const on = el.classList.contains('panel-full');
    btn.classList.toggle('active', on);
    btn.setAttribute('aria-label', on ? '退出全屏' : '全屏');
    btn.title = on ? '退出全屏（Esc）'
        : '铺满浏览器窗口看回答（页签与任务栏照旧可见，Esc 退出；要连任务栏一起藏起来按 F11）';
}

/** 登录 / 改密 / 项目选择弹窗都在铺满层外面：要弹它们就先退出铺满，否则用户看不见。 */
function leaveFullscreen() {
    const el = $('ask-panel');
    if (el && el.classList.contains('panel-full')) { el.classList.remove('panel-full'); }
    syncFullscreenButton();
}

/* ============================================================ 仓库 */

/** 仓库注册表：登记 GitLab 地址与凭据，只有系统管理员能改。 */
async function loadProjects() {
    state.repos = await api('GET', '/api/repos');
    const grid = $('repo-grid');
    grid.innerHTML = '';
    if (!state.repos.length) {
        grid.innerHTML = '<div class="empty">还没有登记任何仓库，点右上角「新增仓库」开始。</div>';
        return;
    }
    state.repos.forEach(function (p) {
        grid.appendChild(renderRepoCard(p));
    });
}

function cssEscape(s) {
    return String(s).replace(/["\\]/g, '\\$&');
}

/** 仓库卡片顶部的状态徽标：未配置 → 未拉取 → 已拉取。 */
function repoStateBadge(p) {
    if (!p.enabled) { return '<span class="badge err">已停用</span>'; }
    if (!p.repoUrl) { return '<span class="badge warn">未配置</span>'; }
    if (!p.mirrorReady) { return '<span class="badge warn">未拉取</span>'; }
    return '<span class="badge ok">已拉取</span>';
}

function renderRepoCard(p) {
    const isAdmin = !!(state.me && state.me.isAdmin);
    const card = document.createElement('div');
    card.className = 'repo-card';
    card.dataset.key = p.projectKey;

    const head =
        '<div class="repo-head">' +
        '  <span class="name">' + escapeHtml(p.displayName) + '</span>' +
        '  <span class="repo-key">' + escapeHtml(p.projectKey) + '</span>' +
        '  <div class="spacer"></div>' +
        repoStateBadge(p) +
        (isAdmin ? '<button class="btn sm" data-act="edit">配置</button>' : '') +
        (isAdmin ? '<button class="btn sm danger" data-act="del">删除</button>' : '') +
        '</div>';

    let body;
    if (!p.repoUrl) {
        body =
            '<div class="repo-body">' +
            '  <div class="repo-empty">' +
            '    <div class="t">还没有配置 GitLab 仓库地址</div>' +
            '    <div class="hint">' + (isAdmin
                    ? '点「配置」，填上仓库地址、拉取账号和 Access Token 就能用。'
                    : 'GitLab 地址由系统管理员统一配置。') + '</div>' +
            (isAdmin ? '    <button class="btn primary" data-act="edit">配置仓库</button>' : '') +
            '  </div>' +
            '</div>';
    } else {
        body =
            '<div class="repo-body">' +
            '  <div class="repo-url" title="' + escapeHtml(p.repoUrl) + '">' + escapeHtml(p.repoUrl) + '</div>' +
            '  <div class="repo-actions">' +
            '    <button class="btn" data-act="sync">拉取最新代码</button>' +
            '    <input type="search" data-role="search" placeholder="搜索分支，例如 dev、release/1.0">' +
            '  </div>' +
            '  <div class="branch-list" data-role="list"><div class="empty">点「拉取最新代码」拉取本地镜像，然后可以在这里查看分支</div></div>' +
            '  <div class="repo-status" data-role="status">' + escapeHtml(p.lastSyncMessage || '尚未同步') + '</div>' +
            '</div>';
    }
    card.innerHTML = head + body;

    card.querySelectorAll('[data-act="edit"]').forEach(function (b) {
        b.addEventListener('click', function () { openRepoDialog(p); });
    });
    const delBtn = card.querySelector('[data-act="del"]');
    if (delBtn) {
        delBtn.addEventListener('click', function () { deleteRepo(p); });
    }
    const syncBtn = card.querySelector('[data-act="sync"]');
    if (syncBtn) {
        syncBtn.addEventListener('click', function () { syncProject(p); });
    }
    const search = card.querySelector('[data-role="search"]');
    if (search) {
        let timer = null;
        search.addEventListener('input', function () {
            if (timer) { clearTimeout(timer); }
            timer = setTimeout(function () { loadBranches(p.projectKey, search.value); }, 250);
        });
        search.addEventListener('focus', function () {
            if (!card.querySelector('.branch-item')) { loadBranches(p.projectKey, ''); }
        });
    }
    return card;
}

function repoCard(key) {
    return document.querySelector('.repo-card[data-key="' + cssEscape(key) + '"]');
}

async function syncProject(p) {
    const card = repoCard(p.projectKey);
    const statusEl = card.querySelector('[data-role="status"]');
    statusEl.innerHTML = '<span class="spinner"></span> 正在拉取代码（首次克隆可能较慢）…';
    try {
        const r = await api('POST', '/api/repos/' + p.id + '/sync');
        statusEl.textContent = r.message;
        toast(p.displayName + '：' + r.message, 'ok');
        await loadBranches(p.projectKey, '');
        p.mirrorReady = true;
    } catch (e) {
        statusEl.textContent = '拉取失败：' + e.message;
        toast('拉取失败：' + e.message, 'err');
    }
}

async function loadBranches(key, keyword) {
    const card = repoCard(key);
    if (!card) { return; }
    const listEl = card.querySelector('[data-role="list"]');
    listEl.innerHTML = '<div class="empty"><span class="spinner"></span> 加载分支…</div>';
    try {
        const r = await api('GET', '/api/repos/' + key + '/branches?limit=80&keyword=' + encodeURIComponent(keyword || ''));
        if (!r.hasLocalMirror) {
            listEl.innerHTML = '<div class="empty">本地还没有这个仓库的镜像，请先点「拉取最新代码」</div>';
            return;
        }
        if (!r.items.length) {
            listEl.innerHTML = '<div class="empty">没有匹配的分支</div>';
            return;
        }
        listEl.innerHTML = '';
        r.items.forEach(function (b) {
            const item = document.createElement('div');
            item.className = 'branch-item';
            item.dataset.project = key;
            item.dataset.branch = b.name;
            item.innerHTML = '<span class="bname">' + escapeHtml(b.name) + '</span>' +
                (b.defaultBranch ? '<span class="badge">默认</span>' : '') +
                '<span class="bmeta">' + escapeHtml(b.commitId || '') + ' ' + escapeHtml(b.subject || '') + '</span>';
            listEl.appendChild(item);
        });
    } catch (e) {
        listEl.innerHTML = '<div class="empty">加载失败：' + escapeHtml(e.message) + '</div>';
    }
}

/* ============================================================ 仓库配置弹窗 */

function openRepoDialog(p) {
    $('repo-dialog-title').textContent = p ? ('配置 ' + p.displayName) : '新增仓库';
    $('r-id').value = p ? p.id : '';
    $('r-key').value = p ? p.projectKey : '';
    $('r-name').value = p ? p.displayName : '';
    $('r-url').value = p ? (p.repoUrl || '') : '';
    $('r-user').value = p ? (p.username || '') : 'lihua';
    $('r-pass').value = '';
    $('r-branch').value = p ? (p.defaultBranch || '') : 'master';
    $('r-order').value = p ? (p.sortOrder || 1) : 1;
    $('r-enabled').checked = p ? !!p.enabled : true;
    $('repo-mask').classList.remove('hidden');
}

function closeRepoDialog() {
    $('repo-mask').classList.add('hidden');
}

async function saveRepo() {
    const body = {
        id: $('r-id').value || null,
        projectKey: $('r-key').value.trim(),
        displayName: $('r-name').value.trim(),
        repoUrl: $('r-url').value.trim(),
        username: $('r-user').value.trim(),
        password: $('r-pass').value,
        defaultBranch: $('r-branch').value.trim(),
        sortOrder: parseInt($('r-order').value || '1', 10),
        enabled: $('r-enabled').checked
    };
    try {
        const r = await api('POST', '/api/repos', body);
        closeRepoDialog();
        if (r && r.warning) {
            toast(r.warning, 'err');
        } else {
            toast('已保存', 'ok');
        }
        await loadProjects();
        await loadProjectAdmin();
    } catch (e) {
        toast('保存失败：' + e.message, 'err');
    }
}

async function deleteRepo(p) {
    if (!confirm('删除仓库「' + p.displayName + '」的登记信息？（本地镜像也会一并删除）')) { return; }
    try {
        const r = await api('DELETE', '/api/repos/' + p.id);
        toast(r.message || '已删除', 'ok');
        await loadProjects();
        await loadProjectAdmin();
    } catch (e) {
        toast('删除失败：' + e.message, 'err');
    }
}

/* ============================================================ 分支选择条（智能问答） */

/** 拉当前项目绑定的仓库与允许分支：进入项目后，下拉里只有本项目允许的分支。 */
async function loadProjectOverview() {
    try {
        state.overview = await api('GET', '/api/project/overview');
    } catch (e) {
        state.overview = null;
        toast('加载项目分支配置失败：' + e.message, 'err');
        renderBranchChips();
        return;
    }
    state.branches = {};
    (state.overview.repos || []).forEach(function (r) {
        state.branches[r.repoKey] = r.currentBranch || r.defaultBranch
            || ((r.allowedBranches && r.allowedBranches[0]) || '');
    });
    renderBranchChips();
    // 进入项目就先把"代码是不是最新"算一次（只读 mirror ref 与工作副本 HEAD，不发网络请求）
    loadFreshness();
}

/** 在智能问答页切换分支：先拉最新代码，再切到本项目的共享副本。 */
async function selectAskBranch(r, branch) {
    if (state.asking) {
        toast('分析进行中，等它结束再切换分支', 'err');
        renderBranchChips();
        return;
    }
    if (!branch || branch === r.currentBranch) { return; }
    state.branchSwitching[r.repoKey] = branch;
    renderBranchChips();
    try {
        const res = await api('POST', '/api/project/repo/' + r.repoKey + '/select', { branch: branch });
        r.currentBranch = branch;
        state.branches[r.repoKey] = branch;
        if (state.overview) { state.overview.sizeText = res.sizeText || state.overview.sizeText; }
        toast(r.displayName + ' 已切换到 ' + branch, 'ok');
    } catch (e) {
        toast('切换失败：' + e.message, 'err');
    } finally {
        delete state.branchSwitching[r.repoKey];
    }
    renderBranchChips();
    loadFreshness();
}

/** 输入框上方那行告示的默认文案（落后时被替换成告警，刷新回来后要还原） */
const COMPOSER_HINT_DEFAULT = '只读分析 · Ctrl+Enter 发送';
const COMPOSER_HINT_TITLE = '分析过程只读取代码，不会修改、提交或打包任何代码。结论请由开发人员人工评审后再落地。';

/**
 * 刷新「代码是不是最新」的状态（ADR 0018）。
 *
 * <p>服务端只读 mirror 的 ref 与工作副本 HEAD，不发网络请求，所以进入项目、切分支、提问结束、
 * 手动拉取之后都可以放心各调一次。读失败只把按钮染红（点一下就是重试），不弹 toast —— 它是旁路状态。
 */
async function loadFreshness() {
    try {
        state.freshness = await api('GET', '/api/workspace/freshness');
        state.freshnessError = false;
    } catch (e) {
        state.freshness = null;
        state.freshnessError = true;
    }
    renderFreshness();
}

/** 把新鲜度摊到同步按钮、分支弹层与输入框告示上（三处口径一致：多仓库取最坏值）。 */
function renderFreshness() {
    const f = state.freshness;
    const btn = $('btn-sync-code');
    if (btn) {
        ['st-latest', 'st-stale', 'st-error', 'st-missing', 'st-unknown'].forEach(function (c) {
            btn.classList.remove(c);
        });
        if (state.freshnessError) {
            btn.classList.add('st-error');
            btn.title = '读取代码版本失败，点击重新拉取';
        } else {
            btn.classList.add('st-' + ((f && f.state) || 'unknown'));
            btn.title = freshnessSummary(f);
        }
    }
    const box = $('branch-fresh');
    if (box) {
        box.innerHTML = ((f && f.repos) || []).map(function (r) {
            const st = r.state || 'unknown';
            const label = st === 'stale' ? '落后' : (st === 'latest' ? '最新'
                : (st === 'missing' ? '未建立' : '未知'));
            const head = (r.localHead || '—') + (st === 'stale' && r.remoteHead ? ' → ' + r.remoteHead : '');
            return '<div class="fr st-' + st + '"><span class="dot"></span>'
                + '<b>' + escapeHtml(r.displayName || r.repoKey) + '</b>'
                + '<span>' + escapeHtml(r.branch || '—') + '</span>'
                + '<span class="mono">' + escapeHtml(head) + '</span>'
                + '<span>' + escapeHtml(label)
                + (st === 'latest' && r.updatedAt ? ' · ' + agoText(r.updatedAt) : '') + '</span>'
                + '</div>';
        }).join('');
    }
    const hint = $('composer-hint');
    if (hint) {
        const stale = (!state.freshnessError && f && f.state === 'stale')
            ? (f.repos || []).filter(function (r) { return r.state === 'stale'; })
            : [];
        if (stale.length) {
            hint.classList.add('stale');
            // 只写"哪几个仓库旧了"，具体 sha 放 title：这行是 nowrap，写太长会把右边几颗按钮挤走
            hint.textContent = '只读分析 · 代码不是最新（' + stale.map(function (r) {
                return (r.displayName || r.repoKey);
            }).join('、') + '），点右下角同步';
            hint.title = stale.map(function (r) {
                return (r.displayName || r.repoKey) + '：本地 ' + (r.localHead || '?')
                    + ' / 远端 ' + (r.remoteHead || '?');
            }).join('；');
        } else {
            hint.classList.remove('stale');
            hint.textContent = COMPOSER_HINT_DEFAULT;
            hint.title = COMPOSER_HINT_TITLE;
        }
    }
}

/** 同步按钮的悬浮说明：把"本地 / 远端"两个短提交都写出来，不用点开分支弹层。 */
function freshnessSummary(f) {
    const repos = (f && f.repos) || [];
    if (!repos.length) { return '代码版本未知'; }
    if (f.state === 'stale') {
        const s = repos.filter(function (r) { return r.state === 'stale'; }).map(function (r) {
            return (r.displayName || r.repoKey) + ' 本地 ' + (r.localHead || '?')
                + ' / 远端 ' + (r.remoteHead || '?');
        });
        return '落后于远端 · ' + s.join('；') + '，点击拉取';
    }
    if (f.state === 'latest') {
        return '已是最新 · ' + repos.map(function (r) {
            return (r.displayName || r.repoKey) + ' ' + (r.localHead || '?');
        }).join('、');
    }
    if (f.state === 'missing') { return '还没有代码副本（首次提问时会自动拉取）'; }
    return '代码版本未知（镜像还没同步过或读不出分支）';
}

/** 相对时间：分支弹层里显示"最近一次对齐/读取是多久以前"。 */
function agoText(ms) {
    if (!ms) { return ''; }
    const s = Math.max(0, Math.round((Date.now() - ms) / 1000));
    if (s < 60) { return '刚刚'; }
    if (s < 3600) { return Math.round(s / 60) + ' 分钟前'; }
    if (s < 86400) { return Math.round(s / 3600) + ' 小时前'; }
    return Math.round(s / 86400) + ' 天前';
}

/**
 * 手动拉取代码：把本项目绑定的仓库都从 GitLab 拉一次，并把共享代码副本硬对齐到最新提交。
 *
 * <p>提问本身只保证本地镜像是最新的（工作副本沿用现有那份），所以想让「现在这份代码」也是最新的，
 * 就点这个按钮；点完之后下一次提问读到的就是最新代码。
 */
async function syncCode() {
    if (state.syncing) { return; }
    if (state.asking) {
        toast('分析进行中，等它结束再拉取代码', 'err');
        return;
    }
    const btn = $('btn-sync-code');
    state.syncing = true;
    if (btn) { btn.disabled = true; btn.classList.add('syncing'); }
    toast('正在从 GitLab 拉取最新代码，第一次可能要等一会儿…');
    try {
        const r = await api('POST', '/api/project/sync');
        const list = (r && r.repos) || [];
        if (!list.length) {
            toast((r && r.message) || '本项目没有需要拉取的仓库', 'err');
        }
        list.forEach(function (item) {
            const name = item.displayName || item.repoKey;
            if (item.ok) {
                toast(name + ' 已更新到最新' + (item.head ? '：' + item.head : ''), 'ok');
            } else if (item.skipped) {
                toast(name + ' 跳过：' + (item.message || ''), '');
            } else {
                toast(name + ' 拉取失败：' + (item.message || ''), 'err');
            }
        });
        await loadProjectOverview();
    } catch (e) {
        state.freshnessError = true;
        renderFreshness();
        toast('拉取代码失败：' + e.message, 'err');
    } finally {
        state.syncing = false;
        if (btn) { btn.disabled = false; btn.classList.remove('syncing'); }
    }
}

function renderBranchChips() {
    const box = $('branch-chips');
    if (!box) { return; }
    box.innerHTML = '';
    const ov = state.overview;
    if (!ov) {
        box.innerHTML = '<span class="hint">'
            + (state.me && !state.me.currentProject
                ? '还没有进入任何项目。请在右上角选择项目；如果是全新部署，先到「项目与分支」创建一个。'
                : '正在加载项目分支配置…')
            + '</span>';
        updateAskSummary();
        return;
    }
    const repos = ov.repos || [];
    if (!repos.length) {
        box.innerHTML = '<span class="hint">这个项目还没有绑定仓库与分支，请让系统管理员到「项目与分支」里配置。</span>';
        updateAskSummary();
        return;
    }
    repos.forEach(function (r) {
        const cur = state.branches[r.repoKey] || '';
        const switching = state.branchSwitching[r.repoKey];
        const allowed = r.allowedBranches || [];
        const wrap = document.createElement('span');
        wrap.className = 'chip-pick' + (cur ? '' : ' chip-pick-none');
        const label = document.createElement('span');
        label.className = 'chip-pick-label';
        label.textContent = r.displayName;
        const sel = document.createElement('select');
        sel.className = 'chip-pick-select';
        sel.dataset.repo = r.repoKey;
        if (!allowed.length) {
            sel.innerHTML = '<option value="">（未绑定分支）</option>';
            sel.disabled = true;
        } else {
            allowed.forEach(function (name) {
                const o = document.createElement('option');
                o.value = name;
                o.textContent = name + (name === r.defaultBranch ? '（默认）' : '');
                if (name === cur) { o.selected = true; }
                sel.appendChild(o);
            });
            sel.addEventListener('change', function () { selectAskBranch(r, sel.value); });
        }
        wrap.appendChild(label);
        wrap.appendChild(sel);
        if (switching) {
            sel.disabled = true;
            const spin = document.createElement('span');
            spin.className = 'spinner';
            spin.style.marginLeft = '6px';
            wrap.appendChild(spin);
            const tip = document.createElement('span');
            tip.className = 'hint';
            tip.style.fontSize = '12px';
            tip.textContent = '切换中…';
            wrap.appendChild(tip);
        }
        box.appendChild(wrap);
    });
    updateAskSummary();
}

/* ============================================================ 代码防套取配置（仅系统管理员） */

/**
 * 读当前配置并填表。
 *
 * <p>这些参数存在服务端库里（不再放 application.yml），保存后立即生效、不用重启服务。
 */
async function loadCodeGuard() {
    const status = $('cg-status');
    if (status) { status.textContent = '正在加载…'; }
    let data;
    try {
        data = await api('GET', '/api/admin/code-guard');
    } catch (e) {
        if (status) { status.textContent = '加载失败：' + e.message; }
        return;
    }
    state.codeGuardDefaults = data.defaults || null;
    state.codeGuardLimits = data.limits || null;
    // 上限写进输入框的 max：浏览器先拦一道，服务端保存时会再校验一次
    const map = { 'cg-lines-per-ask': 'linesPerAsk', 'cg-lines-per-day': 'linesPerDay',
        'cg-asks': 'asksPer10Min', 'cg-files': 'filesPer10Min', 'cg-block': 'blockMinutes' };
    Object.keys(map).forEach(function (id) {
        const el = $(id);
        if (el && state.codeGuardLimits && state.codeGuardLimits[map[id]] !== undefined) {
            el.max = state.codeGuardLimits[map[id]];
        }
    });
    applyCodeGuardForm(data.settings);
    if (status) { status.textContent = data.lastChange || ''; }
}

/** 把一份配置写进表单。 */
function applyCodeGuardForm(s) {
    if (!s) { return; }
    $('cg-enabled').checked = s.enabled !== false;
    $('cg-lines-per-ask').value = s.linesPerAsk;
    $('cg-lines-per-day').value = s.linesPerDay;
    $('cg-asks').value = s.asksPer10Min;
    $('cg-files').value = s.filesPer10Min;
    $('cg-block').value = s.blockMinutes;
    updateCodeGuardWarn();
}

/** 总开关关掉时把红色提示显出来。 */
function updateCodeGuardWarn() {
    const el = $('cg-off-warn');
    const cb = $('cg-enabled');
    if (el && cb) { el.classList.toggle('hidden', cb.checked); }
}

/** 把表单填成推荐值（还要点「保存」才生效）。 */
function resetCodeGuardDefaults() {
    const d = state.codeGuardDefaults;
    if (!d) { toast('还没取到推荐值，先点一下「刷新」', 'err'); return; }
    if (!confirm('把表单恢复成推荐值？\n\n总开关：开\n单次上限：' + d.linesPerAsk + ' 行\n每天额度：'
            + d.linesPerDay + ' 行\n10 分钟提问：' + d.asksPer10Min + ' 次\n10 分钟精读：'
            + d.filesPer10Min + ' 个文件\n熔断时长：' + d.blockMinutes + ' 分钟\n\n注意：填进去后还要点「保存」才会生效。')) {
        return;
    }
    applyCodeGuardForm(d);
    toast('已填入推荐值，确认无误后点「保存」', 'ok');
}

/** 保存配置。校验不过服务端会返回中文原因，直接弹出来。 */
async function saveCodeGuard() {
    const payload = {
        enabled: !!$('cg-enabled').checked,
        linesPerAsk: parseInt($('cg-lines-per-ask').value, 10),
        linesPerDay: parseInt($('cg-lines-per-day').value, 10),
        asksPer10Min: parseInt($('cg-asks').value, 10),
        filesPer10Min: parseInt($('cg-files').value, 10),
        blockMinutes: parseInt($('cg-block').value, 10)
    };
    const bad = Object.keys(payload).filter(function (k) {
        return k !== 'enabled' && !(payload[k] >= 0);
    });
    if (bad.length) {
        toast('有必填项没填、或填的不是有效数字（0 表示不限制）', 'err');
        return;
    }
    const btn = $('btn-codeguard-save');
    if (btn) { btn.disabled = true; }
    try {
        const r = await api('POST', '/api/admin/code-guard', payload);
        applyCodeGuardForm(r.settings);
        toast(r.message || '已保存', 'ok');
        await loadCodeGuard();
    } catch (e) {
        toast('保存失败：' + e.message, 'err');
    } finally {
        if (btn) { btn.disabled = false; }
    }
}

/* ============================================================ 项目成员
 *
 * 权限与「绑定仓库/分支」一致：系统管理员管任何项目，项目经理只管自己参与的项目。
 * 服务端还会再拦两条：改不了系统管理员账号的绑定、项目经理不能把自己移出项目。
 */

/** 打开成员弹窗并拉最新名单。 */
async function openMemberDialog(projectId) {
    $('md-project-id').value = projectId;
    $('md-hint').textContent = '';
    $('md-members').innerHTML = '<div class="empty"><span class="spinner"></span> 正在读取成员名单…</div>';
    $('member-title').textContent = '项目成员';
    $('member-mask').classList.remove('hidden');
    await loadMembers();
}

function closeMemberDialog() {
    $('member-mask').classList.add('hidden');
}

/** 重新拉一次名单（加/减成员后也走这里，保证显示的是服务端的真实状态）。 */
async function loadMembers() {
    const projectId = $('md-project-id').value;
    if (!projectId) { return; }
    try {
        state.members = await api('GET', '/api/projects/' + projectId + '/members');
    } catch (e) {
        state.members = null;
        $('md-members').innerHTML = '<div class="empty">读取失败：' + escapeHtml(e.message) + '</div>';
        $('md-hint').textContent = '';
        return;
    }
    renderMembers();
}

function renderMembers() {
    const data = state.members;
    if (!data) { return; }
    $('member-title').textContent = '项目成员（' + data.projectName + '）';

    const members = data.members || [];
    let html;
    if (!members.length) {
        html = '<div class="empty">这个项目还没有成员，从下面选一个账号加进来。</div>';
    } else {
        html = '<table class="grid"><thead><tr>'
            + '<th style="width:150px">姓名</th>'
            + '<th style="width:130px">登录名</th>'
            + '<th>角色</th>'
            + '<th style="width:110px">操作</th>'
            + '</tr></thead><tbody>';
        members.forEach(function (m) {
            html += '<tr>'
                + '<td>' + escapeHtml(m.displayName)
                + (m.isSelf ? ' <span class="badge">我</span>' : '')
                + (m.isAdmin ? ' <span class="badge admin">管理员</span>' : '') + '</td>'
                + '<td class="mono" style="font-size:12px">' + escapeHtml(m.username) + '</td>'
                + '<td style="font-size:12px">' + escapeHtml(m.roleNames || '未分配') + '</td>'
                + '<td>' + (m.canRemove
                    ? '<button class="btn sm danger" data-remove="' + m.id + '" data-name="'
                        + escapeHtml(m.displayName) + '">移出</button>'
                    : '<span class="hint" style="font-size:12px" title="'
                        + escapeHtml(m.removeHint || '') + '">不可移出</span>')
                + '</td></tr>';
        });
        html += '</tbody></table>';
    }
    $('md-members').innerHTML = html;
    $('md-members').querySelectorAll('[data-remove]').forEach(function (b) {
        b.addEventListener('click', function () {
            removeMember(parseInt(b.dataset.remove, 10), b.dataset.name);
        });
    });

    // 候选下拉：已经在这个项目里、已停用、以及系统管理员都不在候选里（服务端过滤好的）
    const sel = $('md-candidate');
    const candidates = data.candidates || [];
    sel.innerHTML = '';
    if (!candidates.length) {
        const opt = document.createElement('option');
        opt.value = '';
        opt.textContent = '没有可加入的账号';
        sel.appendChild(opt);
        sel.disabled = true;
    } else {
        sel.disabled = false;
        candidates.forEach(function (c) {
            const opt = document.createElement('option');
            opt.value = c.id;
            opt.textContent = c.displayName + '（' + c.username + '）'
                + (c.roleNames ? ' · ' + c.roleNames : '');
            sel.appendChild(opt);
        });
    }
    $('md-hint').textContent = (data.isAdmin
        ? '你是系统管理员，可以调整任何项目的成员。'
        : '你是这个项目的项目经理，只能调整本项目的成员。')
        + ' 系统管理员账号不在名单管理范围内（他们本来就能访问全部项目）。';
}

async function addMember() {
    const projectId = $('md-project-id').value;
    const userId = $('md-candidate').value;
    if (!userId) { toast('没有可加入的账号', 'err'); return; }
    const name = $('md-candidate').selectedOptions.length
        ? $('md-candidate').selectedOptions[0].textContent : '';
    try {
        const r = await api('POST', '/api/projects/' + projectId + '/users', { userIds: [parseInt(userId, 10)] });
        toast((r && r.message) || ('已加入：' + name), 'ok');
        state.members = r;
        renderMembers();
        await refreshProjectCards();
    } catch (e) {
        toast('加入失败：' + e.message, 'err');
    }
}

async function removeMember(userId, name) {
    const projectId = $('md-project-id').value;
    if (!confirm('把「' + name + '」移出这个项目？\n\n移出后对方将无法进入本项目、看不到本项目的代码；'
            + '他在其他项目上的绑定不受影响。')) {
        return;
    }
    try {
        const r = await api('DELETE', '/api/projects/' + projectId + '/users/' + userId);
        toast((r && r.message) || '已移出', 'ok');
        state.members = r;
        renderMembers();
        await refreshProjectCards();
    } catch (e) {
        toast('移出失败：' + e.message, 'err');
    }
}

/** 项目卡片上的成员数要跟着变，静默刷新一下（失败不影响弹窗里的操作）。 */
async function refreshProjectCards() {
    try {
        await loadProjectAdmin();
    } catch (e) { /* ignore */ }
}

/* ============================================================ 模型配置 */

async function loadModels() {
    state.models = await api('GET', '/api/models');
    if (!state.meta.apiFormats.length) {
        state.meta = await api('GET', '/api/models/meta');
        fillSelect($('m-format'), state.meta.apiFormats);
    }
    renderModelRows();
    renderModelSelect();
}

function fillSelect(sel, items) {
    sel.innerHTML = '';
    items.forEach(function (it) {
        const o = document.createElement('option');
        o.value = it.value;
        // supported === false 表示内核不支持这种传输协议（Gemini / Ollama 的原生协议）。
        // 标灰并加后缀，而不是让人填完一整个表单再被拒。
        if (it.supported === false) {
            o.disabled = true;
            o.textContent = it.label + '（内核不支持，请改用 OpenAI 兼容端点）';
        } else {
            o.textContent = it.label;
        }
        sel.appendChild(o);
    });
}

function renderModelRows() {
    const tb = $('model-rows');
    tb.innerHTML = '';
    if (!state.models.length) {
        tb.innerHTML = '<tr><td colspan="7"><div class="empty">还没有模型配置。点右上角「新增模型」添加一个。</div></td></tr>';
        return;
    }
    state.models.forEach(function (m) {
        const tr = document.createElement('tr');
        tr.innerHTML =
            '<td>' + escapeHtml(m.name) + (m.isDefault ? ' <span class="badge">默认</span>' : '') +
            (m.enabled ? '' : ' <span class="badge err">停用</span>') + '</td>' +
            '<td class="mono" style="font-size:12px">' + escapeHtml(m.baseUrl) + '</td>' +
            '<td style="font-size:12px">' + escapeHtml(m.apiFormatLabel || m.apiFormat) + '</td>' +
            '<td class="mono" style="font-size:12px">' + escapeHtml(m.modelName) + '</td>' +
            '<td class="mono" style="font-size:12px">' + (m.apiKeyMasked ? escapeHtml(m.apiKeyMasked) : '<span class="hint">未设置</span>') + '</td>' +
            '<td style="font-size:12px">' + (m.lastTestResult
                ? (m.lastTestResult.indexOf('成功') === 0
                    ? '<span class="badge ok">成功</span>'
                    : '<span class="badge err">失败</span>')
                : '<span class="hint">未测试</span>') + '</td>' +
            '<td></td>';
        const actions = tr.lastElementChild;
        actions.appendChild(btn('测试', function () { testModel(m); }));
        actions.appendChild(btn('编辑', function () { openModelDialog(m); }));
        if (!m.isDefault) {
            actions.appendChild(btn('设为默认', async function () {
                await api('POST', '/api/models/' + m.id + '/default');
                await loadModels();
            }));
        }
        actions.appendChild(btn('删除', async function () {
            if (!confirm('确定删除模型「' + m.name + '」？')) { return; }
            await api('DELETE', '/api/models/' + m.id);
            await loadModels();
        }, 'danger'));
        tb.appendChild(tr);
    });
}

function btn(label, handler, cls) {
    const b = document.createElement('button');
    b.className = 'btn sm' + (cls ? ' ' + cls : '');
    b.textContent = label;
    b.style.marginRight = '4px';
    b.addEventListener('click', handler);
    return b;
}

function renderModelSelect() {
    const sel = $('model-select');
    const prev = sel.value;
    sel.innerHTML = '';
    const enabled = state.models.filter(function (m) { return m.enabled; });
    if (!enabled.length) {
        const o = document.createElement('option');
        o.value = '';
        o.textContent = '（还没有可用模型，请先到「模型配置」添加）';
        sel.appendChild(o);
        updateAskSummary();
        return;
    }
    enabled.forEach(function (m) {
        const o = document.createElement('option');
        o.value = m.id;
        o.textContent = m.name + ' · ' + m.modelName;
        sel.appendChild(o);
    });
    const def = enabled.find(function (m) { return m.isDefault; });
    sel.value = prev && enabled.some(function (m) { return String(m.id) === prev; })
        ? prev
        : (def ? String(def.id) : String(enabled[0].id));
    updateAskSummary();
}

function openModelDialog(m) {
    $('model-dialog-title').textContent = m ? ('编辑模型：' + m.name) : '新增模型';
    $('m-id').value = m ? m.id : '';
    $('m-name').value = m ? m.name : '';
    $('m-baseurl').value = m ? m.baseUrl : '';
    $('m-format').value = m ? m.apiFormat : 'OPENAI';
    $('m-model').value = m ? m.modelName : '';
    $('m-apikey').value = '';
    // 留空 = 交给内核回退值，所以 null/0 都回填成空字符串（别回填成 8192，那会让"留空"变成"写死"）
    $('m-maxtokens').value = (m && m.maxTokens) ? m.maxTokens : '';
    $('m-enabled').checked = m ? !!m.enabled : true;
    $('m-default').checked = m ? !!m.isDefault : !state.models.length;
    $('model-mask').classList.remove('hidden');
}

function closeModelDialog() {
    $('model-mask').classList.add('hidden');
}

async function saveModel() {
    const body = {
        id: $('m-id').value || null,
        name: $('m-name').value.trim(),
        baseUrl: $('m-baseurl').value.trim(),
        apiFormat: $('m-format').value,
        modelName: $('m-model').value.trim(),
        apiKey: $('m-apikey').value,
        maxTokens: $('m-maxtokens').value.trim() === '' ? null : parseInt($('m-maxtokens').value, 10),
        enabled: $('m-enabled').checked,
        isDefault: $('m-default').checked
    };
    try {
        await api('POST', '/api/models', body);
        closeModelDialog();
        toast('已保存，建议点「测试」验证一下连通性', 'ok');
        await loadModels();
    } catch (e) {
        toast('保存失败：' + e.message, 'err');
    }
}

async function testModel(m) {
    toast('正在测试「' + m.name + '」，最多等 60 秒…');
    try {
        // 连通性测试不需要思考：AUTO = 不下发任何推理档位、用提供方默认。
        // 比 OFF 更省（OFF 会被翻译成 off 这个档位值，只有声明了它的路由才认），也顺带验证"默认档位"这条路。
        const r = await api('POST', '/api/models/' + m.id + '/test', { thinkingLevel: 'AUTO' });
        if (r.success) {
            toast('连接成功（' + r.elapsedMs + 'ms）：' + r.reply, 'ok');
        } else {
            toast('测试失败：' + r.message, 'err');
        }
    } catch (e) {
        toast('测试失败：' + e.message, 'err');
    }
    await loadModels();
}

/* ============================================================ 会话与提问 */

async function newSession() {
    state.sessionKey = null;
    state.attachments = [];
    $('messages').innerHTML = '';
    renderAttachments();
    const r = await api('POST', '/api/sessions', {});
    state.sessionKey = r.sessionKey;
    // 新会话还没有标题，正在按标题搜索时它会一条都不匹配、看着像"没建成功"：把筛选让开
    clearSessionSearch();
    await loadSessions();
    toast('已新建会话', 'ok');
}

async function ensureSession() {
    if (state.sessionKey) { return state.sessionKey; }
    const r = await api('POST', '/api/sessions', {});
    state.sessionKey = r.sessionKey;
    return state.sessionKey;
}

/** 会话列表上显示的名字：还没提问过的会话服务端没有标题。 */
function sessionLabel(s) {
    return s.title || '新会话';
}

function onSessionSearchInput(value) {
    state.sessionSearch = String(value == null ? '' : value).trim();
    renderSessionList();
}

/** 清空搜索框与关键字（换项目 / 新建会话时用）。 */
function clearSessionSearch() {
    state.sessionSearch = '';
    const input = $('session-search');
    if (input) { input.value = ''; }
}

async function loadSessions() {
    state.sessions = await api('GET', '/api/sessions');
    renderSessionList();
}

/**
 * 渲染会话列表：按标题关键字过滤后逐行画出来。
 *
 * <p>过滤只做在前端：列表本来就只装"当前用户在当前项目的会话"，一次全量取回来最省事，
 * 关键字变了也不用再打服务端。匹配的是**列表上看得见的那个名字**（没标题的算「新会话」），
 * 所以"搜什么就有什么"与看到的一致。
 */
function renderSessionList() {
    const box = $('session-list');
    if (!box) { return; }
    // 一条都没有时「清空」没什么可清的，灰掉（搜索框过滤出 0 条不禁用：清空清的是全部，不是筛选结果）
    const clearBtn = $('btn-clear-sessions');
    if (clearBtn) { clearBtn.disabled = !state.sessions.length; }
    box.innerHTML = '';
    if (!state.sessions.length) {
        box.innerHTML = '<div class="empty">还没有会话</div>';
        return;
    }
    const kw = state.sessionSearch.toLowerCase();
    const list = kw ? state.sessions.filter(function (s) {
        return sessionLabel(s).toLowerCase().indexOf(kw) >= 0;
    }) : state.sessions;
    if (!list.length) {
        box.innerHTML = '<div class="empty">没有标题含「' + escapeHtml(state.sessionSearch) + '」的会话</div>';
        return;
    }
    list.forEach(function (s) {
        const el = document.createElement('div');
        el.className = 'session-item' + (s.sessionKey === state.sessionKey ? ' active' : '');
        const label = sessionLabel(s);
        el.innerHTML = '<div class="t" title="' + escapeHtml(label) + '">' + escapeHtml(label) + '</div>' +
            '<div class="d">' + fmtTime(s.updatedAt) + '</div>' +
            '<span class="session-acts">' +
            '<span class="session-act session-rename-btn" title="重命名这个会话">✎</span>' +
            '<span class="session-act session-del-btn" title="删除这个会话">✕</span>' +
            '</span>';
        el.addEventListener('click', function () { openSession(s.sessionKey); });
        el.querySelector('.session-rename-btn').addEventListener('click', function (e) {
            // 别让点击冒泡到整行，否则会直接打开会话
            e.stopPropagation();
            startRenameSession(s.sessionKey, el, s.title || '');
        });
        el.querySelector('.session-del-btn').addEventListener('click', function (e) {
            e.stopPropagation();
            deleteSession(s.sessionKey, label);
        });
        box.appendChild(el);
    });
}

/**
 * 删除一个会话（连同它的消息与附件，不可恢复）。
 *
 * <p>**正在跑的那一轮要挡住**：服务端要等这一轮结束才落库，会话先没了的话，
 * 这条消息与审计轨迹就挂在一个不存在的会话上（列表里再也看不到它）。
 */
async function deleteSession(key, label) {
    if (state.pending && state.pending.sessionKey === key) {
        toast('这个会话上还有一轮分析在跑，先点「停止」或等它结束再删', 'err');
        return;
    }
    if (!confirm('删除会话「' + label + '」？它的消息与附件会一并清理，不可恢复。')) { return; }
    try {
        await api('DELETE', '/api/sessions/' + key);
    } catch (e) {
        toast('删除失败：' + e.message, 'err');
        return;
    }
    if (state.sessionKey === key) {
        // 删掉的正好是当前打开的那个：右侧清空，别继续显示一个已经不存在的会话
        state.sessionKey = null;
        state.attachments = [];
        const box = $('messages');
        if (box) { box.innerHTML = ''; }
        renderAttachments();
    }
    toast('已删除会话', 'ok');
    await loadSessions();
}

/**
 * 一键清空本项目下自己的全部会话（消息与附件一并清理，不可恢复）。
 *
 * <p>清的是**全部**、不是"当前搜出来的那几条"：确认框里写的就是全量条数，
 * 免得筛选状态下点清空、结果把没显示出来的那些也删了却没人知道。
 * 服务端另有一道闸：这个项目上我自己还有一轮提问在跑时会拒绝（见 AskController.clearSessions）。
 */
async function clearSessions() {
    if (!state.sessions.length) {
        toast('还没有会话可清', 'err');
        return;
    }
    if (state.pending) {
        toast('你还有一轮分析在跑，先点「停止」或等它结束再清空', 'err');
        return;
    }
    if (!confirm('清空本项目下你的全部 ' + state.sessions.length + ' 个会话？消息与附件会一并清理，不可恢复。')) {
        return;
    }
    let deleted = 0;
    try {
        const r = await api('DELETE', '/api/sessions');
        deleted = r.deleted || 0;
    } catch (e) {
        toast('清空失败：' + e.message, 'err');
        return;
    }
    // 列表已空，右侧还开着的那个会话也得清掉，否则会继续显示已经不存在的消息
    state.sessionKey = null;
    state.attachments = [];
    const box = $('messages');
    if (box) { box.innerHTML = ''; }
    renderAttachments();
    clearSessionSearch();
    await loadSessions();
    toast('已清空 ' + deleted + ' 个会话', 'ok');
}

/** 会话改名：把标题就地换成输入框，回车保存、Esc 取消。 */
function startRenameSession(key, row, current) {
    const t = row.querySelector('.t');
    if (!t || row.querySelector('.session-rename')) { return; }
    const input = document.createElement('input');
    input.type = 'text';
    input.className = 'session-rename';
    input.maxLength = 60;
    input.value = current;
    t.replaceWith(input);
    // 改名时把右上角那两个图标让开（它们压在输入框上）
    row.classList.add('renaming');
    input.focus();
    input.select();
    let settled = false;
    const finish = async function (save) {
        if (settled) { return; }
        settled = true;
        const v = input.value.trim();
        if (save && v && v !== current) {
            try {
                await api('POST', '/api/sessions/' + key + '/rename', { title: v });
                toast('已重命名', 'ok');
            } catch (e) {
                toast('重命名失败：' + e.message, 'err');
            }
        }
        row.classList.remove('renaming');
        await loadSessions();
    };
    input.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') { e.preventDefault(); finish(true); }
        if (e.key === 'Escape') { e.preventDefault(); finish(false); }
    });
    input.addEventListener('blur', function () { finish(true); });
    input.addEventListener('click', function (e) { e.stopPropagation(); });
}

async function openSession(key) {
    state.sessionKey = key;
    state.attachments = await api('GET', '/api/sessions/' + key + '/attachments');
    renderAttachments();
    const msgs = await api('GET', '/api/sessions/' + key + '/messages');
    const box = $('messages');
    box.innerHTML = '';
    // 续查要用"这条回答前面最近的一条用户消息"当问题，所以边渲染边记住上一条 user 正文
    let lastUserText = '';
    msgs.forEach(function (m, i) {
        if (m.role === 'user') {
            lastUserText = m.content || '';
            appendUserMessage(lastUserText);
        } else {
            appendAssistantMessage(m, lastUserText, i === msgs.length - 1);
        }
    });
    // 这个会话上正好还有一轮提问在跑（用户切走又切回来了）：把它的两个气泡重新挂回列表尾部。
    // 服务端要到这一轮结束才落库，历史里根本没有它们 —— 不挂回来就是"问题不见了、回答也看不见"。
    const pending = state.pending;
    if (pending && pending.sessionKey === key && pending.userEl) {
        box.appendChild(pending.userEl);
        box.appendChild(pending.round.el);
    }
    box.scrollTop = box.scrollHeight;
    await loadSessions();
}

/** 用户消息上屏；返回这个气泡节点 —— 提问进行中被切走时还要靠它挂回来（见 state.pending）。 */
function appendUserMessage(text) {
    const box = $('messages');
    const el = document.createElement('div');
    el.className = 'msg user';
    el.innerHTML = '<div class="avatar">我</div><div class="bubble"><div class="md"></div></div>';
    el.querySelector('.md').innerHTML = renderMarkdown(text);
    box.appendChild(el);
    box.scrollTop = box.scrollHeight;
    return el;
}

/** 字数展示（与流式气泡里的口径保持一致）。 */
function fmtCharCount(n) {
    if (n < 1000) { return n + ' 字'; }
    return (n / 1000).toFixed(n < 10000 ? 1 : 0) + 'k 字';
}

/**
 * 把一条回答拆成「干净回答」与「过程叙述」两段。
 *
 * <p>服务端给的是 answerChars（干净回答的长度），content 是全文；干净回答一定是 content 的后缀，
 * 所以只切末尾 N 个字符，不重复传输正文。老数据 answerChars 为 0，整段照旧当回答。
 * 长度对不上时退回整段显示，宁可少折一次，也不能把内容吞掉。
 */
function splitAnswerText(content, answer) {
    const text = String(content || '');
    let ans;
    if (typeof answer === 'number') {
        // 0 / 负数 / 比正文还长都不切：那说明服务端与页面看到的不是同一份，退回整段显示
        if (!(answer > 0) || answer > text.length) { return { answer: '', narrative: '' }; }
        ans = text.slice(-answer);
    } else {
        ans = String(answer || '');
    }
    if (!ans.trim()) { return { answer: '', narrative: '' }; }
    if (text === ans) { return { answer: ans, narrative: '' }; }
    if (typeof answer === 'number' || text.slice(-ans.length) === ans) {
        return { answer: ans, narrative: text.slice(0, text.length - ans.length) };
    }
    return { answer: ans, narrative: '' };
}

/** 首屏回答：默认展开。只在确实有过程可折时才包 <details>，否则它会平白多一行"回答"。 */
function answerBoxHtml(answer) {
    return '<details class="answer-box" open><summary>回答</summary>' +
        '<div class="md">' + renderMarkdown(answer) + '</div></details>';
}

/** 过程叙述：默认折叠，摘要里带上字数，点开才占地方。 */
function narrativeBoxHtml(narrative) {
    return '<details class="narrative-box"><summary>分析过程（点击展开 · ' +
        fmtCharCount(narrative.length) + '）</summary>' +
        '<div class="md">' + renderMarkdown(narrative) + '</div></details>';
}

/**
 * 这条历史消息有没有可导出的回答。
 *
 * <p>新消息看 answer；老消息没有 answer 列（改造前唯一的正文就是 content），照旧允许导出。
 * 但失败 / 空中止的说明文字也是 content，而且没有 answer —— 用开头那几种固定前缀把它们排除，
 * 别让"本次没有结论"的提示变成一份可下载的问答。
 */
function hasExportableAnswer(m) {
    if (m.cancelled) { return false; }
    if (m.answerChars > 0) { return true; }
    const c = String(m.content || '');
    return !/^\s*(?:（本次(?:没有结论|分析已中止)[：:]|（已(?:取消|停止)[：:]|本次分析已中止[：:]|已按你的要求停止检索|这次没有拿到结论性内容|\(模型没有返回内容\))/.test(c);
}

/**
 * 渲染一条历史助手消息。
 *
 * @param lastUserText 这条回答前面最近的一条用户消息正文：被预算暂停过的那条要拿它做「继续查」
 * @param isLast       是不是会话里的最后一条消息（只有它能挂「继续查」，见下）
 */
function appendAssistantMessage(m, lastUserText, isLast) {
    const box = $('messages');
    const el = document.createElement('div');
    el.className = 'msg assistant';
    const meta = [m.modelName, m.elapsedMs ? (m.elapsedMs / 1000).toFixed(1) + 's' : '']
        .filter(Boolean).join(' · ');
    // 历史列表接口刻意不返回推理过程（可能几十万字），只回 hasReasoning；
    // 这里先摆一个空的折叠块，用户真去点开时再按 id 把那一条的推理过程取回来。
    const lazy = !m.reasoning && m.hasReasoning;
    // 首屏只铺干净回答；"我先查了…"那一大段折到下面。老消息 answerChars 为 0，整段照旧显示。
    const parts = splitAnswerText(m.content, m.answerChars);
    const answerText = parts.answer || m.content || '';
    const bodyHtml = (parts.answer && parts.narrative.trim())
        ? answerBoxHtml(parts.answer) + narrativeBoxHtml(parts.narrative)
        : '<div class="md">' + renderMarkdown(answerText) + '</div>';
    el.innerHTML = '<div class="avatar">AI</div><div class="bubble">' +
        bodyHtml +
        ((m.reasoning || m.hasReasoning)
            ? '<details class="reasoning-box"><summary>' +
              (lazy ? '思考过程（点击展开 · 内容按需加载）' : '思考过程（点击展开）') +
              '</summary><div class="inner">' + (m.reasoning ? escapeHtml(m.reasoning) : '') + '</div></details>'
            : '') +
        (meta ? '<div class="r-foot">' + escapeHtml(meta) + '</div>' : '') +
        '</div>';
    if (lazy) {
        const details = el.querySelector('.reasoning-box');
        let loading = false;
        details.addEventListener('toggle', async function () {
            if (!details.open || details.dataset.loaded || loading) { return; }
            loading = true;
            const inner = details.querySelector('.inner');
            const summary = details.querySelector('summary');
            inner.textContent = '加载中…';
            try {
                const full = await api('GET', '/api/sessions/' + state.sessionKey + '/messages/' + m.id);
                m.reasoning = full.reasoning || '';
                inner.textContent = m.reasoning;
                summary.textContent = '思考过程（点击展开 · ' + fmtCharCount(m.reasoning.length) + '）';
                details.dataset.loaded = '1';
            } catch (e) {
                inner.textContent = '加载失败：' + (e && e.message ? e.message : e);
            } finally {
                loading = false;
            }
        });
    }
    // 预算暂停过的那条回答：重载后也把「继续查」挂回来，但只挂在最后一条消息上 ——
    // 一条链可能"暂停 → 续查 → 又暂停"留下好几条带 pausedReason 的回答，
    // 每条都给按钮的话用户不知道该点哪一个；能接着往下查的只有最新那一条。
    // resumeCount 一律从 0 起算（契约如此）；前面没有用户消息就没法确定"同一个问题"，不挂按钮。
    const prevQuestion = resumeQuestionOf(lastUserText);
    if (isLast && m.pausedReason && prevQuestion) {
        el.querySelector('.bubble').appendChild(buildResumeRow({
            pausedReason: m.pausedReason,
            resumeCount: 0,
            // 接口带的是配置里的真值（continue-rounds / max-continues）；老数据缺字段就退回兜底常量
            continueRounds: m.continueRounds,
            maxContinues: m.maxContinues
        }, prevQuestion));
    }
    // 解决标注：每一问的回答下面**各有一排**（标注挂在"这一次提问"上，不归组、不分摊）。
    // 只有服务端找得到这一次提问的统计行时才给（导入的历史提问没有消息可挂）
    if (m.markable && !m.cancelled) {
        el.querySelector('.bubble').appendChild(buildMarkRow(m.id, {
            status: m.markStatus || '',
            defaultCode: m.markDefault,
            markedByName: m.markedByName || ''
        }));
    }
    // 每一条已经落库、正文非空的回答都能单独导出（Markdown / 长图）；问题就是它前面最近的那条用户消息。
    const exportAnswer = parts.answer || m.content || '';
    if (hasExportableAnswer(m) && String(exportAnswer).trim() && String(lastUserText || '').trim()) {
        el.querySelector('.bubble').appendChild(buildAnswerExportRow({
            question: lastUserText,
            answer: exportAnswer,
            id: m.id,
            model: m.modelName || '',
            projectKey: state.me && state.me.currentProject ? state.me.currentProject.projectKey : '',
            projectName: state.me && state.me.currentProject
                ? (state.me.currentProject.displayName || state.me.currentProject.projectKey) : ''
        }));
    }
    box.appendChild(el);
    box.scrollTop = box.scrollHeight;
}

/* ---------------------------------------------------- 「这一次提问解决了没有」的标注

   回答下面那一排：一句状态 + 三颗按钮（已解决 / 未解决 / 不算问题）。

   四个口径上的讲究（细节都在 docs/adr/0010-ask-resolution-mark.md，
   失败没有默认档那条见 docs/adr/0013-failed-ask-out-of-resolution-rate.md）：
   1. 标注挂在**这一次提问**上（一次提问解决不了就接着追问，那是下一次提问，各有各的标注），
      所以每一问的回答下面都有自己那一排 —— 不归组、不分摊。
   2. **没人标过就是默认值**：有结论算「已解决」。
   3. **失败的那次没有默认档**（服务端给的 markDefault 是空的）：三颗都不亮，状态那行说明
      "这次失败了、不计入解决率" —— 跑挂了不等于问题没解决，不能拿它冒充未解决。
      提问人真想说什么，手动点一颗就是（显式值永远优先）。
   4. 再点一次**已选中的那颗 = 撤销标注**（回到默认）；亮着的本来就是默认值时，点了不动。
   写入失败必须明确报错（见 markAsk）：这是用户按的按钮，静默丢掉报表就失真了。 */
const ASK_MARKS = [
    ['resolved', '已解决'],
    ['unresolved', '未解决'],
    ['not_an_issue', '不算问题']
];

function markLabel(code) {
    for (let i = 0; i < ASK_MARKS.length; i++) {
        if (ASK_MARKS[i][0] === code) { return ASK_MARKS[i][1]; }
    }
    return '';
}

/**
 * 造一排标注按钮。
 *
 * @param messageId 这一问的**回答消息** id：标注按它找回来（服务端的锚点就是它）
 * @param info      {status, defaultCode, markedByName}；status 空 = 没人标过；
 *                  defaultCode 空 = 这次提问没有形成结论、没有默认档（三颗都不亮）
 */
function buildMarkRow(messageId, info) {
    const row = document.createElement('div');
    row.className = 'r-mark';
    row.dataset.messageId = messageId;
    const stateEl = document.createElement('span');
    stateEl.className = 'mark-state';
    const buttons = document.createElement('span');
    buttons.className = 'mark-buttons';
    ASK_MARKS.forEach(function (m) {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'btn tiny';
        b.textContent = m[1];
        b.dataset.mark = m[0];
        b.title = '这一次提问解决了没有；再点一次已选中的那颗 = 撤销标注（回到默认）';
        b.addEventListener('click', function () { markAsk(row, m[0]); });
        buttons.appendChild(b);
    });
    row.appendChild(stateEl);
    row.appendChild(buttons);
    const follow = document.createElement('button');
    follow.type = 'button';
    follow.className = 'btn tiny mark-follow';
    follow.textContent = '继续问';
    follow.title = '把这一次标为未解决，并在输入框里接着追问';
    follow.addEventListener('click', function () { followUpAsk(row); });
    row.appendChild(follow);
    paintMarkRow(row, info);
    return row;
}

/** 按当前状态刷这一排（高亮 + 谁标的 / 为什么算默认 / 为什么没有默认档）。 */
function paintMarkRow(row, info) {
    const explicit = (info && info.status) || '';
    // 空了就是"没有默认档"（失败 / 空中止 / 模型没写出回答）。**别在这里兜一个 'resolved' 上去**：
    // 那会让一次跑挂了的提问在页面上看起来"已解决"，而它其实根本没算进解决率
    const defaultCode = (info && info.defaultCode) || '';
    const effective = explicit || defaultCode;
    row.dataset.status = explicit;
    row.dataset.markDefault = defaultCode;
    const el = row.querySelector('.mark-state');
    if (el) {
        if (!effective) {
            // 没有结论的这一问：没人有资格判断解决没解决 —— 说清楚它不算数，
            // 同时告诉用户"你要真想标就标"（显式值优先，标了它才进解决率）
            el.textContent = '这次提问没有形成结论 —— 不计入解决率（想标可以自己选一颗）';
        } else {
            const tail = explicit
                ? (info.markedByName ? '（' + info.markedByName + ' 标注）' : '（已标注）')
                : '（默认）';
            el.textContent = '这次提问：' + (markLabel(effective) || '已解决') + tail;
        }
    }
    row.querySelectorAll('button[data-mark]').forEach(function (b) {
        b.classList.toggle('primary', !!effective && b.dataset.mark === effective);
    });
}

/** 把这个回答下面那排刷成新的状态（撤销 / 改标之后）。 */
function paintMarkRowOf(messageId, info) {
    document.querySelectorAll('.r-mark[data-message-id="' + messageId + '"]').forEach(function (el) {
        paintMarkRow(el, info);
    });
}

/**
 * 标注：写失败必须**明确报错**（用户动作，静默丢掉会让整张解决率报表失真）。
 *
 * 再点一次已选中的那颗 = 撤销标注（回到默认）；亮着的本来就是默认值时点了不动，
 * 免得白跑一趟、还把默认值写成了显式值。
 *
 * <p>失败的那次（没有默认档）三颗都不亮，点哪一颗都是"写一个显式标注" —— 正好符合
 * "你要真想标就标"。撤销之后它回到"没有默认档"（不是回到某颗亮着），这是对的：
 * 它本来就没被算进解决率。
 */
async function markAsk(row, code) {
    const messageId = row.dataset.messageId;
    if (!messageId) { return; }
    const explicit = row.dataset.status || '';
    const effective = explicit || row.dataset.markDefault || '';
    let body;
    if (code === effective) {
        if (!explicit) { return; }
        body = { status: null };
    } else {
        body = { status: code };
    }
    try {
        const r = await api('POST', '/api/asks/' + messageId + '/mark', body);
        if (r && r.mark) {
            paintMarkRowOf(messageId, {
                status: r.mark.markStatus || '',
                defaultCode: r.mark.markDefault,
                markedByName: r.mark.markedByName || ''
            });
        }
    } catch (e) {
        toast('标注失败：' + (e && e.message ? e.message : e), 'err');
    }
}

/**
 * 「没解决 → 继续问」：一键标未解决 + 把追问的开头放进输入框。
 *
 * <p>只预填、不自动发送：用户还要补他新看到的现象或约束。若标注写入失败就明确报错并停下 ——
 * 这是用户动作，静默丢掉会让解决率失真（与 {@link markAsk} 同一条口径）。
 */
async function followUpAsk(row) {
    const messageId = row.dataset.messageId;
    if (!messageId) { return; }
    if (row.dataset.status !== 'unresolved') {
        try {
            const r = await api('POST', '/api/asks/' + messageId + '/mark', { status: 'unresolved' });
            if (r && r.mark) {
                paintMarkRowOf(messageId, {
                    status: r.mark.markStatus || '',
                    defaultCode: r.mark.markDefault,
                    markedByName: r.mark.markedByName || ''
                });
            }
        } catch (e) {
            toast('标注失败：' + (e && e.message ? e.message : e), 'err');
            return;
        }
    }
    const q = $('question');
    if (!q) { return; }
    const seed = '（接着上一条回答：还没解决）';
    const cur = q.value.trim();
    if (!cur) {
        q.value = seed + '\n';
    } else if (cur.indexOf(seed) !== 0) {
        q.value = seed + '\n' + q.value;
    }
    q.focus();
    q.setSelectionRange(q.value.length, q.value.length);
    q.scrollIntoView({ block: 'nearest' });
    toast('已标为未解决，接着补充你的追问吧');
}

function renderAttachments() {
    const box = $('attach-list');
    box.innerHTML = '';
    state.attachments.forEach(function (a) {
        const el = document.createElement('span');
        el.className = 'attach-item';
        // 已留档（服务端标了 pinned）= 这份日志已经进过某次提问，审计记录里挂着它的下载入口，
        // 所以不给「移除」：文件留着是本平台的口径，点了也不会有反应，不如直接说明白
        const tail = a.pinned
            ? '<span class="hint" title="这次提问已经用过它，审计记录里挂着下载入口，服务端会保留这份日志">已留档</span>'
            : '<span class="x" title="移除">×</span>';
        el.innerHTML = '<span title="' + escapeHtml(a.fileName) + '">' + escapeHtml(a.fileName) + '</span>'
            + '<span class="hint">' + escapeHtml(a.sizeText || '') + '</span>' + tail;
        const x = el.querySelector('.x');
        if (x) {
            x.addEventListener('click', async function () {
                try {
                    await api('DELETE', '/api/sessions/' + state.sessionKey + '/attachments/' + a.id);
                    state.attachments = state.attachments.filter(function (item) { return item.id !== a.id; });
                    renderAttachments();
                } catch (e) {
                    // 服务端会拒绝删"已经进过某次提问"的日志（它被审计记录引用，见 AttachmentService）：
                    // 别静默失败 —— 把原因原样说出来，并把列表拉回服务端的真值（那颗 ✕ 会变成「已留档」）
                    toast(e.message, 'err');
                    await refreshAttachments();
                }
            });
        }
        box.appendChild(el);
    });
    // 折叠起来的摘要条上要显示附件个数
    updateAskboxSummary();
}

/** 重新从服务端拉一次当前会话的附件列表（状态以服务端为准）；拉不到就保持现状。 */
async function refreshAttachments() {
    if (!state.sessionKey) { return; }
    try {
        state.attachments = await api('GET', '/api/sessions/' + state.sessionKey + '/attachments');
    } catch (e) {
        return;
    }
    renderAttachments();
}

$('file-input').addEventListener('change', async function (ev) {
    const files = ev.target.files;
    if (!files || !files.length) { return; }
    // 先在本地拦一道：扩展名或大小不对就没必要发请求。
    // 服务端超限时 Tomcat 可能直接掐掉连接，前端只能拿到 "Failed to fetch"，看不出原因。
    // 这两个名单要与 AttachmentService.ALLOWED_EXT / ARCHIVE_EXT / MAX_FILE_BYTES 保持一致
    //（index.html 里那个 accept 是同一份名单，改一处要三处一起改）。
    const textExt = ['.log', '.txt', '.out', '.err', '.json', '.xml', '.csv', '.trace',
        '.stack', '.dump', '.md', '.yaml', '.yml', '.properties', '.sql'];
    // 压缩包由服务端解开，一个包可能变成好几条附件，所以下面按响应里的 items 追加，
    // 而不是把这次上传当成"一份"。.rar 也留在名单里：选得中才拿得到服务端那句
    // "请用 7-Zip 转成 zip / 7z"，否则文件选择框里它直接消失、用户不知道发生了什么。
    const archiveExt = ['.zip', '.7z', '.tar', '.gz', '.tgz', '.taz', '.bz2', '.tbz', '.tbz2',
        '.xz', '.txz', '.rar'];
    const okExt = textExt.concat(archiveExt);
    const maxBytes = 100 * 1024 * 1024;
    for (const f of files) {
        const lower = f.name.toLowerCase();
        const isArchive = archiveExt.some(function (ext) { return lower.endsWith(ext); });
        if (!isArchive && !textExt.some(function (ext) { return lower.endsWith(ext); })) {
            toast('「' + f.name + '」不是日志/文本文件或压缩包，只支持 ' + okExt.join(' ')
                + '（轮转文件请改名为 .log）', 'err');
            ev.target.value = '';
            return;
        }
        if (f.size > maxBytes) {
            toast('「' + f.name + '」有 ' + (f.size / 1048576).toFixed(1) + 'MB，超过单个 100MB 的上限，'
                + (isArchive ? '请分成几个包，或只打包要分析的那几份日志' : '请先按时间段切分'), 'err');
            ev.target.value = '';
            return;
        }
    }
    try {
        await ensureSession();
        let added = 0;
        const notes = [];
        for (const f of files) {
            const fd = new FormData();
            fd.append('file', f);
            const r = await api('POST', '/api/sessions/' + state.sessionKey + '/attachments', fd, true);
            if (!r || !r.items || !r.items.length) { throw new Error('服务端没有返回附件'); }
            r.items.forEach(function (item) { state.attachments.push(item); added++; });
            if (r.note) { notes.push(r.note); }
        }
        renderAttachments();
        // 压缩包那条说明（解出几个、跳过了什么）比"已上传 1 个"有用得多
        toast(notes.length ? notes.join('；') : ('已上传 ' + added + ' 个日志文件'), 'ok');
    } catch (e) {
        // 失败前可能已经有几个文件传上去了 —— 甚至服务端已经存好、只是响应没回来：
        // 以服务端为准重拉一次（本地这份推断不完整，重渲染它反而会把已上传的藏起来）
        await refreshAttachments();
        toast('上传失败：' + e.message, 'err');
    }
    ev.target.value = '';
});

/* ---------------------------------------------------------- 提问主流程 */

/**
 * 「继续查」的前缀两边各写一份：前端用它拼屏上那条用户消息，后端落库时也拼同一个前缀。
 * 契约里定了两边要一致，所以这里只认这一种写法；要改就两边一起改。
 */
const RESUME_PREFIX = '（继续查）';

/**
 * 兜底值：这两个数由接口按会话级配置真值带回（`continueRounds` / `maxContinues`），
 * 只有老消息缺字段时才退回这里，别让按钮上出现 NaN。
 */
const RESUME_DEFAULT_ROUNDS = 15;
const RESUME_DEFAULT_MAX = 5;

/** 契约里的数字字段可能没给（缺省或老数据），缺了就退回兜底值，别让按钮上出现 NaN。 */
function numOr(v, def) {
    const n = parseInt(v, 10);
    return isNaN(n) ? def : n;
}

/**
 * 从一条历史用户消息里取回"原问题"。
 *
 * <p>要摘掉两样东西，都是平台自己加上去的：
 * - 开头的「（继续查）」前缀：不摘的话再发一次会一层层越叠越长；
 * - 末尾的「[附件] xxx.log」尾巴（`AnalysisService.persist` 落库时拼的）：附件内容本来就由
 *   会话的附件列表重新注入提示词，把它当问题文本再发一遍既是噪声，落库时还会再追加一段。
 *
 * <p>只摘开头一次、末尾一段；正文里碰巧出现这几个字的不动。
 */
function resumeQuestionOf(text) {
    let s = String(text == null ? '' : text).trim();
    if (s.indexOf(RESUME_PREFIX) === 0) {
        s = s.slice(RESUME_PREFIX.length).trim();
    }
    const attachAt = s.search(/\n\s*\n\[附件\]/);
    return attachAt >= 0 ? s.slice(0, attachAt).trim() : s;
}

/**
 * 造一颗「继续查」按钮，流式回答与历史会话共用同一套渲染与判定。
 *
 * <p>做成一个函数是因为两条路上"按钮长什么样、什么时候按不动"必须完全一致，
 * 否则同一句话刷新前是一个样、刷新后是另一个样。
 *
 * @param info     契约字段：pausedReason / resumeCount / continueRounds / maxContinues
 * @param question 续查要重发的问题原文（不含前缀）
 */
function buildResumeRow(info, question) {
    const reason = info.pausedReason || '';
    const done = numOr(info.resumeCount, 0);
    const rounds = numOr(info.continueRounds, RESUME_DEFAULT_ROUNDS);
    const max = numOr(info.maxContinues, RESUME_DEFAULT_MAX);
    const reached = done >= max;

    const row = document.createElement('div');
    row.className = 'r-resume';
    row.style.marginTop = '9px';
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'btn sm primary';
    const hint = document.createElement('span');
    hint.className = 'hint';
    hint.style.marginLeft = '8px';

    if (reached) {
        // 到上限时把按钮留在原地置灰，比让它直接消失更能说明"为什么不能接着查了"
        b.disabled = true;
        b.textContent = '已连续续查 ' + max + ' 次，达到上限';
        hint.textContent = '这条问题链不能再续查了，可以换个问法重新提问';
    } else {
        // continueRounds 可能是 0：那条预算线续查只加时长、不加轮数，别写成"再要 0 轮"
        b.textContent = rounds > 0 ? '继续查（再要 ' + rounds + ' 轮）' : '继续查（再查一次）';
        // pausedReason 缺失时也要给一句完整的话，不能露出半截文案
        hint.textContent = '已到「' + (reason || '预算') + '」上限，已暂停';
    }

    b.addEventListener('click', async function () {
        // 正在提问时点它一律不认：那一轮的会话、状态行、按钮都还在用，插进去只会打架
        if (reached || state.asking || state.askSubmitting) { return; }
        // 先置灰再发请求：这颗按钮只代表"从这一条接着往下查"，续查一跑起来它就不该再接第二次
        b.disabled = true;
        let ok = false;
        try {
            ok = await resumeAsk(question, done + 1);
        } catch (e) {
            // 极少数情况下还没进提问流程就抛了（比如建会话失败），别把异常吞成"按钮永远点不动"
            toast('续查失败：' + (e && e.message ? e.message : e), 'err');
        }
        // 没跑起来就把按钮还回去，否则这条链在界面上再也接不上了
        if (!ok) { b.disabled = false; }
    });
    row.appendChild(b);
    row.appendChild(hint);
    return row;
}

/**
 * 提交一次续查：同一个问题，resumeCount 往后推一格。
 *
 * <p>模型 / 分支 / 思考级别都取**当前界面上选中的**那一套，不去还原历史值 ——
 * 用户点续查就是想接着用他此刻选的东西查。
 *
 * @returns 这轮提问完整跑完返回 true；被挡下（没模型 / 正在提问）或中途出错返回 false
 */
async function resumeAsk(question, resumeCount) {
    if (state.askSubmitting || state.asking) { return false; }
    const modelId = $('model-select').value;
    if (!modelId) {
        toast('还没有可用模型，请先到「模型配置」添加', 'err');
        return false;
    }
    state.askSubmitting = true;
    try {
        return await doAsk(question, modelId, { resumeCount: resumeCount });
    } finally {
        state.askSubmitting = false;
    }
}

function stopAsk() {
    if (!state.asking) { return; }
    if (!state.stopRequested) {
        // 第一次点：告诉服务端"别再检索了，用已拿到的证据收口作答"。
        // 流继续读，所以这次回答不会丢；服务端会在"轮与轮之间"生效（正在跑的那一轮不会被打断）。
        state.stopRequested = true;
        state.stopRequestedAt = Date.now();
        fetch("/api/ask/stop", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ sessionKey: state.sessionKey })
        }).catch(function () { /* 服务端可能已经跑完，忽略 */ });
        toast("已请求停止，正在用已获得的证据作答");
        return;
    }
    // 第二次点：直接断开连接（页面立刻回到可提问状态，这次回答不再落库）。
    // 但第一次点完的 800ms 内先拦一下：很多人连点两下是"怕没点上"，那一刀会把本来能收口的回答断掉。
    if (Date.now() - (state.stopRequestedAt || 0) < 800) {
        toast("已经请求停止了，再点一次才会强制断开");
        return;
    }
    if (state.abort) {
        state.abort.abort();
        state.abort = null;
    }
}

/**
 * 输入框里那颗圆按钮（`#btn-go`）的落点：**同一颗按钮，按状态分流**。
 *
 * <p>不分析时点它 = 开始分析，分析中点它 = 请求停止 —— 这就是"停止 / 开始分析合成一颗"的落点，
 * 两种状态的外观由 {@link setAsking} 换（▶ / ■ 加 `.stop` 类），这里只决定点下去做什么。
 */
function askOrStop() {
    if (state.asking) {
        stopAsk();
    } else {
        ask();
    }
}

/**
 * 提交提问（按钮点击与 Ctrl+Enter 都走这里）。
 *
 * <p>先做同步校验与防重（`askSubmitting`），真正的流程在 {@link doAsk} 里：
 * `state.asking` 要等 `ensureSession()` 之后才置位，中间那段空档按两下 Ctrl+Enter 会重复提交。
 */
async function ask() {
    if (state.askSubmitting || state.asking) {
        // 这时那颗圆按钮是「停止」，但输入框里按 Ctrl+Enter 也会走到这里：说一句，
        // 否则用户看到的是"敲了回车没有任何反应"（尤其切到别的会话再回来时最容易被误解）
        toast('已经有一轮提问在跑，等它结束或点「停止」后再问', 'err');
        return;
    }
    const question = $('question').value.trim();
    if (!question && !state.attachments.length) {
        toast('请填写问题描述，或至少上传一个日志文件', 'err');
        return;
    }
    const modelId = $('model-select').value;
    if (!modelId) {
        toast('还没有可用模型，请先到「模型配置」添加', 'err');
        return;
    }
    state.askSubmitting = true;
    try {
        await doAsk(question, modelId);
    } finally {
        state.askSubmitting = false;
    }
}

/**
 * 真正的提问流程：建会话、上屏、请求 /api/ask、读 SSE、收尾。
 *
 * <p>`opts.resumeCount` 是"这是第几次续查"：0/缺省就是首次提问。
 *
 * @returns 这一轮完整跑完（拿到 done）返回 true，出错或被挡下返回 false
 */
async function doAsk(question, modelId, opts) {
    opts = opts || {};
    const resumeCount = numOr(opts.resumeCount, 0);
    await ensureSession();
    // 这一轮落在哪个会话上先记下来：中途用户可能切到别的会话去，那时 state.sessionKey 已经变了
    const askSessionKey = state.sessionKey;
    // 用户消息上屏时才加「继续查」前缀：发给服务端的 question 始终是问题原文，
    // 前缀只表明"这次是接着上次查"，不参与检索。
    const userText = (resumeCount > 0 ? RESUME_PREFIX : '') + question + (state.attachments.length
        ? '\n\n（附件：' + state.attachments.map(function (a) { return a.fileName; }).join('、') + '）'
        : '');
    const userEl = appendUserMessage(userText);
    $('question').value = ''; // 问题已上屏，清空输入框，方便直接敲下一个问题
    $('question').focus();    // 焦点留在输入框，下一次可以直接敲（Ctrl+Enter 发送）

    const round = createStreamingBubble(question, userText);
    // 这一轮的现场：起跑时刻、"最后一条事件是什么时候来的"、有没有收到收尾事件。
    // 连接无声断掉时要靠它们把话说清楚（服务端那边同样会记成"页面连接已关闭，分析中止"）。
    round.startedAt = Date.now();
    round.lastEventAt = 0;
    round.sawDone = false;
    round.sawError = false;
    // 续看用的两样东西：这次提问的 askId（服务端在响应头 X-Ask-Id 里给）与已经收到的事件序号。
    // 连接被重置之后靠它们走 GET /api/ask/events 把漏掉的那几条补回来（见 reattachStream）
    round.askId = '';
    round.lastSeq = 0;
    // 登记"这个会话上有一轮在跑"：切走再切回来时靠它把上面两个气泡挂回去（见 openSession）
    state.pending = { sessionKey: askSessionKey, userEl: userEl, round: round };
    setAsking(true);
    // 开跑就把配置收起来：分支和模型都已经提交了，高度留给回答
    toggleAskSetup(false);
    state.stopRequested = false;
    state.stopRequestedAt = 0;
    state.abort = new AbortController();
    // 页面正要卸载（刷新 / 关闭 / 跳转）或刚被切到后台时，也第一时间告诉服务端一声：
    // 服务端随后记下的那句"页面连接已关闭"才能分清是人的操作还是链路断了（见 reportDisconnect）
    const report = function (reason) { reportDisconnect(reason, round, askSessionKey); };
    const onPageHide = function () { report('pagehide'); };
    const onVisibility = function () {
        if (document.visibilityState === 'hidden') { report('hidden'); }
    };
    window.addEventListener('pagehide', onPageHide);
    document.addEventListener('visibilitychange', onVisibility);

    const payload = {
        sessionKey: state.sessionKey,
        question: question,
        branches: state.branches,
        modelConfigId: parseInt(modelId, 10),
        thinkingLevel: $('thinking-select').value,
        // 服务端按它叠预算（0 = 首次提问）；能叠多少由服务端的 max-continues 说了算
        resumeCount: resumeCount
    };
    let ok = false;
    try {
        const res = await fetch('/api/ask', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload),
            signal: state.abort.signal
        });
        if (res.status === 401) {
            showLogin();
            throw new Error('尚未登录');
        }
        if (!res.ok) {
            const t = await res.text();
            let msg = 'HTTP ' + res.status;
            let code = '';
            try {
                const parsed = JSON.parse(t);
                msg = parsed.message || msg;
                code = parsed.code || '';
            } catch (e) { /* ignore */ }
            if (code === 'MUST_CHANGE_PASSWORD') { showPasswordDialog(true); }
            if (code === 'NEED_PROJECT') { showProjectPicker(); }
            throw new Error(msg);
        }
        // 服务端把这次提问的 askId 放在响应头里：连接断了之后拿它回来续看（续看的门是"本人这次提问"）
        round.askId = res.headers.get('X-Ask-Id') || '';
        // 顺手把"这一轮落在哪个会话、askId 是什么"存进 sessionStorage：刷新页面之后靠它接着收
        // （反问卡片也要靠它才能重新画出来，见 restoreLiveAsk）
        saveLiveAsk(askSessionKey, round.askId, userText,
            state.me && state.me.currentProject ? state.me.currentProject.id : null);
        await readSse(res, round);
        // 流读完了却没有 done / error：这不是"分析结束"，是连接在中途没了 ——
        // 服务端那边会记成"页面连接已关闭"，并且还给这一轮留着续看缓冲。
        // 所以先别收摊：改走轮询把漏掉的事件补回来（连接被重置是长连接的事，不是这次提问的事）。
        if (!round.sawDone && !round.sawError) {
            report('eof');
            ok = settleReattach(round, await reattachStream(round), '');
        } else {
            ok = true;
        }
    } catch (e) {
        if (e.name === 'AbortError') {
            // 连点两次「停止」= 页面主动断开，服务端看到的同样是"连接没了"：
            // 报一声，别让它和真的网络断连混成同一种日志
            report('abort');
            round.setNote('已手动停止');
        } else {
            report('fetch-error');
            // 连接被重置时能续看就接着收（收完就把 ok 置真），收不回来才把实情摊给用户
            ok = settleReattach(round, await reattachStream(round), e.message);
        }
    } finally {
        window.removeEventListener('pagehide', onPageHide);
        document.removeEventListener('visibilitychange', onVisibility);
        setAsking(false);
        state.abort = null;
        round.finish();
        // 这一轮结束了：不再需要"切回来把气泡挂回去"的兜底（成功时消息已落库，重开会话能取到）。
        // 只清自己这一条，别误清掉替换上来的那一轮。
        if (state.pending && state.pending.round === round) { state.pending = null; }
        // 存档同理：只在"这一轮还在跑"时有意义。按 askId 认领，别把新的一轮的存档清掉
        const live = readLiveAsk();
        if (live && live.askId === round.askId) { clearLiveAsk(); }
        await loadSessions();
        // 这一轮开始前可能刚自动对齐过（ADR 0018）：结束后把按钮与分支弹层的状态刷新一遍
        loadFreshness();
    }
    return ok;
}

/** 断线续看的轮询间隔：1.5 秒一次（短连接，不受长连接被重置的影响）。 */
const REATTACH_POLL_MS = 1500;

/** 续看最多跟多久：正常情况下服务端那一轮的预算先到，这个只是"页面别无限轮询"的兜底。 */
const REATTACH_MAX_MS = 60 * 60 * 1000;

/** 等一会儿（续看轮询的间隔与退避用）。 */
function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
}

/**
 * 断线续看：连接断了之后改走短连接轮询，把这一次提问接着收完。
 *
 * <p>为什么要这么做：连接被中间设备 / 终端重置是网络层的事，页面改不了；但"一次重置就把几分钟的
 * 答案丢掉"是能避免的。服务端给每条事件编了序号（`seq`）并留了缓冲，这里按 `since` 把漏掉的
 * 那几条补回来即可 —— 补来的事件走 {@link dispatchSse}，与在线推来的是同一条渲染路径，
 * 所以答案接着往下长、反问卡片也能重新出现，用户看到的是一次"卡了一下又继续"。
 *
 * <p>轮询期间服务端把这次提问当成"还有人在看"（和连接还在时同一口径），不会被中止；
 * 真接不回来（页面走了 / 轮询也一直失败）才落回"结果或中止原因在会话里"那句实话。
 *
 * <p>注意与 {@link resumeAsk}（用户点「继续查」，重新跑一轮）不是一回事：这里不重新提问，
 * 只是把**同一次**提问还没收到的事件补回来。
 *
 * @param opts.restore 这次续看是"刷新回来接着收"，不是"连接断了"：文案要说对，别让人以为网络出问题
 * @returns 'ok' 收到 done/error（页面已有结论）/ 'ended' 服务端说这次提问已结束 /
 *          'stopped' 用户连点两次「停止」/ 'failed' 续看也没接回来 / 'nostream' 还没读到流就失败了
 */
async function reattachStream(round, opts) {
    opts = opts || {};
    if (!round.askId || !window.fetch) { return 'nostream'; }
    const ctl = new AbortController();
    // 连点两次「停止」时 abort 打在这一次续看上（stopAsk 用的就是 state.abort）
    state.abort = ctl;
    if (opts.restore) {
        round.setStatus('正在接着收刷新前的那一问…');
        toast('页面刷新过，正在接着收上一轮提问（答案不会丢）');
    } else {
        round.setStatus('连接中断，正在自动接着收…');
        toast('与服务端的连接中断了，正在自动接着收（答案不会丢）');
    }
    let fails = 0;
    let gap = false;
    const deadline = Date.now() + REATTACH_MAX_MS;
    while (!ctl.signal.aborted && Date.now() < deadline) {
        let data;
        try {
            const res = await fetch('/api/ask/events?askId=' + encodeURIComponent(round.askId)
                + '&since=' + round.lastSeq, { signal: ctl.signal, cache: 'no-store' });
            if (res.status === 401) {
                showLogin();
                return 'failed';
            }
            if (!res.ok) { throw new Error('HTTP ' + res.status); }
            data = await res.json();
            fails = 0;
        } catch (e) {
            if (e.name === 'AbortError') { return 'stopped'; }
            fails++;
            // 连续失败就别死磕了（服务重启、会话过期、链路一直不通都会走到这里）
            if (fails >= 6) { return 'failed'; }
            await sleep(500 * fails);
            continue;
        }
        if (data.truncated) {
            // 真丢了一段（要的那几条已被服务端缓冲淘汰），收尾时要说清楚
            gap = true;
        }
        const events = data.events || [];
        for (let i = 0; i < events.length; i++) { dispatchSse(events[i], round); }
        if (round.sawDone || round.sawError) {
            if (gap) {
                round.setNote('连接中断过，中间有一段没能补回来（回答按收到的部分拼出）');
            }
            return 'ok';
        }
        if (!data.running) {
            // 服务端那边这次提问已经结束（跑完 / 到点 / 中止），只是收尾事件没能进到这一轮
            return 'ended';
        }
        // data.more = 这一批没取完（不是丢），立刻接着取；否则按固定间隔轮询
        await sleep(data.more ? 50 : REATTACH_POLL_MS);
    }
    return ctl.signal.aborted ? 'stopped' : 'failed';
}

/** 续看结束之后的收尾：判定这一轮算不算"收到结论"，并把该说的话说清楚。 */
function settleReattach(round, r, errMsg) {
    if (r === 'ok') { return true; }
    if (r === 'stopped') {
        round.setNote('已手动停止');
    } else if (r === 'ended') {
        round.setNote('这次提问在服务端已经结束了 —— 结果或中止原因已写进会话，重新打开这个会话就能看到');
    } else if (r === 'nostream' && errMsg) {
        // 还没读到流就失败了：这是这次请求本身的问题（被挡下 / 未登录 / 服务端忙），照原话说
        round.setError(errMsg);
        toast(errMsg, 'err');
    } else {
        round.setError('与服务端的连接中断了，实时输出到此为止。服务端会尽量把这一轮跑完，'
            + '结果或中止原因都会留在会话里 —— 重新打开这个会话就能看到。');
        toast('与服务端的连接中断了，本次分析没有实时输出', 'err');
    }
    return false;
}

/* ============================================================ 刷新之后接着收
 *
 * 一次提问的 askId 原来只在内存里（`round.askId`）：刷新一下页面就没了 —— 既补不回漏掉的事件，
 * 更要紧的是**正在等作答的反问**再也答不了（服务端那边还挂着等，一直等到等作答超时 / 宽限期过完才收口）。
 *
 * 这里把"这一轮落在哪个会话、askId 是什么、用户气泡上写的什么"存进 sessionStorage：
 * 同一个标签页刷新还在、关掉就没了，正好对上"一次提问的生命周期"。启动时按它接着收 ——
 * 走的就是断线续看那条路（重放事件 → 答案接着长 → 反问卡片重新出现，还能接着作答）。
 */
const LIVE_ASK_KEY = 'wms.liveAsk';

/** 记下正在跑的这一次提问（askId 还没拿到就什么都不存）。 */
function saveLiveAsk(sessionKey, askId, bubbleText, projectId) {
    if (!askId) { return; }
    const text = String(bubbleText == null ? '' : bubbleText);
    try {
        sessionStorage.setItem(LIVE_ASK_KEY, JSON.stringify({
            sessionKey: sessionKey || '',
            // 哪个项目里的那一轮：切到别的项目时不去接它（切回来还能接着收）
            projectId: projectId || null,
            askId: askId,
            // 用户气泡的原文只留开头：3000 字够把它画出来，也不至于把整份日志塞进 storage
            bubbleText: text.slice(0, 3000),
            cut: text.length > 3000
        }));
    } catch (e) { /* 隐私模式 / 存储被禁用：只是少一次"刷新能接回来"，不影响提问本身 */ }
}

function clearLiveAsk() {
    try { sessionStorage.removeItem(LIVE_ASK_KEY); } catch (e) { /* 同上 */ }
}

function readLiveAsk() {
    try {
        const raw = sessionStorage.getItem(LIVE_ASK_KEY);
        return raw ? JSON.parse(raw) : null;
    } catch (e) { return null; }
}

/** 服务端在 done 里回了新的会话 key 时，存档里的会话也要跟着换（否则下次刷新会挂回旧会话）。 */
function updateLiveAskSession(sessionKey) {
    const saved = readLiveAsk();
    if (!saved || !saved.askId || !sessionKey) { return; }
    saved.sessionKey = sessionKey;
    try { sessionStorage.setItem(LIVE_ASK_KEY, JSON.stringify(saved)); } catch (e) { /* 同上 */ }
}

/** 这批事件里有没有收尾事件（done / error）—— 判断"这一轮还在跑吗"时要用。 */
function hasFinalSseEvent(events) {
    for (let i = 0; i < events.length; i++) {
        const t = events[i] && events[i].type;
        if (t === 'done' || t === 'error') { return true; }
    }
    return false;
}

/**
 * 启动时看看上一轮提问是不是还在服务端跑着：在就接着收，不在就把存档丢掉。
 *
 * <p>为什么要先问一句"还在跑吗"：存档也可能是"页面关掉很久之后又打开"留下的，那一轮早就结束了 ——
 * 结论已经落进会话（重新打开这个会话就能看到），此时再造一个气泡、把旧事件重放一遍只会多出一个气泡。
 */
async function restoreLiveAsk() {
    const saved = readLiveAsk();
    if (!saved || !saved.askId) { return; }
    // 存档是别的项目里的那一轮（用户在别的标签页切过项目）：这次不接，切回去时 boot 还会再来一次
    const curProjectId = state.me && state.me.currentProject ? state.me.currentProject.id : null;
    if (saved.projectId && curProjectId && saved.projectId !== curProjectId) { return; }
    // 先把它自己的会话打开：这样历史在前、待收的这一轮在后，位置就是对的；
    // 会话被删了也不拦着（气泡照样能挂出来收完）
    if (saved.sessionKey && state.sessionKey !== saved.sessionKey) {
        try {
            await openSession(saved.sessionKey);
        } catch (e) { /* 会话没了：按当前视图来 */ }
    }
    let data;
    try {
        const res = await fetch('/api/ask/events?askId=' + encodeURIComponent(saved.askId) + '&since=0',
            { cache: 'no-store' });
        if (res.status === 401) { return; }        // 还没登录：存档留着，登录后下一次启动再来
        if (!res.ok) { clearLiveAsk(); return; }   // 服务端不认这个 askId（重启 / 已过期）：没得收了
        data = await res.json();
    } catch (e) {
        return;                                    // 网络不通：存档留着，下次启动再试
    }
    const events = data.events || [];
    if (!data.running && !hasFinalSseEvent(events)) {
        // 这一轮早结束了、缓冲里也没有收尾事件：结论在会话里（失败 / 中止的也在），存档丢掉
        clearLiveAsk();
        return;
    }
    const userEl = appendUserMessage((saved.bubbleText || '（刷新前的那一问）')
        + (saved.cut ? '\n\n（上面的问题太长，只留了开头）' : ''));
    // 不给问题原文 = 不挂「继续查」：续查必须用完整的问题原文，而这里存的是截断过的展示文案
    const round = createStreamingBubble('');
    round.startedAt = Date.now();
    round.lastEventAt = 0;
    round.sawDone = false;
    round.sawError = false;
    round.askId = saved.askId;
    round.lastSeq = 0;
    // 与在跑的提问一样登记一下：中途切到别的会话再切回来，这两个气泡也能挂回去（见 openSession）
    state.pending = { sessionKey: saved.sessionKey, userEl: userEl, round: round };
    setAsking(true);
    let outcome = 'failed';
    try {
        // 把刚才探到的那一批先放进去（游标跟着走），后面 reattachStream 接着从那里往下收，不会重复
        for (let i = 0; i < events.length; i++) { dispatchSse(events[i], round); }
        if (!round.sawDone && !round.sawError) {
            outcome = await reattachStream(round, { restore: true });
        } else {
            outcome = 'ok';
        }
    } catch (e) {
        outcome = 'failed';
    } finally {
        setAsking(false);
        state.abort = null;
    }
    if (outcome === 'ok') {
        toast('刷新前的那一问已经收回来了', 'ok');
    } else if (outcome === 'ended') {
        round.setNote('这一轮在服务端已经结束了 —— 结果或中止原因已经写进这个会话，重新打开就能看到');
    } else if (outcome === 'stopped') {
        round.setNote('已手动停止');
    } else {
        round.setError('没能把刷新前的那一问接回来（连接不稳定，或服务端已经重启）。'
            + '服务端那边这一轮跑完了的话，结论会留在这个会话里。');
    }
    round.finish();
    if (state.pending && state.pending.round === round) { state.pending = null; }
    // 没接回来的话存档留着：下次刷新 / 下次打开还能再试一次
    if (outcome !== 'failed') { clearLiveAsk(); }
}

/**
 * 服务端说"这一次提问落在哪个会话上"，以它为准。
 *
 * <p>两种情况页面记的会和它对不上：一是刷新回来接着收时页面还按老 key 走；二是用户在别的标签页
 * 切过项目，服务端发现"这个会话属于另一个项目"之后会在当前项目里另起一个会话
 * （见 AnalysisService.ensureSession）。页面跟着换，下一次提问才不会又带着那个不属于本项目的 key。
 */
function adoptSessionKey(sessionKey) {
    if (!sessionKey || sessionKey === state.sessionKey) { return; }
    state.sessionKey = sessionKey;
    if (state.pending) { state.pending.sessionKey = sessionKey; }
    updateLiveAskSession(sessionKey);
}

/**
 * 一轮提问的开始 / 结束都经这里：只管**状态与那颗圆按钮的样子**。
 *
 * <p>圆按钮（`#btn-go`）是一颗两用：不分析时 ▶「开始分析」，分析中 ■「停止」——
 * 所以这里换的是它的类、提示与图标，**不换节点**（点哪一次都走 {@link askOrStop}）。
 * 输入区折叠起来时这颗按钮**仍在框里那一行上**（收起只藏输入框、附件、上传日志与提示），
 * 所以折叠态也停得掉 —— 见 {@link syncAskbox}。
 */
function setAsking(v) {
    state.asking = v;
    const go = $('btn-go');
    if (go) {
        go.classList.toggle('stop', v);
        go.title = v ? '停止（这一轮已经在跑了）' : '开始分析（Ctrl+Enter）';
        go.setAttribute('aria-label', v ? '停止' : '开始分析');
    }
    const icon = $('btn-go-icon');
    if (icon) { icon.textContent = v ? '■' : '▶'; }
    // 折叠态那一行摘要要跟着变成"正在分析…"（停止入口就是这颗圆按钮，不用另补一颗）
    syncAskbox();
}

/**
 * 把"这条连接在浏览器这边是怎么断的"上报给服务端（只记日志，不改任何东西）。
 *
 * <p>为什么需要它：服务端只看得见"往这条连接写不进去了"，而下面两件事的处置完全不同 ——
 * 用户刷新 / 关页面（人的操作，不用查链路）与"页面开着、可见、网络也在线，连接却被重置了"
 * （要查中间设备或终端网络）。浏览器这一侧知道答案，服务端那一侧永远猜不出来。
 *
 * <p>用 sendBeacon 发（页面卸载时也能出去），拿不到就退回 keepalive fetch；
 * 上报本身失败什么都不影响 —— 这是排查用的旁路，绝不能让页面再弹一个错。
 *
 * @param reason 'eof' 流无声结束 / 'pagehide' 页面正在卸载 / 'hidden' 切到后台 /
 *               'fetch-error' 读流报错 / 'abort' 页面主动断开（连点两次停止）
 * @param round  这一轮的现场（可为 null）：起跑时刻与最后一条事件的时刻
 * @param sessionKey 这一轮落在哪个会话上（中途切走时 state.sessionKey 已经变了，不能拿它顶替）
 */
function reportDisconnect(reason, round, sessionKey) {
    try {
        const payload = {
            sessionKey: sessionKey || state.sessionKey || '',
            reason: reason,
            visibility: document.visibilityState || '',
            online: navigator.onLine !== false,
            lastEventAgoMs: round && round.lastEventAt ? (Date.now() - round.lastEventAt) : -1,
            elapsedMs: round && round.startedAt ? (Date.now() - round.startedAt) : -1
        };
        const body = JSON.stringify(payload);
        if (navigator.sendBeacon) {
            navigator.sendBeacon('/api/ask/disconnect', new Blob([body], { type: 'application/json' }));
            return;
        }
        fetch('/api/ask/disconnect', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: body,
            keepalive: true
        }).catch(function () { /* 上报失败无所谓 */ });
    } catch (e) { /* 同上：这条路上任何异常都不该影响页面 */ }
}

async function readSse(res, round) {
    const reader = res.body.getReader();
    const decoder = new TextDecoder('utf-8');
    let buf = '';
    for (;;) {
        const chunk = await reader.read();
        if (chunk.done) { break; }
        buf += decoder.decode(chunk.value, { stream: true });
        let idx;
        while ((idx = buf.indexOf('\n\n')) >= 0) {
            const raw = buf.slice(0, idx);
            buf = buf.slice(idx + 2);
            handleSse(raw, round);
        }
    }
}

function handleSse(raw, round) {
    const dataLines = raw.split(/\r?\n/).filter(function (l) { return l.indexOf('data:') === 0; });
    if (!dataLines.length) { return; }
    const json = dataLines.map(function (l) { return l.slice(5).trim(); }).join('');
    let evt;
    try { evt = JSON.parse(json); } catch (e) { return; }
    dispatchSse(evt, round);
}

/**
 * 处理一条事件 —— 在线推来的（handleSse）与断线续看补来的（reattachStream）走的是同一条路，
 * 两边的渲染与状态机完全一致，不会出现"续看回来长得不一样"。
 *
 * <p>`evt.seq` 是服务端给每条事件的序号：页面拿它当续看的游标（since），
 * 所以漏掉的那几条能精确补上、已经收到过的不会重复渲染。
 */
function dispatchSse(evt, round) {
    if (typeof evt.seq === 'number') {
        if (evt.seq > round.lastSeq) { round.lastSeq = evt.seq; }
    } else {
        // 服务端没给序号（老版本）时退化成"数收到的条数"，当游标也够用
        round.lastSeq += 1;
    }
    const d = evt.data || {};
    // 每来一条事件都记一次时刻：连接断掉时要靠它说清"断之前已经静默了多久"
    round.lastEventAt = Date.now();
    switch (evt.type) {
        case 'status':
            round.setStatus(d.message || '');
            break;
        case 'content':
            round.appendContent(d.text || '');
            break;
        case 'reasoning':
            round.appendReasoning(d.text || '');
            break;
        case 'discard':
            round.discard();
            break;
        case 'tool':
            round.noteTool();
            round.setPhase(d.name, d.round);
            break;
        case 'question':
            // 内核在反问：这次提问会一直挂着等人作答（见 docs/adr/0007-ask-user-over-acp.md）
            round.showQuestion(d);
            break;
        case 'error':
            round.sawError = true;
            round.setError(d.message || '分析失败');
            toast(d.message || '分析失败', 'err');
            break;
        case 'done':
            round.sawDone = true;
            round.setSummary(d);
            // 服务端把这一轮真正落在哪个会话上回给我们：可能是它另起的（见 AnalysisService.ensureSession）
            adoptSessionKey(d.sessionKey);
            break;
        default:
            break;
    }
}

/** 工具名 → 界面上的一行进度词。只显示"正在干什么"，不铺开每次调用的明细。 */
const TOOL_PHASE = {
    list_projects: '查看项目',
    list_dir: '浏览目录',
    find_files: '查找文件',
    search_code: '检索代码',
    read_file: '读取代码',
    list_logs: '查看日志',
    search_log: '检索日志',
    read_log: '读取日志'
};

/**
 * 创建一个会随流式增量更新的助手气泡。
 *
 * @param question       本次提问的问题原文 —— 被预算暂停时要用它做「继续查」（同一个问题接着查）
 * @param exportQuestion 回答下面「导出图片」要写进图里的提问（含「继续查」前缀与附件说明）
 */
function createStreamingBubble(question, exportQuestion) {
    const box = $('messages');
    const el = document.createElement('div');
    el.className = 'msg assistant';
    el.innerHTML = '<div class="avatar">AI</div><div class="bubble">' +
        '<div class="r-status"><span class="badge err hidden"></span><span class="spinner"></span>' +
        '<span class="s-text">准备中…</span><span class="s-extra"></span></div>' +
        '<details class="reasoning-box hidden"><summary>思考过程（点击展开）</summary><div class="inner"></div></details>' +
        '<div class="md typing"></div>' +
        '<div class="qa-slot"></div>' +
        '<div class="r-foot hidden"></div>' +
        '<div class="r-resume-slot"></div>' +
        '<div class="r-mark-slot"></div>' +
        '<div class="r-export-slot"></div>' +
        '</div>';
    box.appendChild(el);

    const statusEl = el.querySelector('.r-status');
    const statusBadgeEl = el.querySelector('.r-status .badge');
    const statusSpinnerEl = el.querySelector('.r-status .spinner');
    const statusTextEl = el.querySelector('.r-status .s-text');
    const statusExtraEl = el.querySelector('.r-status .s-extra');
    const mdEl = el.querySelector('.md');
    const reasonBox = el.querySelector('.reasoning-box');
    const reasonSummaryEl = el.querySelector('.reasoning-box summary');
    const reasonInner = el.querySelector('.reasoning-box .inner');
    const footEl = el.querySelector('.r-foot');
    const resumeSlot = el.querySelector('.r-resume-slot');
    const markSlot = el.querySelector('.r-mark-slot');
    const exportSlot = el.querySelector('.r-export-slot');
    const questionSlot = el.querySelector('.qa-slot');

    let content = '';
    let reasoning = '';
    let contentDirty = false;
    let reasonDirty = false;
    let timer = null;
    // 状态行：后端只推"正在干什么"，耗时和输出量由这里每秒补上。
    // "第 N 轮：模型思考中…"可能持续几分钟，没有这两个数字就看不出是在跑还是卡住了。
    let statusText = '准备中…';
    let statusSince = Date.now();
    let statusTicking = true;
    /** 本次提问已经执行过多少次只读工具（进度行里显示，让"还要等多久"有参照）。 */
    let toolCalls = 0;
    let lastTickSec = 0;

    function fmtSec(sec) {
        if (sec < 60) { return sec + 's'; }
        const m = Math.floor(sec / 60);
        const s = sec % 60;
        return m + 'm' + (s < 10 ? '0' : '') + s + 's';
    }

    function fmtChars(n) {
        if (n < 1000) { return n + ' 字'; }
        return (n / 1000).toFixed(n < 10000 ? 1 : 0) + 'k 字';
    }

    function renderStatus() {
        statusTextEl.textContent = statusText;
        statusSpinnerEl.classList.toggle('hidden', !statusTicking);
        const bits = [];
        if (statusTicking) {
            const sec = Math.floor((Date.now() - statusSince) / 1000);
            if (sec >= 1) { bits.push('已 ' + fmtSec(sec)); }
            if (reasoning.length) { bits.push('思考已 ' + fmtChars(reasoning.length)); }
            if (content.length) { bits.push('正文已 ' + fmtChars(content.length)); }
            if (toolCalls) { bits.push('已查 ' + toolCalls + ' 次'); }
            // 模型阶段十几秒一个字都没来，多半是上游在排队（DeepSeek 排队期间只回 keep-alive 注释）
            if (sec >= 15 && !reasoning.length && !content.length && statusText.indexOf('思考中') >= 0) {
                bits.push('暂无增量，可能在上游排队');
            }
        }
        statusExtraEl.textContent = bits.length ? '（' + bits.join(' · ') + '）' : '';
    }

    /**
     * 跟着滚动到底部 —— 但只在**这个气泡正挂在当前会话的消息列表里**时。
     *
     * <p>一轮提问跑到一半被切走之后，它还在继续更新（流是按会话独立的），此时 `#messages`
     * 里显示的是别的会话。无条件滚到底会把别人正在翻的历史一次次拽到底部。
     */
    function scrollIfVisible() {
        if (el.parentNode === box) { box.scrollTop = box.scrollHeight; }
    }

    /** 换一句状态文案；ticking=true 带转圈和计时（模型思考 / 执行工具），false 是纯提示。 */
    function setStatusState(text, ticking) {
        statusText = text;
        statusSince = Date.now();
        statusTicking = ticking;
        lastTickSec = 0;
        statusBadgeEl.classList.add('hidden');
        statusEl.classList.remove('hidden');
        renderStatus();
        scrollIfVisible();
    }

    function flush() {
        if (contentDirty) {
            mdEl.innerHTML = renderMarkdown(content);
            contentDirty = false;
            scrollIfVisible();
        }
        if (reasonDirty) {
            // 思考增量可能一秒上百条，不能每条都重写 DOM：每 140ms 合一次
            const stick = reasonInner.scrollHeight - reasonInner.scrollTop - reasonInner.clientHeight < 24;
            reasonInner.textContent = reasoning;
            reasonDirty = false;
            if (stick) { reasonInner.scrollTop = reasonInner.scrollHeight; }
            reasonSummaryEl.textContent = '思考过程（点击展开 · ' + fmtChars(reasoning.length) + '）';
        }
        if (statusTicking) {
            const sec = Math.floor((Date.now() - statusSince) / 1000);
            if (sec !== lastTickSec) {
                lastTickSec = sec;
                renderStatus();
            }
        }
    }

    // 折叠着的时候 scrollTop 是无意义的，展开时直接跳到最新
    reasonBox.addEventListener('toggle', function () {
        if (reasonBox.open) { reasonInner.scrollTop = reasonInner.scrollHeight; }
    });

    timer = setInterval(flush, 140);

    return {
        /** 这个流式气泡的根节点：切换会话把 #messages 清空后，靠它把气泡挂回去（见 state.pending）。 */
        el: el,
        appendContent: function (t) {
            content += t;
            contentDirty = true;
            // 模型已经开始写正文了，状态行不该还挂着"模型思考中"
            if (statusTicking && statusText.indexOf('思考中') >= 0) {
                statusText = statusText.replace('模型思考中', '正在输出回答');
            }
        },
        appendReasoning: function (t) {
            reasoning += t;
            reasonDirty = true;
            reasonBox.classList.remove('hidden');
        },
        discard: function () {
            content = '';
            reasoning = '';
            reasonInner.textContent = '';
            reasonSummaryEl.textContent = '思考过程（点击展开）';
            reasonDirty = false;
            mdEl.innerHTML = '';
            contentDirty = false;
        },
        setStatus: function (text) {
            setStatusState(text, true);
        },
        setNote: function (text) {
            setStatusState(text, false);
        },
        setPhase: function (name, round) {
            setStatusState('正在' + (TOOL_PHASE[name] || '分析') + '…'
                + (round ? '（第 ' + round + ' 轮）' : ''), true);
        },
        noteTool: function () {
            toolCalls++;
        },
        /**
         * 内核在反问用户（第 8 个事件）：把一张可作答的卡片挂进这个气泡。
         *
         * <p>卡片只在"这一轮真的在等着"的时候出现，所以状态行同时改成"等你确认…"——
         * 否则页面上看起来就像模型卡住了。
         *
         * <p>选项标签就是要回给内核的值（内核那边 selected 里放的是标签），所以选项按原文提交，
         * 页面上也不做任何改写。
         */
        showQuestion: function (d) {
            const items = (d && d.questions) || [];
            if (!items.length) { return; }
            // 续看会把断线期间漏掉的事件补回来，反问事件可能因此来第二遍：
            // 同一个取件号只挂一张卡片，别让页面上出现两张一样的问卷（答了第一张就够）
            const qid = d.id || '';
            for (let i = 0; i < questionSlot.children.length; i++) {
                if (questionSlot.children[i].dataset.qid === qid) { return; }
            }
            const card = document.createElement('div');
            card.className = 'qa-card';
            card.dataset.qid = d.id || '';
            const head = document.createElement('div');
            head.className = 'qa-head';
            head.textContent = '需要你确认后继续';
            card.appendChild(head);
            const blocks = [];
            items.forEach(function (q, index) {
                const block = document.createElement('div');
                block.className = 'qa-q';
                const title = document.createElement('div');
                title.className = 'qa-title';
                title.textContent = (q.header ? q.header + '：' : '') + (q.question || '');
                block.appendChild(title);

                const options = q.options || [];
                const inputs = [];
                if (options.length) {
                    const list = document.createElement('div');
                    list.className = 'qa-opts';
                    options.forEach(function (o) {
                        const label = document.createElement('label');
                        label.className = 'qa-opt';
                        const input = document.createElement('input');
                        input.type = q.multiSelect ? 'checkbox' : 'radio';
                        // 同一题内的单选项互斥；不同题之间不能互相影响
                        input.name = 'qa-' + d.id + '-' + index;
                        input.value = o.label;
                        label.appendChild(input);
                        const text = document.createElement('span');
                        text.textContent = o.label;
                        label.appendChild(text);
                        if (o.description) {
                            const desc = document.createElement('span');
                            desc.className = 'qa-desc';
                            desc.textContent = o.description;
                            label.appendChild(desc);
                        }
                        list.appendChild(label);
                        inputs.push(input);
                    });
                    block.appendChild(list);
                }

                const custom = document.createElement('input');
                custom.type = 'text';
                custom.className = 'qa-custom';
                custom.placeholder = options.length ? '也可以直接写你的答案…' : '写下你的答案…';
                block.appendChild(custom);

                blocks.push({ id: q.id, inputs: inputs, custom: custom, el: block });
                card.appendChild(block);
            });

            const row = document.createElement('div');
            row.className = 'qa-row';
            const submit = document.createElement('button');
            submit.className = 'btn primary';
            submit.textContent = '提交作答';
            const tip = document.createElement('span');
            tip.className = 'qa-tip';
            tip.textContent = '没作答的问题会按「你来决定」回给 AI';
            row.appendChild(submit);
            row.appendChild(tip);
            card.appendChild(row);
            submit.addEventListener('click', function () {
                submitQuestion(card, blocks, submit, tip, function () {
                    // 答复已经送到内核，模型这就接着往下走了：状态行不能还停在"等你确认"
                    setStatusState('正在接着查…', true);
                });
            });

            questionSlot.appendChild(card);
            setStatusState('等你确认…', false);
        },
        setSummary: function (d) {
            statusTicking = false;
            statusEl.classList.add('hidden');
            const bits = [];
            if (d.rounds) { bits.push(d.rounds + ' 轮'); }
            if (d.thinkingLevel) { bits.push('思考 ' + d.thinkingLevel); }
            if (d.cancelled) { bits.push('未形成结论'); }
            else if (d.stopped) { bits.push('用户中止'); }
            bits.push(((d.elapsedMs || 0) / 1000).toFixed(1) + 's');
            // 模型 / 工具 / 代码同步 三段耗时分开显示：一眼看出时间花在哪
            const sub = [];
            if (d.modelMs) { sub.push('模型 ' + (d.modelMs / 1000).toFixed(1) + 's'); }
            if (d.toolMs) { sub.push('工具 ' + (d.toolMs / 1000).toFixed(1) + 's'); }
            if (d.syncMs) { sub.push('同步 ' + (d.syncMs / 1000).toFixed(1) + 's'); }
            // 被预算暂停不是失败：脚注说清"已暂停"（而不是"完成"），下面再挂一颗「继续查」，
            // 点一下就用更多预算接着查同一个问题。d 里带的正是契约新增的那几个字段。
            footEl.textContent = (d.cancelled ? '已取消' : d.paused ? '已暂停' : '完成') + ' · ' + bits.join(' · ')
                + (sub.length ? '（' + sub.join(' · ') + '）' : '');
            footEl.classList.remove('hidden');
            if (d.paused && question) {
                resumeSlot.innerHTML = '';
                resumeSlot.appendChild(buildResumeRow(d, question));
            }
            // 解决标注：这一轮的回答消息 id + 没人标过时算的那一档（统计行随后才落库，
            // 所以这里只是把默认选中的那颗点亮，用户点了才会往服务端写）
            // 空中止（用户叫停、还没写出结论）不是一次可评价的提问：不挂标注按钮，
            // 也不按默认值算已解决（服务端已经给了 cancelled + markDefault=null）。
            if (d.messageId && !d.cancelled) {
                markSlot.innerHTML = '';
                markSlot.appendChild(buildMarkRow(d.messageId, {
                    status: '',
                    defaultCode: d.markDefault
                }));
            }
            // 首屏换成"回答 + 折叠的过程"：流式期间只能按到达顺序铺，收尾时才知道标题从哪开始。
            const parts = splitAnswerText(content, d.answerChars);
            if (parts.answer && parts.narrative.trim()) {
                mdEl.innerHTML = answerBoxHtml(parts.answer) + narrativeBoxHtml(parts.narrative);
                contentDirty = false;
                // 过程折起来之后气泡会变矮，滚到答案这一屏，别让用户停在"已经不存在"的底部
                scrollIfVisible();
            }
            // 到这里这一轮已经完成（成功或软停后收口）；只有干净回答才给导出：
            // 空中止 / 失败 / 只有兜底说明的那几种，导出去就是一份"没有回答"的文件。
            const exportAnswer = parts.answer || content;
            if (!d.cancelled && d.answerChars > 0
                    && String(exportAnswer || '').trim() && String(exportQuestion || '').trim()) {
                exportSlot.innerHTML = '';
                exportSlot.appendChild(buildAnswerExportRow({
                    question: exportQuestion,
                    answer: exportAnswer,
                    id: d.messageId,
                    projectKey: state.me && state.me.currentProject ? state.me.currentProject.projectKey : '',
                    projectName: state.me && state.me.currentProject
                        ? (state.me.currentProject.displayName || state.me.currentProject.projectKey) : ''
                }));
            }
        },
        setError: function (text) {
            // 先设文案（setStatusState 会清掉旧的失败标记），再把标记挂回去
            setStatusState(text, false);
            statusBadgeEl.textContent = '失败';
            statusBadgeEl.classList.remove('hidden');
            mdEl.classList.remove('typing');
        },
        finish: function () {
            if (timer) { clearInterval(timer); }
            flush();
            mdEl.classList.remove('typing');
            if (!content) {
                mdEl.innerHTML = '<span class="hint">（没有返回内容）</span>';
            }
        }
    };
}

/**
 * 提交一次作答：把卡片上的选择收成内核要的形状，POST 给服务端。
 *
 * <p>形状照内核的约定（见 docs/adr/0007-ask-user-over-acp.md）：{@code {id, answers:[{id, selected:[标签], custom?}]}}。
 * 单选时"既选了选项、又写了自定义文本"两条都发 —— 内核把它当普通工具结果读，
 * 两条信息都在，比替用户丢掉一条更接近他的原意。
 *
 * @param onSubmitted 收下之后的回调（让状态行从"等你确认"回到"正在接着查"）
 */
async function submitQuestion(card, blocks, btn, tip, onSubmitted) {
    const answers = blocks.map(function (b) {
        const selected = b.inputs.filter(function (i) { return i.checked; })
            .map(function (i) { return i.value; });
        const custom = b.custom.value.trim();
        const a = { id: b.id, selected: selected };
        if (custom) { a.custom = custom; }
        return a;
    });
    btn.disabled = true;
    tip.textContent = '正在提交…';
    try {
        await api('POST', '/api/ask/answer', { id: card.dataset.qid, answers: answers });
    } catch (e) {
        btn.disabled = false;
        tip.textContent = '没送达：' + e.message;
        return;
    }
    // 收下之后就不再可改：这份答案已经交给内核了，页面上只留一个"我答了什么"的痕迹
    card.classList.add('done');
    blocks.forEach(function (b, i) {
        b.inputs.forEach(function (input) { input.disabled = true; });
        b.custom.disabled = true;
        const parts = [];
        if (answers[i].selected.length) { parts.push('已选：' + answers[i].selected.join('、')); }
        if (answers[i].custom) { parts.push('补充：' + answers[i].custom); }
        const said = document.createElement('div');
        said.className = 'qa-said';
        said.textContent = parts.length ? parts.join('　') : '你来决定';
        b.el.appendChild(said);
    });
    btn.remove();
    tip.textContent = '已提交，AI 会接着往下查';
    // 答完就把这份问卷收起来：标题那一行兼作开关，点它还能再展开（见 setCollapsed）。
    // 收起只影响显示 —— 答案在提交那一刻就交给内核了，回执（.qa-said）不能删，展开还要看它
    const head = card.querySelector('.qa-head');
    if (head) {
        const note = document.createElement('span');
        note.className = 'qa-head-note';
        note.textContent = '已作答';
        const toggle = document.createElement('button');
        toggle.type = 'button';
        toggle.className = 'qa-toggle';
        const setCollapsed = function (collapsed) {
            card.classList.toggle('collapsed', collapsed);
            toggle.textContent = collapsed ? '展开' : '收起';
            toggle.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
            toggle.title = collapsed ? '展开看这次答了什么' : '收起这张问卷';
        };
        toggle.addEventListener('click', function () {
            setCollapsed(!card.classList.contains('collapsed'));
        });
        // 整行都能点（鼠标顺手），点在按钮上时只算按钮那一次 —— 否则冒泡上来会连按两下、等于没反应
        head.addEventListener('click', function (e) {
            if (e.target === toggle) { return; }
            setCollapsed(!card.classList.contains('collapsed'));
        });
        head.appendChild(note);
        head.appendChild(toggle);
        setCollapsed(true);
    }
    if (typeof onSubmitted === 'function') { onSubmitted(); }
}

/* ============================================================ 我的空间 */
async function loadWorkspace() {
    try {
        const w = await api('GET', '/api/workspace/me');
        $('workspace-summary').innerHTML =
            '项目 <b>' + escapeHtml(w.projectName || '-') + '</b> 的共享空间：<span class="mono">'
            + escapeHtml(w.path) + '</span> ｜ 共 ' + w.count + ' 个仓库副本，占用 <b>'
            + escapeHtml(w.totalText) + '</b> ／ 配额 ' + w.projectQuotaMb + ' MB ｜ 空闲超过 ' + w.ttlDays + ' 天自动清理';
        const tb = $('workspace-rows');
        tb.innerHTML = '';
        if (!w.items.length) {
            tb.innerHTML = '<tr><td colspan="6"><div class="empty">这个项目还没有拉取过代码。在「智能问答」里选好分支提问就会自动创建。</div></td></tr>';
        }
        w.items.forEach(function (it) {
            const tr = document.createElement('tr');
            tr.innerHTML = '<td>' + escapeHtml(it.repoKey || '-') + '</td>' +
                '<td class="mono" style="font-size:12px">' + escapeHtml(it.branch || '-') + '</td>' +
                '<td>' + statusBadge(it.status) + '</td>' +
                '<td>' + escapeHtml(it.sizeText) + '</td>' +
                '<td style="font-size:12px">' + fmtTime(it.lastAccessAt) + '（' + (it.accessCount || 0) + ' 次）</td>' +
                '<td></td>';
            tr.lastElementChild.appendChild(btn('删除', async function () {
                if (!confirm('删除本项目里 ' + it.repoKey + ' 的代码副本？下次提问会自动重新拉取。')) { return; }
                try {
                    const r = await api('DELETE', '/api/workspace/me/' + it.repoKey);
                    toast(r.message || '已删除', 'ok');
                } catch (e) {
                    toast('删除失败：' + e.message, 'err');
                }
                await loadWorkspace();
            }, 'danger'));
            tb.appendChild(tr);
        });

        const policy = await api('GET', '/api/workspace/policy');
        $('policy-body').innerHTML = '<ul style="margin:0;padding-left:20px">' +
            policy.rules.map(function (r) { return '<li>' + escapeHtml(r) + '</li>'; }).join('') + '</ul>' +
            '<div class="hint" style="margin-top:8px">定时清理 cron：<span class="mono">'
            + escapeHtml(policy.cleanupCron) + '</span></div>';
    } catch (e) {
        toast('加载空间信息失败：' + e.message, 'err');
    }
}

function statusBadge(s) {
    if (s === 'READY') { return '<span class="badge ok">就绪</span>'; }
    if (s === 'SYNCING') { return '<span class="badge warn">同步中</span>'; }
    if (s === 'ERROR') { return '<span class="badge err">异常</span>'; }
    return '<span class="badge">' + escapeHtml(s || '-') + '</span>';
}

async function clearMySpace() {
    if (!confirm('确定清空本项目的全部共享代码副本？其他人下次提问会重新拉取（会重新消耗时间和磁盘）。')) { return; }
    try {
        const r = await api('DELETE', '/api/workspace/me');
        toast(r.message || '已清空', 'ok');
    } catch (e) {
        toast('清空失败：' + e.message, 'err');
    }
    await loadWorkspace();
}

/* ============================================================ 管理员 */

async function loadAdminWorkspace() {
    try {
        const w = await api('GET', '/api/workspace/all');
        $('admin-summary').innerHTML = '共 <b>' + w.count + '</b> 个项目空间（上限 ' + w.maxCount + '），总占用 <b>'
            + escapeHtml(w.totalText) + '</b> ／ 上限 ' + w.totalQuotaMb + ' MB ｜ 空闲 ' + w.ttlDays + ' 天自动清理';
        const tb = $('admin-rows');
        tb.innerHTML = '';
        if (!w.items.length) {
            tb.innerHTML = '<tr><td colspan="7"><div class="empty">当前没有任何空间</div></td></tr>';
        }
        w.items.forEach(function (it) {
            const tr = document.createElement('tr');
            tr.innerHTML = '<td class="mono" style="font-size:12px">' + escapeHtml(it.workspaceKey) + '</td>' +
                '<td>' + escapeHtml(it.projectName || it.projectKey || '-') + '</td>' +
                '<td class="mono" style="font-size:12px">' + escapeHtml(it.repoKey || '-')
                + ' · ' + escapeHtml(it.branch || '-') + '</td>' +
                '<td>' + statusBadge(it.status) + '</td>' +
                '<td>' + escapeHtml(it.sizeText) + '</td>' +
                '<td style="font-size:12px">' + fmtTime(it.lastAccessAt) + '</td>' +
                '<td></td>';
            tr.lastElementChild.appendChild(btn('删除', async function () {
                if (!confirm('删除该空间？')) { return; }
                await api('DELETE', '/api/workspace/' + it.id);
                await loadAdminWorkspace();
            }, 'danger'));
            tb.appendChild(tr);
        });
    } catch (e) {
        toast('加载失败：' + e.message, 'err');
    }
}

async function runCleanup() {
    if (!confirm('立即执行一次清理？会删除过期空间、超配额的最久未使用空间、以及过期日志附件'
        + '（提问时真的用过的那几份日志被审计记录引用，不会删）。')) { return; }
    try {
        const r = await api('POST', '/api/workspace/cleanup');
        toast(r.summary + '（镜像仓库 ' + r.mirrorSizeText + '）', 'ok');
        await loadAdminWorkspace();
    } catch (e) {
        toast('清理失败：' + e.message, 'err');
    }
}

async function clearAllSpaces() {
    if (!confirm('确定清空【全部项目】的共享代码空间？该操作不可撤销，所有人下次提问都要重新拉取。')) { return; }
    if (!confirm('再确认一次：真的要清空全部空间吗？')) { return; }
    const r = await api('DELETE', '/api/workspace/all');
    toast(r.message || '已清空', 'ok');
    await loadAdminWorkspace();
}

/** 审计页这一屏的记录：详情弹窗直接从这里取，不再重新请求。 */
var auditItems = [];

/** 审计页的翻页状态：page 从 0 开始（与服务端一致），size 是每页条数。 */
var auditPage = 0;
var auditSize = 100;

/** 还能不能往前往后翻：由服务端的 hasPrev / hasNext 说了算，本地不自己猜。 */
var auditHasPrev = false;
var auditHasNext = false;

/**
 * 管理员：查看操作审计（谁在什么时候问了什么、让 AI 读过哪些代码）。
 * 分页在服务端做（审计是只追加的文本文件、没有索引，翻页要从最新往回数），这里只取一屏。
 */
async function loadAudit() {
    const rows = $('audit-rows');
    if (!rows) { return; }
    const summary = $('audit-summary');
    rows.innerHTML = '<tr><td colspan="12" class="hint">正在加载…</td></tr>';
    const qs = '?page=' + auditPage + '&size=' + auditSize
        + '&user=' + encodeURIComponent($('audit-user').value.trim())
        + '&from=' + encodeURIComponent($('audit-from').value)
        + '&to=' + encodeURIComponent($('audit-to').value)
        + '&mark=' + encodeURIComponent($('audit-mark') ? $('audit-mark').value : '');
    try {
        const r = await api('GET', '/api/admin/audit' + qs);
        if (!r.items && r.lines) {
            // 服务端还是改造前的版本（只返回原始文本行）——说清楚，省得以为是“没有记录”
            rows.innerHTML = '<tr><td colspan="12" class="hint" style="color:var(--danger)">'
                + '服务端还在跑旧版本（返回的是原始文本），请重启 start.bat 后再刷新本页。</td></tr>';
            return;
        }
        const items = r.items || [];
        auditItems = items;
        // 页码以服务端的回执为准，本地那个只是"我想看第几页"
        if (typeof r.page === 'number') { auditPage = r.page; }
        renderAuditPager(r);
        if (summary) { summary.textContent = auditSummaryText(r, items); }
        if (!items.length) {
            rows.innerHTML = '<tr><td colspan="12" class="hint">'
                + (r.truncated
                    ? '这一页没有记录：扫描已到上限，更早的记录没扫到 —— 请用用户名 / 日期 / 解决情况缩小范围。'
                    : '没有符合条件的记录（已经是最后一页）。')
                + '</td></tr>';
            return;
        }
        // 每行固定高度、单行截断：失败原因 / 备注全文挪进详情弹窗，不再把行撑高
        rows.innerHTML = items.map(function (it, i) {
            const ok = it.status === 'ok';
            return '<tr class="clickable" onclick="auditRowClick(event, ' + i + ')">'
                + '<td class="mono" style="font-size:12px"><div class="clamp1">'
                    + escapeHtml(it.time || '-') + '</div></td>'
                + '<td><div class="clamp1">' + escapeHtml(it.user || '-') + '</div></td>'
                + '<td><div class="clamp1">' + escapeHtml(clip(it.question, 400) || '-') + '</div></td>'
                + '<td class="mono" style="font-size:12px"><div class="clamp1">'
                    + escapeHtml(clip(it.branches, 200) || '-') + '</div></td>'
                + '<td><div class="clamp1">' + escapeHtml(it.model || '-') + '</div></td>'
                + '<td><div class="clamp1">' + escapeHtml(it.toolCalls || '0') + '</div></td>'
                + '<td><div class="clamp1">' + auditCodeCell(it) + '</div></td>'
                + '<td><div class="clamp1">' + auditTimeCell(it) + '</div></td>'
                + '<td><span class="badge ' + (ok ? 'ok' : 'err') + '">' + (ok ? '成功' : '失败') + '</span></td>'
                + '<td><div class="clamp1">' + auditMarkCell(it) + '</div></td>'
                + '<td class="mono" style="font-size:12px"><div class="clamp1">'
                    + escapeHtml(clip(it.toolTrace, 300) || '-') + '</div></td>'
                + '<td><button class="btn tiny" onclick="event.stopPropagation(); showAuditDetail(' + i + ')">详情</button></td>'
                + '</tr>';
        }).join('');
    } catch (e) {
        if (summary) { summary.textContent = ''; }
        auditItems = [];
        rows.innerHTML = '<tr><td colspan="12" class="hint" style="color:var(--danger)">加载失败：'
            + escapeHtml(e.message) + '</td></tr>';
    }
}

/**
 * 审计页说明行：第几页、本页几条、还有没有下一页。
 * 服务端扫描撞到上限（truncated）时明说"更早的记录没扫到"，**不假装到底了**；
 * 没有总数是因为审计文件永久保留，数一遍的代价与收益不成比例（服务端也不回 total）。
 */
function auditSummaryText(r, items) {
    const bits = ['第 ' + ((r.page || 0) + 1) + ' 页 · 本页 ' + items.length + ' 条'];
    if (r.truncated) {
        bits.push('扫描已到上限，更早的记录还没扫到 —— 请用用户名 / 日期 / 解决情况缩小范围');
    } else if (r.hasNext) {
        bits.push('后面还有');
    } else if (items.length) {
        bits.push('已经是最后一页');
    }
    if (items.length) { bits.push('点任意一行看完整内容'); }
    return bits.join(' · ');
}

/** 上一页 / 下一页的可用状态：以服务端回的 hasPrev / hasNext 为准，前端不自己猜。 */
function renderAuditPager(r) {
    auditHasPrev = !!r.hasPrev;
    auditHasNext = !!r.hasNext;
    const prev = $('audit-prev');
    const next = $('audit-next');
    if (prev) { prev.disabled = !auditHasPrev; }
    if (next) { next.disabled = !auditHasNext; }
    const sel = $('audit-size');
    if (sel && r.size) { sel.value = String(r.size); }
}

/** 条件变了就回第 1 页再查：原来那一页对应的是另一批数据。 */
function auditQuery() {
    auditPage = 0;
    loadAudit();
}

/**
 * 把**整个筛选范围**的问答导成**一个 Excel**（筛选条上的「导出问答 Excel」）。
 *
 * <p>用的是与 `loadAudit` 同一套筛选参数，但**不是"只导这一屏"**：服务端按筛选条件一页页往回翻，
 * 把范围内所有带问答快照的提问都收进来（上限见 `TranscriptService.MAX_ARCHIVE_RECORDS`）。
 * 表里一行一条问答、两列「提问 / 回答」，只有真有问答的那些行 —— 失败 / 中止的提问、
 * 本功能上线之前的提问不会出现。
 *
 * <p>所以这里**不再拿当前这一屏去判断"有没有可导出"**：这一屏恰好没有、更早的记录里有，也照样该导；
 * 真一条都没有时服务端回 404 并把原因写在 message 里，`downloadBlob` 会把它弹出来。
 */
function auditDownloadTranscripts() {
    const qs = '?user=' + encodeURIComponent($('audit-user').value.trim())
        + '&from=' + encodeURIComponent($('audit-from').value)
        + '&to=' + encodeURIComponent($('audit-to').value)
        + '&mark=' + encodeURIComponent($('audit-mark') ? $('audit-mark').value : '');
    toast('正在导出筛选命中的全部问答，量大的话要等一会儿…', 'ok');
    downloadBlob('/api/admin/audit/transcripts' + qs, '问答.xlsx');
}

function auditPrevPage() {
    if (!auditHasPrev) { return; }
    auditPage -= 1;
    loadAudit();
}

function auditNextPage() {
    if (!auditHasNext) { return; }
    auditPage += 1;
    loadAudit();
}

/** 改每页条数：同样回第 1 页（页码的含义跟着每页条数一起变了）。 */
function auditChangeSize() {
    const sel = $('audit-size');
    auditSize = parseInt(sel && sel.value, 10) || 100;
    auditPage = 0;
    loadAudit();
}

/** 审计页第 i 行 → 详情弹窗（i 是 loadAudit 里那一屏 items 的下标）。 */
function showAuditDetail(i) {
    const rec = auditItems[i];
    if (!rec) { return; }
    showRecordDetail(rec);
}

/**
 * 可点行的公共判断：整行能点开详情，但"按住鼠标划一段文字"松手时也会触发一次 click ——
 * 表格里有选中就直接不弹，否则用户只会看到弹窗跳出来、刚划好的内容没了（"复制不了"多半就是撞在这上面）。
 *
 * <p>只认"选中内容落在这一行里"：别处残留的选中不该让这行点不动。
 * 单击一下（mousedown 已经把选中收起来）时 selection 是收起的，所以正常点开详情不受影响。
 */
function rowClickOpensDetail(ev) {
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || !sel.anchorNode) { return true; }
    const row = ev && ev.currentTarget;
    return !(row && row.contains && row.contains(sel.anchorNode));
}

/** 审计表的行点击（带上"正在划字就不弹窗"的判断）。 */
function auditRowClick(ev, i) {
    if (rowClickOpensDetail(ev)) { showAuditDetail(i); }
}

/** 统计明细表的行点击（同上）。 */
function statsRowClick(ev, i) {
    if (rowClickOpensDetail(ev)) { showStatsDetail(i); }
}

/**
 * 审计表「代码/告警」列：把后端写在 note 里的代码用量与套取告警摘出来。
 * 只留徽章（一行放得下），告警全文看「详情」。
 */
function auditCodeCell(it) {
    const note = it.note || '';
    const m = note.match(/代码 (\d+)\/(\d+) 行/);
    const alarmAt = note.indexOf('[代码安全告警]');
    let html = '';
    if (m) {
        const cut = note.indexOf('已截断') >= 0;
        html += '<span class="badge ' + (cut ? 'warn' : 'ok') + '">' + m[1] + '/' + m[2] + ' 行</span>';
    }
    if (alarmAt >= 0) {
        html += '<span class="badge err">代码告警</span>';
    }
    return html || '<span class="hint">-</span>';
}

/**
 * 审计表「解决情况」列：这一次提问解没解决（已解决 / 未解决 / 不算问题）。
 *
 * 值由服务端给（有人标过取标注值，没人标过按默认值算，见 AskMarkService.attachMarks）；
 * 不是提问的记录（配置变更 / 日志下载 / 提问标注 / 问答下载）没有这一档，显示 '-'。
 *
 * **失败且没人标过的提问也是 '-'**：它没有默认档（跑挂了不等于问题没解决，不计入解决率）。
 * 所以「-」有两种含义 —— "这一行没有这一档"与"这次提问失败了、没算"，两种都不该被读成"未解决"。
 *
 * **"默认"两个字必须标出来**：那是没人动过、按"这次提问有没有结论"推出来的，
 * 不标出来管理员会把"没人标过、按默认算的已解决"当成有人真的点过已解决（两者含义差得远）。
 */
function auditMarkCell(it) {
    if (!it || !it.mark) { return '<span class="hint">-</span>'; }
    const cls = it.mark === 'resolved' ? 'ok' : (it.mark === 'unresolved' ? 'err' : 'warn');
    const who = it.markedByName || '';
    const title = who ? ('由 ' + who + ' 标注')
        : '没人标过，按默认值算：这次提问有结论算已解决（失败的那次没有默认档，压根不显示这一格）';
    return '<span class="badge ' + cls + '" title="' + escapeHtml(title) + '">'
        + escapeHtml(it.markLabel || it.mark) + '</span>'
        + (who ? '' : '<span class="hint" style="font-size:11px;margin-left:4px">默认</span>');
}

/** 总耗时（秒，保留 1 位）；没有就返回 '-'。审计接口的 elapsedMs 是字符串，"0" 也是真值，所以先转数字。 */
function auditTotalText(it) {
    const ms = Number(it && it.elapsedMs) || 0;
    return ms ? (ms / 1000).toFixed(1) + 's' : '-';
}

/** 耗时拆分（模型 / 工具 / 代码同步，后端写在 note 里），拿不到就返回空数组。 */
function auditSplitBits(it) {
    const note = (it && it.note) || '';
    const model = note.match(/模型 (\d+\.\d+s)（(\d+) 轮）/);
    const tool = note.match(/工具 (\d+\.\d+s)/);
    const sync = note.match(/同步 (\d+\.\d+s)/);
    const bits = [];
    if (model) { bits.push('模型 ' + model[1] + '/' + model[2] + ' 轮'); }
    if (tool) { bits.push('工具 ' + tool[1]); }
    if (sync) { bits.push('同步 ' + sync[1]); }
    return bits;
}

/**
 * 审计表「耗时」列：总耗时 + 模型 / 工具 / 代码同步三段拆分，压成一行（完整口径在「详情」里）。
 * 形如「232.5s 模型 214.3s/6 轮 · 工具 8.1s · 同步 12.4s」——一眼看出时间花在哪。
 */
function auditTimeCell(it) {
    const total = auditTotalText(it);
    const bits = auditSplitBits(it);
    if (!bits.length) { return escapeHtml(total); }
    return '<span class="mono">' + escapeHtml(total) + '</span>'
        + ' <span class="hint" style="font-size:11px">' + escapeHtml(bits.join(' · ')) + '</span>';
}

/** 清空筛选条件并从第 1 页重新查询。 */
function resetAuditFilter() {
    $('audit-user').value = '';
    $('audit-from').value = '';
    $('audit-to').value = '';
    if ($('audit-mark')) { $('audit-mark').value = ''; }
    auditPage = 0;
    loadAudit();
}

/* ============================================================ 记录详情弹窗（审计 / 统计共用） */

/**
 * 改版前「问题」落盘时的上限：超过就是被截断了（末尾补三个点）。
 * 只认"正好这么多字 + 三个点"这一种形状，免得把用户自己打的省略号当成截断。
 */
var OLD_QUESTION_CAP = 300;

/** 0 也算有值（提问 0 次、0 个字也是信息），空串 / null 才算缺失。 */
function numOrDash(v) {
    return (v === 0 || v) ? String(v) : '';
}

/**
 * 一条记录 → 「字段：值」列表。
 * 审计页与统计页明细的字段名略有不同（projectName/status/model…），这里对两种来源都做兼容。
 */
function recordDetailRows(rec) {
    const out = [];
    const type = rec.type || (rec.question !== undefined ? 'ask' : '');
    const typeText = type === 'ask' ? '提问'
        : (type === 'setting' ? '配置变更'
            : (type === 'attachment' ? '日志下载'
                : (type === 'ask_mark' ? '提问标注'
                    : (type === 'transcript' ? '问答下载' : type))));
    let who = rec.user || '';
    if (rec.userId) { who = who ? (who + '（账号 ID ' + rec.userId + '）') : ('账号 ID ' + rec.userId); }
    const project = rec.projectName || rec.projectKey || (rec.projectId ? '项目 #' + rec.projectId : '');
    const status = rec.status === 'ok' ? '成功' : (rec.status ? '失败' : '');
    const bits = auditSplitBits(rec);
    const elapsed = bits.length ? (auditTotalText(rec) + '（' + bits.join(' · ') + '）') : auditTotalText(rec);

    out.push(['时间', rec.time || '']);
    out.push(['类型', typeText]);
    out.push(['用户', who]);
    out.push(['项目', project]);
    out.push(['会话', rec.sessionKey || '']);
    // 「日志附件」这一行带现成的 HTML（每份一个「下载」按钮），所以放在第三格里；
    // 只有这次提问真的带过日志的记录才有这一行（数据来自审计接口的 attachments 字段）
    const attach = detailAttachments(rec);
    if (attach) { out.push(['日志附件', attach.text, attach.html]); }
    // 「问答原文」同样可能带现成的 HTML（一个下载链接）；只有提问收尾时**存过快照**的记录才有
    const tr = detailTranscript(rec);
    if (tr) { out.push(['问答原文', tr.text, tr.html]); }
    out.push(['问题全文', rec.question || '']);
    out.push(['分支', rec.branches || '']);
    // 这一轮实际读到的代码版本（repo=短 sha）。审计文件里不存这一项，只有 t_ask_record 有
    if (rec.commits) { out.push(['代码版本', rec.commits]); }
    out.push(['模型', rec.model || '']);
    out.push(['思考级别', rec.thinkingLevel || '']);
    out.push(['工具调用次数', numOrDash(rec.toolCalls)]);
    out.push(['答案字数', numOrDash(rec.answerChars)]);
    out.push(['耗时', elapsed]);
    out.push(['结果', status]);
    // 「解决情况」只有提问的行才有（服务端算好的：有人标过取标注值，没标过按默认值算）
    if (rec.mark) {
        out.push(['解决情况', (rec.markLabel || rec.mark)
            + (rec.markedByName ? '（' + rec.markedByName + ' 标注）'
                : '（没人标过，按默认值算：这次提问' + (rec.status === 'ok' ? '有结论' : '没有结论') + '）')]);
    }
    out.push(['工具轨迹全文', rec.toolTrace || '']);
    out.push(['备注全文', rec.note || '']);
    return out;
}

/**
 * 老记录的问题是在**落盘时**被截断的（改版前上限 300 字），页面再怎么改也变不出全文 ——
 * 直接在详情里说明白，省得用户以为是页面又截了一次、或者以为复制按钮坏了。
 * 只有"问题全文"这一行、且形状对得上才提示。
 */
function oldQuestionNote(row) {
    const v = row[1];
    if (row[0] !== '问题全文' || typeof v !== 'string') { return ''; }
    if (v.length !== OLD_QUESTION_CAP + 3 || v.slice(-3) !== '...') { return ''; }
    return '<div class="detail-note">这条是旧记录：当时「问题」落盘只留前 ' + OLD_QUESTION_CAP
        + ' 字，完整内容没有存进审计文件（改版后的新记录会留到 4000 字）。</div>';
}

/**
 * 详情里的「日志附件」：这次提问真的用过（进过模型上下文）的那几份日志，管理员可以直接下载。
 *
 * <p>数据来自审计接口（`AuditService` 的最后那个字段只记 id，服务端在这里回查名字与"还下不下得到"）。
 * 「下载」是个普通链接而不是脚本：文件最大 100MB，交给浏览器直接落盘，不在页面里缓冲成 Blob；
 * 服务端只对"被审计记录引用过"的附件开这个口子，附件没了就不给按钮、只说明已清理。
 *
 * @return {text, html} 两个版本 —— text 进「复制」用的纯文本，html 进弹窗（含按钮）
 */
function detailAttachments(rec) {
    const list = (rec && rec.attachments) || [];
    if (!list.length) { return null; }
    const names = [];
    const html = list.map(function (a) {
        const name = a.fileName || ('附件 #' + a.id);
        const size = a.sizeText ? '（' + a.sizeText + '）' : '';
        if (!a.available) {
            names.push(name + size + '（已清理）');
            return '<div>' + escapeHtml(name) + ' <span class="hint">'
                + escapeHtml(a.sizeText || '') + '（已清理，下载不到了）</span></div>';
        }
        names.push(name + size);
        return '<div>' + escapeHtml(name) + ' <span class="hint">' + escapeHtml(a.sizeText || '') + '</span>'
            + '<a class="btn tiny" style="margin-left:6px" href="/api/admin/audit/attachments/'
            + encodeURIComponent(a.id) + '">下载</a></div>';
    }).join('');
    return {
        text: names.join('、'),
        html: html + '<div class="hint" style="margin-top:4px">'
            + '取回的是这次提问交给我们分析的那份日志原文；管理员每下载一次都会记进审计。</div>'
    };
}

/**
 * 详情里的「问答原文」：这一问的提问与回答，管理员可以导成 Markdown 或一张长图。
 *
 * <p>与「日志附件」不同，这里走脚本而不是 `<a href>`：没有快照时服务端回的是
 * 404 + 一句说明，普通链接会把它存成一个打不开的文件；脚本能把这句说明用 toast 讲清楚。
 *
 * <p>`hasTranscript` 由服务端给（答面快照在不在）。所以：失败 / 中止的提问、以及本功能上线之前
 * 的老提问这一行**根本不出现** —— 而不是给一个点不动的按钮。
 *
 * <p>只留这两颗按钮：`.txt` 那种「下载问答」已经删掉了（要文本就导 Markdown），
 * 服务端 `/{id}?format=txt|md|json` 三种取法照旧，页面不再给 txt 入口。
 *
 * @return {text, html}；没有可导出的问答时返回 null
 */
function detailTranscript(rec) {
    if (!rec || rec.type !== 'ask' || !rec.hasTranscript || !rec.askRecordId) { return null; }
    const id = rec.askRecordId;
    return {
        text: '可导出（含提问与回答，与审计同寿）',
        html: '<div>这一问的提问与回答都已留存，可以导出成 Markdown，或导出成一张长图。'
            + '<button class="btn tiny tint-md" style="margin-left:6px" onclick="auditDownloadTranscriptMarkdown('
            + id + ')">导出 Markdown</button>'
            + '<button class="btn tiny tint-img" style="margin-left:6px" onclick="auditExportImage(this, '
            + id + ')">导出图片</button></div>'
            + '<div class="hint" style="margin-top:4px">文件里只有提问和回答；'
            + '这份快照与审计同寿，不受会话 7 天清理影响。管理员每取一次都会记进审计。</div>'
    };
}

/** 同一条问答的 Markdown 版（详情弹窗里的按钮）：服务端拼好标题与出处，这里只负责落盘。 */
function auditDownloadTranscriptMarkdown(id) {
    downloadBlob('/api/admin/audit/transcripts/' + encodeURIComponent(id) + '?format=md',
        '问答-' + id + '.md');
}

/**
 * 审计详情里的「导出图片」：从**永久快照**取题面与答面原文，再用会话里同一套 `txSheet` 画长图。
 *
 * <p>图仍然是浏览器画的，服务端只交原文（`?format=json`）—— 所以这里没有"服务端第二份正文出口"，
 * 也没有新增缓存：快照与审计同寿，取一次落一行审计。取不到（没有快照 / 权限不够）时把人话讲清楚，
 * 不给一张空图。
 *
 * <p>命名用统计行 id 而不是消息 id：审计页这一行本来就只有统计行 id，且它跨会话唯一。
 *
 * @param {HTMLButtonElement} btn 按钮（生成期间禁用）
 * @param {number} id 统计行 id
 */
async function auditExportImage(btn, id) {
    txSetBusy(btn, true);
    try {
        const res = await fetch('/api/admin/audit/transcripts/' + encodeURIComponent(id) + '?format=json');
        if (res.status === 401) { showLogin(); return; }
        if (!res.ok) {
            let msg = '取问答快照失败 HTTP ' + res.status;
            try {
                const j = await res.json();
                if (j && j.message) { msg = j.message; }
            } catch (e) { /* 不是 JSON 就用上面那句 */ }
            throw new Error(msg);
        }
        const d = await res.json();
        const q = String(d.question || '').trim();
        const a = String(d.answer || '').trim();
        if (!q || !a) {
            throw new Error('这一条没有完整的提问与回答');
        }
        await txExportPng(txSheet({ q: q, a: a }), txImageName(d.projectKey || d.projectName, id));
        toast('图片已导出', 'ok');
    } catch (e) {
        toast('导出图片失败：' + (e && e.message ? e.message : e), 'err');
    } finally {
        txSetBusy(btn, false);
    }
}

/* ------------------------------------------- 把一问一答导出去（长图 / Markdown）
 *
 * 两个出口，一套素材：`txSheet` 负责排版。
 *
 * **图片为什么在前端画**：回答是 Markdown，页面那套 `.md` 样式（代码块、表格、引用、粗体）是 CSS
 * 画出来的，服务端拼字串拼不出这个效果。所以：拿提问 / 回答文本 → 用页面自己的 renderMarkdown
 * 排成 DOM → 按固定宽度量高度 → 整份塞进 `<foreignObject>` 画到 canvas → 存成一张 PNG。
 * **Markdown 为什么也在前端拼**：会话里那段正文本来就是 Markdown，原样加两个标题就是最忠实的
 * 版本；多绕一趟服务端只会把格式改坏。审计页那边是另一条路：那边没有会话消息，只有服务端的
 * 永久快照，所以走 `/api/admin/audit/transcripts/{id}?format=md|json`。
 *
 * 会话里这两个出口只服务**当前这条回答**（`buildAnswerExportRow`）：问题取它前面最近的一条用户
 * 消息，只用当前消息里的提问与回答 —— 不经服务端、不写审计，消息被 7 天清理后入口随之消失。
 * 审计页那两个入口取的是快照（与审计同寿），每取一次都会落一行审计。
 *
 * 四个必须记住的点：
 * ① 导出的 SVG 文档里**没有 `html` 元素**，`:root` / `html[data-theme=…]` 都匹配不到，所以主题令牌
 *    要用 getComputedStyle 算出来、钉在 `.tx-sheet` 上（见 txTokens）；
 * ② 样式表从 `document.styleSheets` 的 `cssRules` 抄（同源才读得到）；
 * ③ PNG 必须先用 `--panel` 铺满，否则透明底贴到浅色文档里等于没字。
 * ④ **一次只出一张图**：超长内容靠降倍率适配，到硬边界仍放不下就失败，绝不重新切页成多张。
 */
/** 导出图片的版面宽度（CSS 像素）：与页面正文差不多宽，看着才像"浏览器里那样"。 */
const TX_IMG_WIDTH = 900;

/** 正常内容的输出倍率；超长时再往下调。 */
const TX_IMG_SCALE = 2;

/** 一张 PNG 的硬边界：单边、总面积与最低可读版面宽度。 */
const TX_IMG_MAX_SIDE = 32767;
const TX_IMG_MAX_AREA = 64000000;
const TX_IMG_MIN_WIDTH = 600;

/** 浏览器同时只排一张长图：大 canvas 很吃内存，跨按钮也不允许并发。 */
var txExporting = false;

/** 要搬进导出文档的主题令牌：颜色、字体、圆角、阴影全在内（少了哪个，那张纸上就会掉一档样式）。 */
const TX_TOKENS = ['--bg', '--panel', '--panel-soft', '--panel-hover', '--border', '--border-soft',
    '--border-strong', '--border-input', '--text', '--muted', '--muted-soft', '--text-soft',
    '--primary', '--primary-dark', '--primary-ink', '--primary-soft', '--primary-line', '--on-primary',
    '--brand-grad', '--success', '--success-ink', '--success-soft', '--success-line',
    '--danger', '--danger-ink', '--danger-soft', '--danger-line',
    '--warn', '--warn-ink', '--warn-soft', '--warn-line',
    '--code-bg', '--code-ink', '--font-display',
    '--radius', '--radius-sm', '--radius-xs', '--radius-pill',
    '--shadow', '--shadow-md', '--shadow-lg', '--ring'];

/** 取一个主题令牌在页面上的实际取值（导出时要用真实颜色，`var()` 在那边没有解析环境）。 */
function txToken(name) {
    const v = getComputedStyle(document.documentElement).getPropertyValue(name);
    return v ? v.trim() : '';
}

/**
 * 那张"纸"的 HTML：标题 + 提问 + 回答（走 renderMarkdown）。
 *
 * @param parts {q, a} 提问与回答正文
 */
function txSheet(parts) {
    return '<div class="tx-sheet">'
        + '<div class="tx-head"><div class="tx-title">智能问答 · 提问与回答</div></div>'
        + '<div class="tx-block"><div class="tx-label">提问</div>'
        + '<div class="tx-q">' + escapeHtml(parts.q || '（空）') + '</div></div>'
        + '<div class="tx-block"><div class="tx-label">回答</div>'
        + '<div class="md">' + renderMarkdown(parts.a || '（这一问没有回答正文）') + '</div></div>'
        + '<div class="tx-foot">WMS 智能分析平台 · 导出时间 ' + fmtTime(Date.now()) + '</div>'
        + '</div>';
}

/** Windows 文件名里不能出现的字符；项目标识是唯一来自数据的片段。 */
function txFileSegment(s) {
    return String(s == null ? '' : s)
        .replace(/[<>:"/\\|?*\u0000-\u001f]/g, '-')
        .replace(/[. ]+$/g, '')
        .trim()
        .slice(0, 48) || 'project';
}

/** 导出文件名（不带扩展名）：问答-{项目}-{时间}-{消息ID / 统计行ID}。图片与 Markdown 共用。 */
function txImageName(projectKey, id) {
    const d = new Date();
    const p = function (n) { return n < 10 ? '0' + n : String(n); };
    const stamp = d.getFullYear() + p(d.getMonth() + 1) + p(d.getDate())
        + '-' + p(d.getHours()) + p(d.getMinutes());
    return '问答-' + txFileSegment(projectKey) + '-' + stamp + '-' + txFileSegment(id || 'answer');
}

/**
 * 同一问一答的 Markdown 版：一级标题 + 一行出处 + 两个二级标题。
 *
 * <p>正文**原样交出**：会话里的回答本来就是 Markdown，包代码块或转义会让表格、代码块、强调
 * 全变成字面量。出处那一行与审计页的 `.md`（`TranscriptService.renderMarkdown`）保持同一形状，
 * 两边贴进文档看着是一回事。
 *
 * @param parts {q, a, project, model} 提问、回答、项目名、模型名
 */
function txMarkdown(parts) {
    const bits = [];
    if (parts.project) { bits.push('项目：' + parts.project); }
    if (parts.model) { bits.push('模型：' + parts.model); }
    bits.push('导出时间：' + fmtTime(Date.now()));
    return '# 智能问答 · 提问与回答\n\n'
        + '> ' + bits.join(' ｜ ') + '\n\n'
        + '## 提问\n\n' + String(parts.q || '').trim() + '\n\n'
        + '## 回答\n\n' + String(parts.a || '').trim() + '\n';
}

/** 存一份 Markdown 文件：带 BOM，记事本 / Office 才会认成 UTF-8，中文不会变成乱码。 */
function txSaveMarkdown(md, name) {
    saveBlob(new Blob(['\ufeff' + md], { type: 'text/markdown;charset=utf-8' }), name + '.md');
}

/** 把页面里那几份样式表的规则原样抄出来；某一份读不到就跳过，不让导出整个崩掉。 */
function txCss() {
    const out = [];
    for (let i = 0; i < document.styleSheets.length; i++) {
        let rules = null;
        try { rules = document.styleSheets[i].cssRules; } catch (e) { continue; }
        if (!rules) { continue; }
        for (let j = 0; j < rules.length; j++) { out.push(rules[j].cssText); }
    }
    return out.join('\n');
}

/** 令牌 + 正文字体栈，钉在 `.tx-sheet` 上（导出的文档里没有 html / body，`inherit` 落不到东西）。 */
function txTokens() {
    const bits = [];
    for (let i = 0; i < TX_TOKENS.length; i++) {
        const v = txToken(TX_TOKENS[i]);
        if (v) { bits.push(TX_TOKENS[i] + ':' + v); }
    }
    const family = getComputedStyle(document.body).fontFamily;
    if (family) { bits.push('font-family:' + family); }
    return '.tx-sheet{' + bits.join(';') + '}';
}

/** 在页面里按固定宽度把这张纸离屏排一遍，拿它的真实高度。 */
function txMeasure(html) {
    const box = document.createElement('div');
    box.style.cssText = 'position:fixed;left:-20000px;top:0;width:' + TX_IMG_WIDTH + 'px;'
        + 'pointer-events:none;z-index:-1';
    box.innerHTML = html;
    document.body.appendChild(box);
    const sheet = box.firstElementChild;
    return { box: box, h: Math.ceil(sheet.getBoundingClientRect().height) };
}

/**
 * 拼成一份 SVG（`foreignObject` 里放 XHTML 片段），可以直接喂给 `Image`。
 *
 * @param cssW/cssH DOM 排版尺寸（CSS px）
 * @param outW/outH 实际 PNG 尺寸（设备像素）；viewBox 让整张纸按倍率等比放大
 */
function txSvg(html, css, cssW, cssH, outW, outH) {
    const svgNs = 'http://www.w3.org/2000/svg';
    const xhtmlNs = 'http://www.w3.org/1999/xhtml';
    const svg = document.createElementNS(svgNs, 'svg');
    svg.setAttribute('xmlns', svgNs);
    svg.setAttribute('width', String(outW));
    svg.setAttribute('height', String(outH));
    svg.setAttribute('viewBox', '0 0 ' + cssW + ' ' + cssH);
    const fo = document.createElementNS(svgNs, 'foreignObject');
    fo.setAttribute('x', '0');
    fo.setAttribute('y', '0');
    fo.setAttribute('width', String(cssW));
    fo.setAttribute('height', String(cssH));
    const holder = document.createElementNS(xhtmlNs, 'div');
    holder.setAttribute('xmlns', xhtmlNs);
    holder.innerHTML = '<style>' + css + '</style>' + html;
    fo.appendChild(holder);
    svg.appendChild(fo);
    return new XMLSerializer().serializeToString(svg);
}

/** 把 data URL 装进 Image，等它解码完。 */
function txLoadImage(url) {
    return new Promise(function (ok, bad) {
        const img = new Image();
        img.onload = function () { ok(img); };
        img.onerror = function () { bad(new Error('图片渲染失败（浏览器拒绝了这段 SVG）')); };
        img.src = url;
    });
}

/**
 * 把这张纸画成一张 PNG 并交给浏览器下载。
 *
 * @param {string} html 已经排好的 `.tx-sheet`
 * @param {string} name 文件名（不带扩展名）
 * @return {{width:number,height:number,scale:number}} 实际输出尺寸
 */
async function txExportPng(html, name) {
    if (txExporting) { throw new Error('另一张图片正在生成，请稍候'); }
    txExporting = true;
    let m = null;
    try {
        if (document.fonts && document.fonts.ready) {
            try { await document.fonts.ready; } catch (e) { /* 字体没就绪也照画 */ }
        }
        m = txMeasure(html);
        const cssW = TX_IMG_WIDTH;
        const cssH = Math.max(120, m.h);
        const sideScale = Math.min(TX_IMG_MAX_SIDE / cssW, TX_IMG_MAX_SIDE / cssH);
        const areaScale = Math.sqrt(TX_IMG_MAX_AREA / (cssW * cssH));
        const scale = Math.min(TX_IMG_SCALE, sideScale, areaScale);
        if (!isFinite(scale) || scale * cssW < TX_IMG_MIN_WIDTH) {
            throw new Error('这一问太长，单张图片会小到无法阅读；请缩小提问范围后重试');
        }
        const outW = Math.max(1, Math.floor(cssW * scale));
        const outH = Math.max(1, Math.floor(cssH * scale));
        const css = txTokens() + '\n' + txCss() + '\n*{animation:none!important;transition:none!important}';
        const svg = txSvg(html, css, cssW, cssH, outW, outH);
        const img = await txLoadImage('data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg));
        const canvas = document.createElement('canvas');
        canvas.width = outW;
        canvas.height = outH;
        const ctx = canvas.getContext('2d');
        if (!ctx) { throw new Error('浏览器无法创建图片画布'); }
        const bg = txToken('--panel') || '#ffffff';
        ctx.fillStyle = bg;
        ctx.fillRect(0, 0, outW, outH);
        ctx.drawImage(img, 0, 0, outW, outH);
        const blob = await new Promise(function (ok, bad) {
            canvas.toBlob(function (b) {
                if (b) { ok(b); } else { bad(new Error('浏览器无法编码这张 PNG')); }
            }, 'image/png');
        });
        saveBlob(blob, name + '.png');
        return { width: outW, height: outH, scale: scale };
    } finally {
        if (m && m.box && m.box.parentNode) { m.box.parentNode.removeChild(m.box); }
        txExporting = false;
    }
}

/** 生成中禁用按钮，结束后恢复；调用方各自在 finally 里恢复。 */
function txSetBusy(btn, busy) {
    if (!btn) { return; }
    if (busy) {
        if (!btn.dataset.txLabel) { btn.dataset.txLabel = btn.textContent; }
        btn.disabled = true;
        btn.textContent = '生成中…';
    } else {
        btn.disabled = false;
        btn.textContent = btn.dataset.txLabel || '导出图片';
    }
}

/**
 * 一条用户回答下面的那一排：问题取消息链里最近一条用户消息。
 *
 * <p>两颗按钮、同一份素材：`导出图片` 走 canvas 画长图（异步、可能失败），`导出 Markdown` 是
 * 纯文本拼装（即时）。两颗都随消息一起消失（会话 7 天清理后就没有入口），也都不写审计 ——
 * 拿的是用户自己屏幕上那段字。
 */
function buildAnswerExportRow(info) {
    const row = document.createElement('div');
    row.className = 'r-export';

    const project = info.projectName || info.projectKey || '';
    const q = String(info.question || '').trim();
    const a = String(info.answer || '').trim();

    const md = document.createElement('button');
    md.type = 'button';
    md.className = 'btn tiny';
    md.textContent = '导出 Markdown';
    md.title = '把这一问和 AI 回答导出成 .md 文件（提问 + 回答原文）';
    md.addEventListener('click', function () {
        if (!q || !a) {
            toast('这一条没有完整的提问与回答，导出不了', 'err');
            return;
        }
        txSaveMarkdown(txMarkdown({ q: q, a: a, project: project, model: info.model }),
            txImageName(info.projectKey, info.id));
        toast('Markdown 已导出', 'ok');
    });

    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'btn tiny';
    btn.textContent = '导出图片';
    btn.title = '把这一问和 AI 回答导出成一张 PNG 长图';
    btn.addEventListener('click', async function () {
        if (!q || !a) {
            toast('这一条没有完整的提问与回答，导出不了图片', 'err');
            return;
        }
        txSetBusy(btn, true);
        try {
            await txExportPng(txSheet({ q: q, a: a }), txImageName(info.projectKey, info.id));
            toast('图片已导出', 'ok');
        } catch (e) {
            toast('导出图片失败：' + (e && e.message ? e.message : e), 'err');
        } finally {
            txSetBusy(btn, false);
        }
    });

    row.appendChild(md);
    row.appendChild(btn);
    return row;
}

/** 打开详情弹窗：逐列完整展示，缺失字段显示 '-'，长文本换行 + 弹窗内滚动。 */
function showRecordDetail(rec) {
    const mask = $('audit-detail-mask');
    const body = $('audit-detail-body');
    if (!mask || !body) { return; }
    const rows = recordDetailRows(rec || {});
    const shown = rows.map(function (r) {
        const v = (r[1] === '' || r[1] == null) ? '-' : r[1];
        // r[2] 是现成的 HTML（目前只有「日志附件」用：里面是下载按钮，不能转义）
        const content = r[2] ? r[2] : (escapeHtml(v) + oldQuestionNote(r));
        return '<div class="detail-row"><div class="k">' + escapeHtml(r[0]) + '</div>'
            + '<div class="v">' + content + '</div></div>';
    }).join('');
    body.innerHTML = shown;
    body.scrollTop = 0;
    mask.classList.remove('hidden');
}

function closeAuditDetail() {
    const mask = $('audit-detail-mask');
    if (mask) { mask.classList.add('hidden'); }
}

/* ============================================================ 提问统计（管理员） */

/** 统计页筛选区的快捷区间：'all' / 'today' / '7d' / '30d' / 'month' / 'custom'。 */
var statsRange = 'all';
/** 首次进入统计页时，默认展示全部时间（日期框留空，由后端取统计表最早一天）。 */
var statsInited = false;
/** 「只看这个人」选的是账号 ID（0 = 不按 ID 精确筛，只按关键字模糊筛）。 */
var statsUserId = 0;
/** 统计页这一屏的最近明细：详情弹窗直接从这里取。 */
var statsRecent = [];

/** 把字符串安全地放进 onclick="fn('…')" 的单引号字面量里。 */
function jsArg(s) {
    return String(s == null ? '' : s)
        .replace(/&/g, '&amp;')
        .replace(/"/g, '&quot;')
        .replace(/</g, '&lt;')
        .replace(/\\/g, '\\\\')
        .replace(/'/g, "\\'");
}

function pad2(n) {
    return n < 10 ? '0' + n : String(n);
}

function dayStr(d) {
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
}

function shiftDay(days) {
    const d = new Date();
    d.setDate(d.getDate() + days);
    return dayStr(d);
}

/** 快捷区间换算成起止日期；'custom' 只把按钮点亮，不动用户填的日期。 */
function applyStatsRange(id) {
    statsRange = id;
    const fromEl = $('stats-from');
    const toEl = $('stats-to');
    const today = dayStr(new Date());
    if (id === 'all') {
        if (fromEl) { fromEl.value = ''; }
        if (toEl) { toEl.value = ''; }
    } else if (id === 'today') {
        if (fromEl) { fromEl.value = today; }
        if (toEl) { toEl.value = today; }
    } else if (id === '7d') {
        if (fromEl) { fromEl.value = shiftDay(-6); }
        if (toEl) { toEl.value = today; }
    } else if (id === '30d') {
        if (fromEl) { fromEl.value = shiftDay(-29); }
        if (toEl) { toEl.value = today; }
    } else if (id === 'month') {
        const now = new Date();
        if (fromEl) { fromEl.value = now.getFullYear() + '-' + pad2(now.getMonth() + 1) + '-01'; }
        if (toEl) { toEl.value = today; }
    }
    const box = $('stats-range');
    if (box) {
        const buttons = box.querySelectorAll('button');
        for (let i = 0; i < buttons.length; i++) {
            buttons[i].classList.toggle('active', buttons[i].dataset.range === id);
        }
    }
}

/** 点快捷区间：设置日期并按这个区间重新查询。 */
function setStatsRange(id) {
    applyStatsRange(id);
    loadStats();
}

/** 手动改了日期 = 按自定义区间查。 */
function onStatsDateChange() {
    const fromEl = $('stats-from');
    const toEl = $('stats-to');
    const blank = (!fromEl || !fromEl.value) && (!toEl || !toEl.value);
    statsRange = blank ? 'all' : 'custom';
    applyStatsRange(statsRange);
    loadStats();
}

/** 在关键字框里打字 = 放弃「只看这个人」的精确筛选。 */
function onStatsUserInput() {
    statsUserId = 0;
}

/** 项目下拉：拿不到项目列表就只留「全部项目」，绝不报错。 */
async function ensureStatsProjects() {
    const sel = $('stats-project');
    if (!sel) { return; }
    const keep = sel.value;
    let list = [];
    try {
        list = await api('GET', '/api/projects');
    } catch (e) {
        list = [];
    }
    sel.innerHTML = '';
    const all = document.createElement('option');
    all.value = '';
    all.textContent = '全部项目';
    sel.appendChild(all);
    (list || []).forEach(function (p) {
        const o = document.createElement('option');
        o.value = p.id;
        o.textContent = p.displayName || p.projectKey || ('项目 #' + p.id);
        sel.appendChild(o);
    });
    if (keep) {
        // 项目列表里没有的（比如已删除的项目）临时补一项，别把用户选的筛选条件吞掉
        if (!sel.querySelector('option[value="' + keep + '"]')) {
            const o = document.createElement('option');
            o.value = keep;
            o.textContent = '项目 #' + keep;
            sel.appendChild(o);
        }
        sel.value = keep;
    }
}

/** 「只看这个项目」：把项目下拉切到它再查；null = 看全部项目。 */
function statsOnlyProject(id) {
    const sel = $('stats-project');
    if (!sel) { return; }
    if (id === null || id === undefined) {
        sel.value = '';
        loadStats();
        return;
    }
    if (!sel.querySelector('option[value="' + id + '"]')) {
        const o = document.createElement('option');
        o.value = id;
        o.textContent = '项目 #' + id;
        sel.appendChild(o);
    }
    sel.value = String(id);
    loadStats();
}

/** 「只看这个人」：有账号 ID 就用 ID 精确筛，没有就退回用户名关键字。 */
function statsOnlyUser(userId, userName) {
    const box = $('stats-user');
    if (userId === null || userId === undefined || userId === '') {
        statsUserId = 0;
        if (box) { box.value = userName || ''; }
    } else {
        statsUserId = Number(userId);
        if (box) { box.value = userName || ''; }
    }
    loadStats();
}

/** 清空筛选：回到默认的全部时间、全部项目、全部用户。 */
function resetStatsFilter() {
    if ($('stats-project')) { $('stats-project').value = ''; }
    if ($('stats-user')) { $('stats-user').value = ''; }
    statsUserId = 0;
    applyStatsRange('all');
    loadStats();
}

/** 从审计日志补历史数据（幂等，可重复点）。 */
async function importStatsHistory() {
    const b = $('stats-import-btn');
    if (b) { b.disabled = true; }
    try {
        const r = await api('POST', '/api/admin/stats/asks/import');
        toast('导入了 ' + (r.imported || 0) + ' 条（跳过 ' + (r.skipped || 0) + ' 条已存在）'
            + (r.failed ? '，失败 ' + r.failed + ' 条' : ''), 'ok');
        await loadStats();
    } catch (e) {
        toast('导入失败：' + e.message, 'err');
    }
    if (b) { b.disabled = false; }
}

function rateText(v) {
    return v == null ? '-' : Number(v).toFixed(1) + '%';
}

function secText(ms) {
    return ms == null ? '-' : (Number(ms) / 1000).toFixed(1) + 's';
}

/** 数字兜底成 "0"（按人 / 按项目表与卡片共用）。 */
function count0(v) {
    return v == null ? '0' : String(v);
}

/** 「解决情况」那一格里的三档顺序（表里挤在一格，鼠标停上去要能看明白哪个数是什么）。 */
var MARK_COUNTS_TITLE = '已解决 / 未解决 / 不算问题';

/** 「解决情况」那一格：已解决 / 未解决 / 不算问题（两处表共用，宽度有限所以挤在一格里）。 */
function markCountsText(it) {
    return count0(it.resolved) + ' / ' + count0(it.unresolved) + ' / ' + count0(it.ignored);
}

/**
 * 汇总卡片：第一行是提问总数 / 人数 / 项目数 / 成功失败 / 平均耗时 / 平均工具调用，
 * 第二行是「解决」那一组 —— 解决三档（已解决 / 未解决 / 不算问题）各一张卡 + 「解决率」。
 *
 * 每项是 [标题, 主要值, 副行（可空）]，副行给"值本身放不下"的那项兜底（如成功率）。
 *
 * 三档**单独占一行（#stats-mark-cards）**是刻意的，两条路都试过、都不行：
 * 并进上面那一行会被 flex 折在中间、最后一张拉成一整行宽；合成一张卡写"30 / 8 / 4"
 * 又会被 .stat-card .v 的 nowrap + 省略号截掉（卡片只有 ~180px 宽）。
 * 两行各占一个容器，分组与观感都稳 —— 别再合成一行或一张卡。
 * 「解决率」也放在这一排：它和三档是同一个口径（都是"事解决了没有"），
 * 与两张分组表的列序一致（先「解决情况」后「解决率」），上面那排只留"提问跑得怎么样"。
 */
function renderStatsCards(r) {
    const box = $('stats-cards');
    if (!box) { return; }
    const s = r.summary || {};
    function paint(target, cards) {
        if (!target) { return; }
        target.innerHTML = cards.map(function (c) {
            return '<div class="stat-card"><div class="k">' + escapeHtml(c[0]) + '</div>'
                + '<div class="v">' + escapeHtml(c[1]) + '</div>'
                + (c[2] ? '<div class="sub">' + escapeHtml(c[2]) + '</div>' : '')
                + '</div>';
        }).join('');
    }
    paint(box, [
        ['提问总数', numOrDash(s.asks) || '0'],
        ['参与人数', numOrDash(s.users) || '0'],
        ['覆盖项目数', numOrDash(s.projects) || '0'],
        // 成功率单独占副行：和"成功 / 失败"挤在同一行的括号里会被截成"40 / 2（成功率 9…"
        ['成功 / 失败', (numOrDash(s.okCount) || '0') + ' / ' + (numOrDash(s.errCount) || '0'),
            '成功率 ' + rateText(s.okRate)],
        ['平均耗时', s.avgElapsedMs == null ? '-' : (Number(s.avgElapsedMs) / 1000).toFixed(1) + ' 秒'],
        ['平均工具调用', s.avgToolCalls == null ? '-' : Number(s.avgToolCalls).toFixed(1) + ' 次']
    ]);
    // 「解决」那一组（同一口径，见 AskRecordRepository.EFFECTIVE_MARK；顺序与两张分组表的列一致：
    // 先解决情况三档、后解决率）。解决率与上面那几栏是两套口径：那边是"这次提问跑完了没有"，
    // 这里是"事解决了没有"；没标过的按默认值算（有结论=已解决），所以**分母不等于提问总数** ——
    // 失败的那些没有默认档，既不进未解决、也不进分母，差值就在上面那张「成功 / 失败」卡上
    paint($('stats-mark-cards'), [
        ['已解决', count0(s.resolved)],
        ['未解决', count0(s.unresolved)],
        ['不算问题', count0(s.ignored)],
        ['解决率', rateText(s.resolveRate)]
    ]);
}

/** 统计范围 + 统计表现有数据覆盖到哪天 + 后端给的说明。 */
function renderStatsRangeNote(r) {
    const el = $('stats-range-note');
    const noteEl = $('stats-note');
    if (noteEl) { noteEl.textContent = r.note || ''; }
    if (!el) { return; }
    const cov = r.coverage || {};
    let s = '统计范围 ' + (r.from || '-') + ' ~ ' + (r.to || '-')
        + '（共 ' + (r.days == null ? '-' : r.days) + ' 天）';
    if (cov.total) {
        s += ' · 统计表现有数据 ' + (cov.firstDay || '-') + ' ~ ' + (cov.lastDay || '-')
            + ' 共 ' + cov.total + ' 条';
    } else {
        s += ' · 统计表现在还没有数据，点「从审计日志导入历史」把老提问补进来';
    }
    if (statsUserId) { s += ' · 已按账号 ID ' + statsUserId + ' 精确筛选'; }
    el.textContent = s;
}

function renderStatsProjects(list) {
    const tb = $('stats-project-rows');
    if (!tb) { return; }
    const rows = list || [];
    if (!rows.length) {
        tb.innerHTML = '<tr><td colspan="9" class="hint">这段时间没有提问记录</td></tr>';
        return;
    }
    tb.innerHTML = rows.map(function (it) {
        const name = it.projectName || it.projectKey || (it.projectId ? '项目 #' + it.projectId : '');
        const act = it.projectId == null
            ? '<span class="hint">-</span>'
            : '<button class="btn tiny" onclick="statsOnlyProject(' + it.projectId + ')">只看这个项目</button>';
        return '<tr>'
            + '<td><div class="clamp1">' + escapeHtml(name || '-') + '</div></td>'
            + '<td class="num">' + escapeHtml(numOrDash(it.asks) || '0') + '</td>'
            + '<td class="num">' + escapeHtml(numOrDash(it.others) || '0') + '</td>'
            + '<td class="num">' + escapeHtml(rateText(it.okRate)) + '</td>'
            + '<td class="num" title="' + MARK_COUNTS_TITLE + '">' + escapeHtml(markCountsText(it)) + '</td>'
            + '<td class="num">' + escapeHtml(rateText(it.resolveRate)) + '</td>'
            + '<td class="num">' + escapeHtml(secText(it.avgElapsedMs)) + '</td>'
            + '<td><div class="clamp1">' + escapeHtml(it.lastAt || '-') + '</div></td>'
            + '<td>' + act + '</td>'
            + '</tr>';
    }).join('');
}

function renderStatsUsers(list) {
    const tb = $('stats-user-rows');
    if (!tb) { return; }
    const rows = list || [];
    if (!rows.length) {
        tb.innerHTML = '<tr><td colspan="9" class="hint">这段时间没有提问记录</td></tr>';
        return;
    }
    tb.innerHTML = rows.map(function (it) {
        const name = it.userName || (it.userId ? '账号 ID ' + it.userId : '');
        return '<tr>'
            + '<td><div class="clamp1">' + escapeHtml(name || '-') + '</div></td>'
            + '<td class="num">' + escapeHtml(numOrDash(it.asks) || '0') + '</td>'
            + '<td class="num">' + escapeHtml(numOrDash(it.others) || '0') + '</td>'
            + '<td class="num">' + escapeHtml(rateText(it.okRate)) + '</td>'
            + '<td class="num" title="' + MARK_COUNTS_TITLE + '">' + escapeHtml(markCountsText(it)) + '</td>'
            + '<td class="num">' + escapeHtml(rateText(it.resolveRate)) + '</td>'
            + '<td class="num">' + escapeHtml(secText(it.avgElapsedMs)) + '</td>'
            + '<td><div class="clamp1">' + escapeHtml(it.lastAt || '-') + '</div></td>'
            + '<td><button class="btn tiny" onclick="statsOnlyUser(' + (it.userId == null ? 'null' : it.userId)
                + ', \'' + jsArg(name) + '\')">只看这个人</button></td>'
            + '</tr>';
    }).join('');
}

/** 按天趋势：纯 CSS 条形图，条长按当天最大值等比缩放；超过 62 天只画最近 62 天。 */
function renderStatsDays(list) {
    const box = $('stats-day-rows');
    if (!box) { return; }
    let days = list || [];
    let tip = '';
    if (days.length > 62) {
        days = days.slice(days.length - 62);
        tip = '为了画得下，只画最近 62 天';
    }
    if (!days.length) {
        box.innerHTML = '<div class="hint">这段时间没有提问记录</div>';
        return;
    }
    let max = 1;
    days.forEach(function (d) {
        const n = Number(d.asks) || 0;
        if (n > max) { max = n; }
    });
    box.innerHTML = (tip ? '<div class="hint">' + tip + '</div>' : '')
        + days.map(function (d) {
            const n = Number(d.asks) || 0;
            const w = Math.max(2, Math.round(n * 100 / max));
            const day = String(d.day || '');
            return '<div class="bar-row">'
                + '<span class="d">' + escapeHtml(day.length >= 10 ? day.slice(5) : day) + '</span>'
                + '<span class="b"><span class="bar-fill" style="width:' + w + '%"></span></span>'
                + '<span class="n">' + escapeHtml(String(n)) + '</span>'
                + '</div>';
        }).join('');
}

function renderStatsRecent(list) {
    const tb = $('stats-recent-rows');
    if (!tb) { return; }
    const rows = list || [];
    statsRecent = rows;
    if (!rows.length) {
        tb.innerHTML = '<tr><td colspan="8" class="hint">这段时间没有提问记录</td></tr>';
        return;
    }
    tb.innerHTML = rows.map(function (it, i) {
        const ok = it.status === 'ok';
        return '<tr class="clickable" onclick="statsRowClick(event, ' + i + ')">'
            + '<td class="mono" style="font-size:12px"><div class="clamp1">' + escapeHtml(it.time || '-') + '</div></td>'
            + '<td><div class="clamp1">' + escapeHtml(it.user || '-') + '</div></td>'
            + '<td><div class="clamp1">' + escapeHtml(it.projectName || it.projectKey || '-') + '</div></td>'
            + '<td><div class="clamp1">' + escapeHtml(clip(it.question, 400) || '-') + '</div></td>'
            + '<td><div class="clamp1">' + escapeHtml(numOrDash(it.toolCalls) || '0') + '</div></td>'
            + '<td><div class="clamp1">' + auditTimeCell(it) + '</div></td>'
            + '<td><span class="badge ' + (ok ? 'ok' : 'err') + '">' + (ok ? '成功' : '失败') + '</span></td>'
            + '<td><button class="btn tiny" onclick="event.stopPropagation(); showStatsDetail(' + i + ')">详情</button></td>'
            + '</tr>';
    }).join('');
}

/** 统计页第 i 条明细 → 详情弹窗（和审计页共用同一个弹窗）。 */
function showStatsDetail(i) {
    const rec = statsRecent[i];
    if (!rec) { return; }
    showRecordDetail(rec);
}

/** 管理员：提问量报表（每个项目、每个人分别问了多少次）。 */
async function loadStats() {
    const cards = $('stats-cards');
    if (!cards) { return; }
    if (!statsInited) {
        statsInited = true;
        applyStatsRange('all');
    }
    await ensureStatsProjects();

    const projectRows = $('stats-project-rows');
    const userRows = $('stats-user-rows');
    const recentRows = $('stats-recent-rows');
    const dayBox = $('stats-day-rows');
    const markCards = $('stats-mark-cards');
    cards.innerHTML = '<div class="hint">正在加载…</div>';
    // 三档那一行也在重新算：先清空，别把上一次查询的三个数留在页面上冒充新结果
    if (markCards) { markCards.innerHTML = ''; }
    if (projectRows) { projectRows.innerHTML = '<tr><td colspan="9" class="hint">正在加载…</td></tr>'; }
    if (userRows) { userRows.innerHTML = '<tr><td colspan="9" class="hint">正在加载…</td></tr>'; }
    if (recentRows) { recentRows.innerHTML = '<tr><td colspan="8" class="hint">正在加载…</td></tr>'; }
    if (dayBox) { dayBox.innerHTML = '<div class="hint">正在加载…</div>'; }

    const qs = '?from=' + encodeURIComponent($('stats-from') ? $('stats-from').value : '')
        + '&to=' + encodeURIComponent($('stats-to') ? $('stats-to').value : '')
        + '&all=' + (statsRange === 'all' ? 'true' : 'false')
        + '&projectId=' + encodeURIComponent($('stats-project') ? $('stats-project').value : '')
        + '&userId=' + encodeURIComponent(statsUserId ? statsUserId : '')
        + '&user=' + encodeURIComponent($('stats-user') ? $('stats-user').value.trim() : '');
    try {
        const r = await api('GET', '/api/admin/stats/asks' + qs);
        renderStatsCards(r);
        renderStatsRangeNote(r);
        renderStatsProjects(r.byProject);
        renderStatsUsers(r.byUser);
        renderStatsDays(r.byDay);
        renderStatsRecent(r.recent);
    } catch (e) {
        cards.innerHTML = '<div class="hint" style="color:var(--danger)">加载失败：'
            + escapeHtml(e.message) + '</div>';
        const tip = '<span class="hint" style="color:var(--danger)">加载失败：' + escapeHtml(e.message) + '</span>';
        if (markCards) { markCards.innerHTML = ''; }
        if (projectRows) { projectRows.innerHTML = '<tr><td colspan="9">' + tip + '</td></tr>'; }
        if (userRows) { userRows.innerHTML = '<tr><td colspan="9">' + tip + '</td></tr>'; }
        if (recentRows) { recentRows.innerHTML = '<tr><td colspan="8">' + tip + '</td></tr>'; }
        if (dayBox) { dayBox.innerHTML = '<div class="hint" style="color:var(--danger)">加载失败</div>'; }
        statsRecent = [];
        toast('加载统计失败：' + e.message, 'err');
    }
}

/** 列表里只显示开头：行内单行截断，完整内容在「详情」弹窗里看。 */
function clip(s, max) {
    const t = s == null ? '' : String(s);
    return t.length <= max ? t : t.slice(0, max) + '…';
}

/* ============================================================ 项目与分支（管理） */

/**
 * 项目与分支：整页一张表，**一行一个仓库绑定**（项目 / 成员那两格用 rowspan 跨它自己的几行）。
 *
 * <p>以前是一个项目一张卡片、卡片里再套一张仓库表：项目一多，每张卡片都自带一遍表头、说明与内边距，
 * 一屏放不下两三个。现在收成一张表 —— 列对齐、每个项目只写一次名字，一屏能扫十几个项目；
 * 按钮按"管什么"分派：项目级的（成员管理 / 配置 / 删除）在「项目」格里，仓库级的（改分支 / 解绑）
 * 在各自那一行的「操作」列里（见 projectRowsHtml 的注释）。
 */
async function loadProjectAdmin() {
    const box = $('project-list');
    if (!box) { return; }
    box.innerHTML = '<div class="empty"><span class="spinner"></span> 加载中…</div>';
    let list;
    try {
        list = await api('GET', '/api/projects');
    } catch (e) {
        box.innerHTML = '<div class="empty">加载失败：' + escapeHtml(e.message) + '</div>';
        return;
    }
    // 新建项目弹窗的「排序」默认值取的就是它，顺手在这里保持一致（以前只由「用户与角色」页刷新）
    state.allProjects = list;
    if (!list.length) {
        box.innerHTML = '<div class="empty">还没有项目。'
            + (state.me && state.me.isAdmin ? '点右上角「新增项目」创建一个。' : '请联系系统管理员创建并把您绑定进去。')
            + '</div>';
        return;
    }
    const rows = [];
    for (const brief of list) {
        let detail = null;
        try { detail = await api('GET', '/api/projects/' + brief.id); } catch (e) { /* 详情拿不到就先按概要渲染 */ }
        rows.push({ brief: brief, detail: detail });
    }
    renderProjectTable(box, rows);
}

/** 分支绑定：系统管理员随时可改；项目经理只能改自己名下项目的。 */
function canManageBranches(p) {
    if (state.me && state.me.isAdmin) { return true; }
    if (!state.me || !state.me.isProjectManager) { return false; }
    return (state.me.projects || []).some(function (x) { return x.id === p.id; });
}

/** 把「概要 + 详情」铺成一张表；按钮等表铺完再统一挂事件（节点是 innerHTML 生成的）。 */
function renderProjectTable(box, rows) {
    const isAdmin = !!(state.me && state.me.isAdmin);
    // 一个可管理的项目都没有的人（普通用户）不渲染操作列：空的按钮列只是白占宽度
    const showOps = !!(state.me && (state.me.isAdmin || state.me.isProjectManager));
    // 列宽是"钉死"的（styles.css 里 .project-table 用了 table-layout: fixed），
    // 所以这里的数字就是最终宽度：成员再多也只在这一列里换行截断，抢不走「项目」的宽度
    let html = '<table class="grid project-table"><thead><tr>'
        + '<th style="width:260px">项目</th>'
        + '<th style="width:150px">成员</th>'
        + '<th style="width:190px">仓库</th>'
        + '<th style="width:130px">默认分支</th>'
        // 这里给个明确的宽度（不是 min-width：table-layout: fixed 下 min-width 会被无视，实测窄窗口
        // 这一列会被压成 0px、内容看不见）。多余宽度浏览器会按比例分给各列，所以宽屏时它照样是最大的一列
        + '<th style="width:300px">允许提问的分支</th>'
        // 只有一个操作列（以前是「项目操作」+「仓库操作」两列）：这一列只放**这一行那个仓库**上的动作，
        // 项目级的按钮在「项目」格里 —— 为什么合成一列，见 projectRowsHtml 的注释
        + (showOps ? '<th style="width:160px">操作</th>' : '')
        + '</tr></thead><tbody>';
    rows.forEach(function (row) {
        html += projectRowsHtml(row.brief, row.detail, canManageBranches(row.brief), isAdmin, showOps);
    });
    box.innerHTML = html + '</tbody></table>';
    box.querySelectorAll('[data-act]').forEach(function (b) {
        b.addEventListener('click', function () { onProjectAction(b); });
    });
}

/**
 * 一个项目的全部行。
 *
 * <p>项目 / 成员这两格 {@code rowspan} 跨它自己的几行 —— 名字、成员因此只出现一次，
 * 而不是每行重复一遍；没绑定仓库的项目也占一行，好让「绑定仓库与分支」有地方放。
 *
 * <p><b>操作只有一个列，项目级的按钮并进「项目」格。</b>以前是「项目操作」+「仓库操作」两列，
 * 但两边跟绑定有关的按钮其实是同一个弹窗：「改分支」打开的就是「绑定仓库与分支」——
 * 它把项目下**所有已登记仓库**一次列全（留空 = 解绑、填上 = 绑定、一次提交），
 * 所以为它单开一列只是重复。现在：成员管理 / 配置 / 删除是项目级的，跟着项目名放在项目格里
 * （跨行，一个项目只出现一次）；「操作」列只放这一行那个仓库上的动作（改分支 / 解绑）。
 *
 * <p>项目一个仓库都没绑时没有「改分支」那一行可用，那种情况下操作格里给的就是「绑定仓库与分支」。
 */
function projectRowsHtml(brief, detail, manage, isAdmin, showOps) {
    const repos = (detail && detail.repos) || [];
    const users = (detail && detail.users) || [];
    const span = Math.max(1, repos.length);
    if (!repos.length) {
        // detail 为 null = 详情接口没读回来（可能是权限或网络），别把它说成"还没有绑定仓库"
        return '<tr>'
            + projectCellHtml(brief, span, showOps, manage, isAdmin)
            + projectMembersHtml(users, span)
            + '<td><span class="hint">' + (detail
                ? ('还没有绑定仓库' + (manage ? '，点右边「绑定仓库与分支」开始。' : '。'))
                : '仓库与成员没读回来，点右上角「刷新」重试') + '</span></td>'
            + '<td><span class="hint">—</span></td>'
            + '<td><span class="hint">—</span></td>'
            + (showOps ? repoOpsEmptyHtml(brief, manage) : '')
            + '</tr>';
    }
    let html = '';
    repos.forEach(function (r, i) {
        html += '<tr>';
        if (i === 0) {
            // 一个项目的头几格只在这一组的头一行输出，后面的行让 rowspan 接着占位
            html += projectCellHtml(brief, span, showOps, manage, isAdmin) + projectMembersHtml(users, span);
        }
        html += '<td>' + escapeHtml(r.displayName)
            + (r.repoConfigured ? '' : ' <span class="badge warn">未配置地址</span>')
            + '<div class="hint mono" style="font-size:12px">' + escapeHtml(r.repoKey) + '</div></td>'
            + '<td class="mono" style="font-size:12px">' + escapeHtml(r.defaultBranch || '-') + '</td>'
            + '<td>' + ((r.allowedBranches || []).map(function (b) {
                return '<span class="badge">' + escapeHtml(b) + '</span>';
            }).join(' ') || '<span class="hint">没有允许任何分支，用户将无法提问</span>') + '</td>';
        if (showOps) {
            html += repoOpsHtml(brief, r, manage);
        }
        html += '</tr>';
    });
    return html;
}

/**
 * 项目那一格：名称 + 标识 + 停用徽标；说明压成一行（悬停看全文），接着是仓库 / 分支计数，
 * 最后一行是**项目级的按钮**（成员管理 / 配置 / 删除）—— 它们一个项目只该出现一次，所以跟着这一格跨行。
 */
function projectCellHtml(brief, span, showOps, manage, isAdmin) {
    const desc = (brief.description || '').replace(/\s+/g, ' ').trim();
    const btns = [];
    if (showOps && manage) {
        btns.push(projectActBtn('members', brief.id, '成员管理', null, null));
    }
    if (showOps && isAdmin) {
        btns.push(projectActBtn('edit', brief.id, '配置', null, null));
        btns.push(projectActBtn('del', brief.id, '删除', 'danger', null));
    }
    return '<td rowspan="' + span + '">'
        + '<div><span class="proj-name">' + escapeHtml(brief.displayName) + '</span>'
        + ' <span class="repo-key">' + escapeHtml(brief.projectKey) + '</span>'
        + (brief.enabled === false ? ' <span class="badge err">已停用</span>' : '')
        + '</div>'
        + (desc ? '<div class="hint clamp1" title="' + escapeHtml(desc) + '">' + escapeHtml(desc) + '</div>' : '')
        + '<div class="hint">' + Math.max(0, brief.repoCount || 0) + ' 个仓库 · '
        + Math.max(0, brief.branchCount || 0) + ' 个分支</div>'
        + (btns.length ? '<div class="proj-ops">' + btns.join('') + '</div>' : '')
        + '</td>';
}

/** 成员那一格：最多 3 行名字（超出省略，悬停看全部）+ 人数。名单长了也不许把这一列撑宽。 */
function projectMembersHtml(users, span) {
    const names = users.map(function (u) { return u.displayName || u.username; });
    const text = names.join('、');
    return '<td rowspan="' + span + '">'
        + (names.length
            ? '<div class="member-names" title="' + escapeHtml(text) + '">' + escapeHtml(text) + '</div>'
                + '<div class="hint">共 ' + names.length + ' 人</div>'
            : '<span class="hint">还没有成员</span>')
        + '</td>';
}

/** 操作那一格（每个仓库一行）：改这个仓库绑定哪些分支、或者解绑。 */
function repoOpsHtml(brief, repo, manage) {
    if (!manage) { return '<td><span class="hint">—</span></td>'; }
    return '<td>' + projectActBtn('edit-binding', brief.id, '改分支', null, repo.repoKey) + ' '
        + projectActBtn('unbind', brief.id, '解绑', 'danger', repo.repoKey) + '</td>';
}

/**
 * 操作那一格（一个仓库都没绑的项目）：这时没有「改分支」那一行可用，
 * 绑定入口就落在这里 —— 「绑定仓库与分支」弹窗把所有已登记仓库一次列全，填上分支就是绑定。
 */
function repoOpsEmptyHtml(brief, manage) {
    if (!manage) { return '<td><span class="hint">—</span></td>'; }
    return '<td>' + projectActBtn('bind', brief.id, '绑定仓库与分支', null, null) + '</td>';
}

/** 表里的按钮统一长这样：动作 + 项目 id（仓库级的再带 repoKey），点击入口按 data-act 分派。 */
function projectActBtn(act, projectId, label, extraClass, repoKey) {
    return '<button class="btn sm' + (extraClass ? ' ' + extraClass : '') + '"'
        + ' data-act="' + act + '" data-pid="' + projectId + '"'
        + (repoKey ? ' data-repo="' + escapeHtml(repoKey) + '"' : '') + '>'
        + escapeHtml(label) + '</button>';
}

/** 表里所有按钮的唯一入口：项目按 data-pid 从当前列表反查（详情接口不保证回全字段）。 */
function onProjectAction(btn) {
    const id = parseInt(btn.dataset.pid, 10);
    const brief = (state.allProjects || []).filter(function (p) { return p.id === id; })[0];
    if (!brief) { return; }
    const act = btn.dataset.act;
    if (act === 'members') { openMemberDialog(brief.id); }
    else if (act === 'bind') { openBindingDialog(brief.id, null); }
    else if (act === 'edit') { openProjectDialog(brief); }
    else if (act === 'del') { deleteProject(brief); }
    else if (act === 'edit-binding') { openBindingDialog(brief.id, btn.dataset.repo); }
    else if (act === 'unbind') { unbindRepo(brief.id, btn.dataset.repo); }
}

/* ------------------------------------------------------------ 项目增删改 */

function openProjectDialog(p) {
    $('project-dialog-title').textContent = p ? ('配置 ' + p.displayName) : '新增项目';
    $('pj-id').value = p ? p.id : '';
    $('pj-key').value = p ? p.projectKey : '';
    $('pj-name').value = p ? p.displayName : '';
    $('pj-desc').value = p ? (p.description || '') : '';
    $('pj-order').value = p ? (p.sortOrder || 1) : (state.allProjects.length + 1);
    $('pj-enabled').checked = p ? p.enabled !== false : true;
    $('pj-key').disabled = !!p;
    $('project-mask-dialog').classList.remove('hidden');
}

function closeProjectDialog() {
    $('project-mask-dialog').classList.add('hidden');
}

async function saveProject() {
    const body = {
        id: $('pj-id').value || null,
        projectKey: $('pj-key').value.trim(),
        displayName: $('pj-name').value.trim(),
        description: $('pj-desc').value.trim(),
        sortOrder: parseInt($('pj-order').value || '1', 10),
        enabled: $('pj-enabled').checked
    };
    if (!body.projectKey) { toast('请填写项目标识', 'err'); return; }
    if (!body.displayName) { toast('请填写项目名称', 'err'); return; }
    try {
        await api('POST', '/api/projects', body);
        closeProjectDialog();
        toast('已保存', 'ok');
        await loadProjectAdmin();
        state.me = await api('GET', '/api/auth/me');
        applyUser();
    } catch (e) {
        toast('保存失败：' + e.message, 'err');
    }
}

async function deleteProject(p) {
    if (!confirm('删除项目「' + p.displayName + '」？该项目的共享空间、会话与历史都会被清掉，不可恢复。')) { return; }
    if (!confirm('再确认一次：真的要删除这个项目吗？')) { return; }
    try {
        await api('DELETE', '/api/projects/' + p.id);
        toast('已删除', 'ok');
        await loadProjectAdmin();
        state.me = await api('GET', '/api/auth/me');
        applyUser();
        if (state.me && state.me.currentProject && state.me.currentProject.id === p.id) {
            showProjectPicker();
        }
    } catch (e) {
        toast('删除失败：' + e.message, 'err');
    }
}

/* ------------------------------------------------------------ 仓库与分支绑定 */

/**
 * 打开「绑定仓库与分支」：后端 / PC / PDA 三行**同时**列出来，每行一个输入框 ——
 * 输入关键字就能模糊搜索该仓库的真实分支，多个分支用逗号分隔，填好点「确定」一次全部绑定。
 *
 * @param focusRepoKey 从某个仓库那一行的「改分支」进来时，聚焦到它的输入框
 */
async function openBindingDialog(projectId, repoKey) {
    if (!state.repos || !state.repos.length) {
        try { state.repos = await api('GET', '/api/repos'); } catch (e) { /* ignore */ }
    }
    if (!state.repos.length) {
        toast('还没有登记任何仓库，请先到「仓库注册」里新增', 'err');
        return;
    }
    $('bd-project-id').value = projectId;
    $('bd-hint').textContent = '';
    $('bd-repo-rows').innerHTML =
        '<div class="empty"><span class="spinner"></span> 正在读取项目当前的绑定…</div>';
    state.bindingProject = null;
    try { state.bindingProject = await api('GET', '/api/projects/' + projectId); } catch (e) { /* 拿不到就当没绑过 */ }
    $('binding-mask').classList.remove('hidden');
    renderBindingRows(repoKey);
}

function closeBindingDialog() {
    $('binding-mask').classList.add('hidden');
}

/** 这个项目当前给该仓库配的绑定（没绑过返回 null）。 */
function boundRepoOf(repoKey) {
    const detail = state.bindingProject;
    if (!detail || !detail.repos) { return null; }
    for (const r of detail.repos) {
        if (r.repoKey === repoKey) { return r; }
    }
    return null;
}

/** 每个已登记的仓库一行：仓库名 + 分支输入框（可模糊搜索）+ 状态徽标。 */
function renderBindingRows(focusRepoKey) {
    const box = $('bd-repo-rows');
    box.innerHTML = '';
    state.bindingRows = [];
    $('binding-title').textContent = '绑定仓库与分支（' + state.repos.length + ' 个仓库一起配）';

    state.repos.forEach(function (r) {
        const bound = boundRepoOf(r.projectKey);
        const current = bound ? (bound.allowedBranches || []).join(', ') : '';

        const row = document.createElement('div');
        row.className = 'bd-row';
        row.dataset.repo = r.projectKey;
        row.innerHTML =
            '<div class="bd-row-name"><b>' + escapeHtml(r.displayName) + '</b>'
            + '<span class="repo-key mono">' + escapeHtml(r.projectKey) + '</span></div>'
            + '<div class="bd-row-input">'
            + '<input type="text" class="bd-branch-input" autocomplete="off" spellcheck="false"'
            + ' placeholder="输入分支名，可模糊搜索；留空 = 不绑定这个仓库">'
            + '<datalist class="bd-branch-list"></datalist>'
            + '</div>'
            + '<span class="badge bd-row-state"></span>'
            + '<div class="hint bd-row-tip"></div>';
        box.appendChild(row);

        const input = row.querySelector('.bd-branch-input');
        const list = row.querySelector('.bd-branch-list');
        list.id = 'bd-branches-' + r.projectKey;
        input.setAttribute('list', list.id);
        input.value = current;

        const ctl = {
            repoKey: r.projectKey,
            displayName: r.displayName,
            bound: !!bound,
            row: row,
            input: input,
            list: list,
            stateEl: row.querySelector('.bd-row-state'),
            tipEl: row.querySelector('.bd-row-tip'),
            branchCount: 0,
            mirrorReady: null
        };
        state.bindingRows.push(ctl);

        input.addEventListener('input', function () { refreshBindingRow(ctl); });
        input.addEventListener('keydown', function (e) {
            if (e.key === 'Enter') {
                // 回车只是跳到下一行；要整批保存请点「确定」，避免填一半就被提交
                e.preventDefault();
                focusNextBindingRow(ctl);
            }
        });
        loadBindingRepoBranches(ctl);
        refreshBindingRow(ctl);
    });
    updateBindingHint();

    if (focusRepoKey) {
        const target = box.querySelector('.bd-row[data-repo="' + cssEscape(focusRepoKey) + '"]');
        const input = target ? target.querySelector('.bd-branch-input') : null;
        if (input) { input.focus(); }
    }
}

/** 回车跳到下一行的输入框。 */
function focusNextBindingRow(ctl) {
    const rows = state.bindingRows || [];
    const next = rows[rows.indexOf(ctl) + 1];
    if (next) { next.input.focus(); }
}

/** 取这个仓库的真实分支清单，填进 datalist 做模糊搜索（镜像没拉过就只靠手输）。 */
async function loadBindingRepoBranches(ctl) {
    const projectId = $('bd-project-id').value;
    try {
        const r = await api('GET', '/api/projects/' + projectId + '/repos/' + ctl.repoKey
            + '/branches?limit=400');
        ctl.list.innerHTML = '';
        (r.items || []).forEach(function (b) {
            const o = document.createElement('option');
            o.value = b.name;
            if (b.subject) { o.label = b.subject; }
            ctl.list.appendChild(o);
        });
        // 项目已绑定、但镜像里现在看不到的分支也补进候选项，免得一保存就被悄悄丢掉
        (r.allowedBranches || []).forEach(function (name) {
            if (!ctl.list.querySelector('option[value="' + cssEscape(name) + '"]')) {
                const o = document.createElement('option');
                o.value = name;
                ctl.list.appendChild(o);
            }
        });
        ctl.branchCount = (r.items || []).length;
        ctl.mirrorReady = !!r.hasLocalMirror;
    } catch (e) {
        ctl.branchCount = 0;
        ctl.mirrorReady = false;
    }
    refreshBindingRow(ctl);
}

/** 输入框里填的分支：逗号 / 分号 / 空格分隔，去重且保序。 */
function rowBranches(ctl) {
    const out = [];
    String(ctl.input.value || '').split(/[,，;；\s]+/).forEach(function (s) {
        const v = s.trim();
        if (v && out.indexOf(v) < 0) { out.push(v); }
    });
    return out;
}

/** 刷新一行的状态徽标与下面那句提示。 */
function refreshBindingRow(ctl) {
    const n = rowBranches(ctl).length;
    if (n && ctl.bound) {
        ctl.stateEl.className = 'badge bd-row-state ok';
        ctl.stateEl.textContent = '已绑定 ' + n + ' 个分支';
    } else if (n) {
        ctl.stateEl.className = 'badge bd-row-state';
        ctl.stateEl.textContent = '待绑定 ' + n + ' 个分支';
    } else if (ctl.bound) {
        ctl.stateEl.className = 'badge bd-row-state warn';
        ctl.stateEl.textContent = '将解绑';
    } else {
        ctl.stateEl.className = 'badge bd-row-state';
        ctl.stateEl.textContent = '未绑定';
    }
    ctl.row.classList.toggle('bd-on', n > 0);
    if (ctl.tipEl) {
        if (ctl.branchCount > 0) {
            ctl.tipEl.textContent = '这个仓库有 ' + ctl.branchCount
                + ' 个分支，输入关键字即可模糊搜索；多个分支用逗号分隔，第一个作为默认分支。';
        } else if (ctl.mirrorReady === false) {
            ctl.tipEl.textContent = '这个仓库还没有本地镜像（到「仓库注册」点「拉取最新代码」后就能搜索），'
                + '现在也可以直接手输分支名。';
        } else {
            ctl.tipEl.textContent = '多个分支用逗号分隔，第一个作为默认分支。';
        }
    }
    updateBindingHint();
}

/** 底部总览：这次会绑哪几个、解绑哪几个。 */
function updateBindingHint() {
    const rows = state.bindingRows || [];
    const bind = [];
    const drop = [];
    rows.forEach(function (c) {
        const n = rowBranches(c).length;
        if (n) {
            bind.push(c.displayName + '（' + n + ' 个分支）');
        } else if (c.bound) {
            drop.push(c.displayName);
        }
    });
    let text = bind.length ? ('将绑定：' + bind.join('、')) : '都留空的话，保存后会解除全部绑定';
    if (drop.length) { text += '；将解绑：' + drop.join('、'); }
    $('bd-hint').textContent = text;
}

/** 保存：三行一起提交（留空的仓库 = 解绑），一次请求搞定。 */
async function saveBinding() {
    const projectId = $('bd-project-id').value;
    const repos = [];
    const removeRepoKeys = [];
    for (const c of (state.bindingRows || [])) {
        const branches = rowBranches(c);
        if (branches.length) {
            repos.push({
                repoKey: c.repoKey,
                allowedBranches: branches,
                defaultBranch: branches[0]
            });
        } else if (c.bound) {
            removeRepoKeys.push(c.repoKey);
        }
    }
    if (!repos.length && !removeRepoKeys.length) {
        toast('没有任何改动', 'err');
        return;
    }
    try {
        await api('POST', '/api/projects/' + projectId + '/repos/batch', {
            repos: repos,
            removeRepoKeys: removeRepoKeys
        });
        toast(repos.length ? ('已绑定 ' + repos.length + ' 个仓库') : '已解除全部绑定', 'ok');
        closeBindingDialog();
        await loadProjectAdmin();
        await loadProjectOverview();
    } catch (e) {
        toast('保存失败：' + e.message, 'err');
    }
}

async function unbindRepo(projectId, repoKey) {
    if (!confirm('把仓库「' + repoKey + '」从这个项目解绑？（只解除绑定，仓库登记和本地镜像都还在）')) { return; }
    try {
        await api('DELETE', '/api/projects/' + projectId + '/repos/' + repoKey);
        toast('已解绑', 'ok');
        await loadProjectAdmin();
        await loadProjectOverview();
    } catch (e) {
        toast('解绑失败：' + e.message, 'err');
    }
}

/* ============================================================ 用户与角色（管理） */

/* ============================================================ 用户与角色
 *
 * 版式是「上角色、下用户」：上面一张角色表，点某一行，下面的用户表就只看这个角色下的人
 * （第一行「全部账号」= 不筛选，默认选中）。用户表只有这一份，不再左右并排放两张表。
 */

/** 每个内置角色到底能做什么。改权限口径时记得和这里一起改。 */
const ROLE_POWER = {
    SYSTEM_ADMIN: '全部权限：仓库、模型、用户、项目成员、防套取额度，并能进入全部项目',
    PROJECT_MANAGER: '可维护自己参与项目的分支绑定与成员；提问口径同普通使用者',
    DELIVERY_CONSULTANT: '只能在绑定的项目里提问、看自己的会话与项目空间，不能改任何配置',
    TESTER: '权限同交付顾问（不能改任何配置）；负责全部项目，能进入全部项目，无需逐个绑定成员',
    PRODUCT_MANAGER: '权限同交付顾问（不能改任何配置）；负责全部项目，能进入全部项目，无需逐个绑定成员',
    AFTER_SALES: '权限同交付顾问（不能改任何配置）；负责全部项目，能进入全部项目，无需逐个绑定成员'
};

function rolePowerText(r) {
    if (ROLE_POWER[r.code]) { return ROLE_POWER[r.code]; }
    return r.description || '自定义角色：只是打标签，权限等同交付顾问';
}

/**
 * 用户列表的筛选：按角色 + 关键字（登录名 / 姓名 / 已绑定项目）。
 * 抽成纯函数是为了能单独验证筛选对不对，不掺 DOM。
 */
function filterUsers(users, roleId, keyword) {
    const kw = (keyword || '').trim().toLowerCase();
    return (users || []).filter(function (u) {
        if (roleId != null && roleId !== '' && !(u.roles || []).some(function (r) { return r.id === roleId; })) {
            return false;
        }
        if (!kw) { return true; }
        const hay = [u.username, u.displayName,
            (u.projects || []).map(function (p) { return p.displayName; }).join(' ')]
            .join(' ').toLowerCase();
        return hay.indexOf(kw) >= 0;
    });
}

async function loadUsers() {
    const tb = $('user-rows');
    if (!tb) { return; }
    tb.innerHTML = '<tr><td colspan="7" class="hint">正在加载…</td></tr>';
    try {
        state.users = await api('GET', '/api/admin/users');
        state.roles = await api('GET', '/api/admin/roles');
    } catch (e) {
        tb.innerHTML = '<tr><td colspan="7" class="hint">加载失败：' + escapeHtml(e.message) + '</td></tr>';
        return;
    }
    await refreshAllProjects();
    renderRoleRows();
    renderUserRows();
}

/**
 * 拉一次最新的项目列表（进「用户与角色」页、打开用户弹窗时用）。
 *
 * <p>这里以前是"缓存空了才拉一次"：刚在「项目与分支」新建的项目进不了这个缓存，
 * 于是编辑用户时"可进入的项目"里看不到它，非得重新登录（整页刷新、内存缓存重建）才出现。
 * 项目列表很便宜，每次进页面都拉一次，别为省一次请求埋这种"看起来像权限没生效"的坑。
 */
async function refreshAllProjects() {
    try {
        state.allProjects = await api('GET', '/api/projects');
    } catch (e) {
        /* 拉不到就沿用缓存：宁可旧一点，也别让用户编辑弹窗的项目列表空掉 */
    }
    return state.allProjects;
}

/* ------------------------------------------------ ① 角色表（点行 = 筛选下面的用户，再点一次取消） */

function renderRoleRows() {
    const tb = $('role-rows');
    if (!tb) { return; }
    tb.innerHTML = '';
    if (!state.roles.length) {
        tb.innerHTML = '<tr><td colspan="4" class="hint">还没有角色，点右上角「＋ 新增角色」建一个</td></tr>';
        return;
    }
    state.roles.forEach(function (r) {
        const count = r.userCount != null ? r.userCount : countUsersWithRole(r.id);
        tb.appendChild(roleRow(r, count, state.userRoleFilter === r.id));
    });
}

function countUsersWithRole(roleId) {
    return state.users.filter(function (u) {
        return (u.roles || []).some(function (x) { return x.id === roleId; });
    }).length;
}

function roleRow(r, count, selected) {
    const tr = document.createElement('tr');
    tr.className = 'pick-row' + (selected ? ' selected' : '');
    tr.title = selected ? '再点一次：取消筛选，显示全部用户' : '点这一行：下面只看这个角色下的用户';
    tr.innerHTML = '<td><span class="pick-dot"></span><b>' + escapeHtml(r.name) + '</b>'
        + (r.builtin ? ' <span class="badge">内置</span>' : '') + '</td>'
        + '<td class="muted-sm">' + escapeHtml(rolePowerText(r)) + '</td>'
        + '<td class="num">' + count + '</td>'
        + '<td class="row-acts"></td>';
    if (!r.builtin && r.id != null) {
        const del = btn('删除', async function () {
            if (count > 0) {
                toast('还有 ' + count + ' 个用户在用这个角色，先改掉他们的角色', 'err');
                return;
            }
            if (!confirm('删除角色「' + r.name + '」？')) { return; }
            try {
                await api('DELETE', '/api/admin/roles/' + r.id);
                if (state.userRoleFilter === r.id) { state.userRoleFilter = null; }
                toast('已删除', 'ok');
                await loadUsers();
            } catch (e) {
                toast('删除失败：' + e.message, 'err');
            }
        }, 'danger');
        // 点「删除」不要连带触发整行的筛选
        del.addEventListener('click', function (ev) { ev.stopPropagation(); });
        tr.lastElementChild.appendChild(del);
    }
    // 选中的角色再点一次 = 取消筛选
    tr.addEventListener('click', function () {
        filterByRole(selected ? null : r.id);
    });
    return tr;
}

/** 选中某个角色（传 null = 不筛选，显示全部用户）。 */
function filterByRole(roleId) {
    state.userRoleFilter = (roleId == null ? null : roleId);
    renderRoleRows();
    renderUserRows();
}

function onUserSearchInput(value) {
    state.userSearch = value || '';
    renderUserRows();
}

/** 打开「新增角色」弹窗。 */
function openRoleDialog() {
    $('role-name').value = '';
    $('role-desc').value = '';
    $('role-hint').textContent = '';
    $('role-mask').classList.remove('hidden');
    ['role-name', 'role-desc'].forEach(function (id) {
        const el = $(id);
        if (el && !el.dataset.enterBound) {
            el.dataset.enterBound = '1';
            el.addEventListener('keydown', function (e) {
                if (e.key === 'Enter') { e.preventDefault(); createRole(); }
            });
        }
    });
    const box = $('role-name');
    if (box) { box.focus(); }
}

function closeRoleDialog() {
    $('role-mask').classList.add('hidden');
}

/* ------------------------------------------------ ② 用户表（受上面的角色 + 搜索框筛选） */

function renderUserRows() {
    const tb = $('user-rows');
    if (!tb) { return; }
    const roleId = state.userRoleFilter;
    const role = roleId == null ? null
        : state.roles.filter(function (r) { return r.id === roleId; })[0];
    const kw = (state.userSearch || '').trim();
    const list = filterUsers(state.users, roleId, kw);

    const sum = $('user-filter-sum');
    if (sum) {
        if (role) {
            sum.textContent = '只看「' + role.name + '」：' + list.length + ' / ' + state.users.length + ' 人（再点一次角色行取消）';
        } else if (kw) {
            sum.textContent = '搜索「' + kw + '」：' + list.length + ' / ' + state.users.length + ' 人';
        } else {
            sum.textContent = '全部账号：' + state.users.length + ' 人';
        }
    }

    if (!list.length) {
        tb.innerHTML = '<tr><td colspan="7" class="hint">'
            + (state.users.length ? '没有符合条件的账号（换个角色，或清掉搜索关键字）'
                : '还没有账号，点右上角「＋ 新增用户」建一个')
            + '</td></tr>';
        return;
    }
    tb.innerHTML = '';
    list.forEach(function (u) {
        const tr = document.createElement('tr');
        const roleNames = (u.roles || []).map(function (r) { return r.name; }).join('、');
        const projects = (u.projects || []).map(function (p) { return p.displayName; }).join('、');
        tr.innerHTML = '<td class="mono">' + escapeHtml(u.username)
            + (u.isAdmin ? ' <span class="badge admin">管理员</span>' : '') + '</td>'
            + '<td>' + escapeHtml(u.displayName || '-') + '</td>'
            + '<td style="font-size:12px">' + escapeHtml(roleNames || '未分配') + '</td>'
            + '<td style="font-size:12px">' + escapeHtml(projects || (u.isAdmin ? '全部项目' : '未绑定')) + '</td>'
            + '<td>' + (u.enabled === false ? '<span class="badge err">已停用</span>'
                : (u.mustChangePassword ? '<span class="badge warn">待改初始密码</span>' : '<span class="badge ok">正常</span>'))
                + (u.askBlockedMinutes > 0
                    ? ' <span class="badge err" title="短时间内大量提取代码触发了「代码防套取」熔断；到点会自动恢复，'
                        + '也可以点右边「解除提问暂停」立即恢复">提问暂停 ' + u.askBlockedMinutes + ' 分钟</span>'
                    : '') + '</td>'
            + '<td style="font-size:12px">' + escapeHtml(u.lastLoginText || '-') + '</td>'
            + '<td></td>';
        const cell = tr.lastElementChild;
        cell.appendChild(btn('编辑', function () { openUserDialog(u); }));
        cell.appendChild(btn('重置密码', async function () {
            if (!confirm('把「' + u.username + '」的密码重置为初始密码？对方下次登录需先修改。')) { return; }
            try {
                const r = await api('POST', '/api/admin/users/' + u.id + '/password');
                toast(r.message || '已重置', 'ok');
                await loadUsers();
            } catch (e) {
                toast('重置失败：' + e.message, 'err');
            }
        }));
        if (u.askBlockedMinutes > 0) {
            cell.appendChild(btn('解除提问暂停', async function () {
                if (!confirm('立即恢复「' + u.username + '」的提问？\n\n'
                        + '这是「代码防套取」的临时熔断（短时间内大量提取代码）。\n'
                        + '解除前建议先在「操作审计」的代码/告警列确认对方是正常排查。')) { return; }
                try {
                    const r = await api('POST', '/api/admin/users/' + u.id + '/release-ask-block');
                    toast(r.message || '已解除', 'ok');
                    await loadUsers();
                } catch (e) {
                    toast('解除失败：' + e.message, 'err');
                }
            }));
        }
        cell.appendChild(btn('删除', async function () {
            if (!confirm('删除用户「' + u.username + '」？其历史会话与附件会一并清理。')) { return; }
            try {
                await api('DELETE', '/api/admin/users/' + u.id);
                toast('已删除', 'ok');
                await loadUsers();
            } catch (e) {
                toast('删除失败：' + e.message, 'err');
            }
        }, 'danger'));
        tb.appendChild(tr);
    });
}

async function createRole() {
    const name = $('role-name').value.trim();
    const desc = $('role-desc').value.trim();
    if (!name) {
        $('role-hint').textContent = '请先填写角色名称';
        $('role-name').focus();
        return;
    }
    if (state.roles.some(function (r) { return r.name === name; })) {
        $('role-hint').textContent = '已经有一个叫「' + name + '」的角色了';
        return;
    }
    try {
        await api('POST', '/api/admin/roles', { name: name, description: desc });
        closeRoleDialog();
        toast('已添加角色「' + name + '」', 'ok');
        await loadUsers();
    } catch (e) {
        $('role-hint').textContent = '添加失败：' + e.message;
    }
}

/**
 * 新增用户时默认勾选的角色：如果在上面点选了某个角色，就默认带上它
 * （点角色 → 新增用户 → 直接就是"往这个角色里加人"）。
 */
function defaultRoleIdsForNewUser() {
    return state.userRoleFilter == null ? [] : [state.userRoleFilter];
}

function openUserDialog(u) {
    $('user-dialog-title').textContent = u ? ('编辑 ' + (u.displayName || u.username)) : '新增用户';
    $('u-id').value = u ? u.id : '';
    $('u-username').value = u ? u.username : '';
    $('u-username').disabled = !!u;
    $('u-display').value = u ? (u.displayName || '') : '';
    $('u-enabled').checked = u ? u.enabled !== false : true;
    const preset = u ? [] : defaultRoleIdsForNewUser();
    const presetRole = preset.length
        ? state.roles.filter(function (r) { return r.id === preset[0]; })[0] : null;
    const hint = $('u-preset-hint');
    if (hint) {
        hint.textContent = presetRole
            ? '已按上面选中的角色「' + presetRole.name + '」预勾选，需要的话可以再增减' : '';
        hint.classList.toggle('hidden', !presetRole);
    }
    $('user-mask').classList.remove('hidden');
    renderCheckList($('u-roles'), state.roles,
        u ? (u.roles || []).map(function (r) { return r.id; }) : preset);
    renderCheckList($('u-projects'), state.allProjects,
        u ? (u.projectIds || []).slice() : [], 'id', 'displayName');
    const rolesBox = $('u-roles');
    if (rolesBox) { rolesBox.onchange = refreshUserProjectHint; }
    refreshUserProjectHint();
    // 兜底：这个页签可能早就打开着了（项目是在别处新建的），再拉一次最新列表重画，
    // 保留管理员此刻已经勾好的选择 —— 免得"看到的项目列表"和"保存时提交的"不一致。
    refreshAllProjects().then(function (list) {
        if (list && $('user-mask') && !$('user-mask').classList.contains('hidden')) {
            renderCheckList($('u-projects'), list, checkedIds($('u-projects')), 'id', 'displayName');
            refreshUserProjectHint();
        }
    });
}

/**
 * 「可进入的项目」下方的提示：勾了测试 / 产品经理 / 售后这类角色时，
 * 该账号本来就能进全部项目，下面的项目勾选只是记成员，不影响可见范围 —— 不说明会让人以为没生效。
 */
function refreshUserProjectHint() {
    const hint = $('u-project-hint');
    if (!hint) { return; }
    const box = $('u-roles');
    let hit = null;
    if (box) {
        const cbs = box.querySelectorAll('input[type="checkbox"]');
        for (let i = 0; i < cbs.length; i++) {
            if (!cbs[i].checked) { continue; }
            const r = state.roles.filter(function (x) {
                return String(x.id) === String(cbs[i].value);
            })[0];
            if (r && r.allProjects) { hit = r.name; break; }
        }
    }
    hint.textContent = hit
        ? '已勾选「' + hit + '」：该角色默认可见并可进入全部项目，下面的项目勾选不影响可见范围（只是记一笔成员）。'
        : '';
    hint.classList.toggle('hidden', !hit);
}

function renderCheckList(box, items, selectedIds, valueKey, labelKey) {
    box.innerHTML = '';
    if (!items.length) {
        box.innerHTML = '<div class="hint">暂无可选项</div>';
        return;
    }
    const vk = valueKey || 'id';
    const lk = labelKey || 'name';
    items.forEach(function (it) {
        const lab = document.createElement('label');
        lab.className = 'check-item';
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.value = it[vk];
        cb.checked = selectedIds.indexOf(it[vk]) >= 0;
        const span = document.createElement('span');
        span.innerHTML = '<b>' + escapeHtml(it[lk] || it.code || it.username || '') + '</b>'
            + (it.description ? '<span class="hint" style="margin-left:6px;font-size:12px">'
                + escapeHtml(it.description) + '</span>' : '');
        lab.appendChild(cb);
        lab.appendChild(span);
        box.appendChild(lab);
    });
}

function closeUserDialog() {
    $('user-mask').classList.add('hidden');
}

async function saveUser() {
    const id = $('u-id').value;
    const roleIds = checkedIds($('u-roles'));
    const projectIds = checkedIds($('u-projects'));
    try {
        if (!id) {
            const username = $('u-username').value.trim();
            if (!username) { toast('请填写登录名', 'err'); return; }
            const r = await api('POST', '/api/admin/users', {
                username: username,
                displayName: $('u-display').value.trim() || username,
                roleIds: roleIds,
                projectIds: projectIds
            });
            toast((r && r.warning) || '已创建用户', 'ok');
        } else {
            await api('POST', '/api/admin/users/' + id, {
                displayName: $('u-display').value.trim(),
                enabled: $('u-enabled').checked
            });
            await api('POST', '/api/admin/users/' + id + '/roles', { roleIds: roleIds });
            await api('POST', '/api/admin/users/' + id + '/projects', { projectIds: projectIds });
            toast('已保存', 'ok');
        }
        closeUserDialog();
        await loadUsers();
    } catch (e) {
        toast('保存失败：' + e.message, 'err');
    }
}

function checkedIds(box) {
    return Array.prototype.slice.call(box.querySelectorAll('input[type="checkbox"]'))
        .filter(function (cb) { return cb.checked; })
        .map(function (cb) { return parseInt(cb.value, 10); });
}

/* ============================================================ 在线用户 */

/**
 * 页面每 45 秒报一次到。
 *
 * <p>走的是已有的 `GET /api/auth/me?ping=1`：那条分支在服务端一次库都不查，
 * 只为让在线台账知道"这个页面还开着"。**没有为它新增接口。**
 */
function startPresenceHeartbeat() {
    if (presenceTimer || !state.me) { return; }
    const ping = async function () {
        try {
            const r = await api('GET', '/api/auth/me?ping=1');
            if (!r || !r.loggedIn) {
                // 服务端已经不认这个会话了（重启、会话过期、账号被停用）：停掉心跳并回登录页
                stopPresenceHeartbeat();
                state.me = null;
                showLogin();
            }
        } catch (e) {
            // 网络抖一下、服务端正在重启都会落到这里：不打扰用户，下个周期再试。
            // （401 已经由 api() 统一处理成弹登录框了）
        }
    };
    presenceTimer = setInterval(ping, 45000);
    ping();   // 立刻报一次：刚登录/刚刷新时不用等 45 秒才出现在在线名单里
}

function stopPresenceHeartbeat() {
    if (presenceTimer) { clearInterval(presenceTimer); presenceTimer = null; }
}

/** 「在线用户」页开着时每 30 秒拉一次名单；切走就停，别让它在后台空转。 */
function startOnlineRefresh() {
    if (onlineTimer) { return; }
    onlineTimer = setInterval(function () {
        if (!document.hidden) { loadOnline(); }   // 页面切到后台就不刷了：没人看
    }, 30000);
}

function stopOnlineRefresh() {
    if (onlineTimer) { clearInterval(onlineTimer); onlineTimer = null; }
}

async function loadOnline() {
    const tb = $('online-rows');
    if (!tb) { return; }
    let data;
    try {
        data = await api('GET', '/api/admin/online');
    } catch (e) {
        tb.innerHTML = '<tr><td colspan="9" class="hint">加载失败：' + escapeHtml(e.message) + '</td></tr>';
        return;
    }
    renderOnlineRows(data);
}

function renderOnlineRows(data) {
    const tb = $('online-rows');
    if (!tb) { return; }
    const items = (data && data.items) || [];
    const sum = $('online-sum');
    if (sum) {
        sum.textContent = '当前在线 ' + items.length + ' 人'
            + (data && data.askingCount ? '，其中 ' + data.askingCount + ' 人正在提问' : '');
    }
    tb.innerHTML = '';
    if (!items.length) {
        tb.innerHTML = '<tr><td colspan="9" class="hint">此刻没有人在线（最近 '
            + ((data && data.windowSeconds) || 120) + ' 秒内没有页面活动）</td></tr>';
        return;
    }
    items.forEach(function (it) {
        const tr = document.createElement('tr');
        const roles = (it.roles || []).join(' · ');
        tr.innerHTML = '<td class="mono">' + escapeHtml(it.username) + '</td>'
            + '<td>' + escapeHtml(it.displayName || '-') + '</td>'
            + '<td style="font-size:12px">' + escapeHtml(roles || '未分配') + '</td>'
            + '<td>' + escapeHtml(it.project || '-') + '</td>'
            + '<td class="mono" style="font-size:12px">' + escapeHtml(it.ip || '-') + '</td>'
            + '<td style="font-size:12px">' + escapeHtml(fmtTime(it.loginAt)) + '</td>'
            + '<td class="num">' + escapeHtml(fmtDuration(it.onlineSeconds)) + '</td>'
            + '<td class="mono" style="font-size:12px">' + escapeHtml(fmtAgo(it.idleSeconds)) + '</td>'
            + '<td>' + (it.asking ? '<span class="badge ok">正在提问</span>'
                : '<span class="badge">空闲</span>') + '</td>';
        tb.appendChild(tr);
    });
}

/** 秒 → "刚刚 / 12 秒前 / 3 分钟前"（最后活动那一列）。 */
function fmtAgo(seconds) {
    const s = Math.max(0, Math.round(seconds || 0));
    if (s < 15) { return '刚刚'; }
    if (s < 60) { return s + ' 秒前'; }
    return Math.round(s / 60) + ' 分钟前';
}

/** 秒 → "40 秒 / 12 分钟 / 1 小时 5 分"（在线时长那一列）。 */
function fmtDuration(seconds) {
    const s = Math.max(0, Math.round(seconds || 0));
    if (s < 60) { return s + ' 秒'; }
    const m = Math.floor(s / 60);
    if (m < 60) { return m + ' 分钟'; }
    const h = Math.floor(m / 60);
    const rest = m % 60;
    return rest ? (h + ' 小时 ' + rest + ' 分') : (h + ' 小时');
}

/* ============================================================ 启动 */

async function boot() {
    await safe(loadProjectOverview);
    await safe(loadModels);
    await safe(loadSessions);
    // 刷新前如果有一轮提问还在跑（sessionStorage 里有存档），接着把它收回来
    await safe(restoreLiveAsk);
}

/** 还没有当前项目时的初始化：只加载与项目无关的部分，别让 409 把整个界面拖垮。 */
async function bootLight() {
    await safe(loadModels);
}

/** 单个接口失败不该让后面的初始化全部不执行。 */
async function safe(fn) {
    try { await fn(); } catch (e) { /* 各自页面自己会提示 */ }
}

/* ============================================== 轮次导航（消息区右侧的刻度条）

   DSH 会话窗口右侧那条「轮次轨道」的移植版：本次会话里**每一次提问一个刻度**，
   hover / 聚焦出预览卡（问题一行 + 回答至多三行），点一下把消息区滚到那一问。

   它只读 #messages 里已经画出来的 DOM，不碰提问流程、SSE、审计 —— 界面口径与取舍见
   styles.css 的「轮次导航」那一段和 docs/adr/0016-session-turn-rail.md。三条注意：

   - **一个刻度 = 一个 `.msg.user` 节点**，不是"一问一答"配对：回答被预算暂停后点「继续查」
     只会多一条助手消息、不会再插一条用户消息，按助手数当刻度会凭空多出一格。
   - 预览文案**每次 hover 现读 DOM**，不缓存：流式回答每 140ms 重写一次正文，缓存必然过期。
   - 消息增减由 MutationObserver 看着（只订阅 #messages 的**直接子节点**）：切会话
     （innerHTML = '' + 整批 append）、新提问、流式气泡上屏都走这条路，于是不用在
     appendUserMessage / createStreamingBubble 里各挂一次刷新调用。流式增量改的是气泡
     **内部**的节点，不会触发它 —— 那正是我们要的，否则每 140ms 就要重建一次刻度。 */

const TURN_RAIL_MIN_WIDTH = 440; // 消息区窄于这个宽度就整条藏掉（判据是消息区自己的宽度，不是视口）
const TURN_RAIL_MIN_HEIGHT = 60; // 消息区矮于这个高度也藏掉：沟槽只剩几像素时连一个刻度都站不下
const TURN_RAIL_Q_CLIP = 50;     // 预览里问题截断到多少字（与 DSH 的 50 字同口径）
const TURN_RAIL_A_CLIP = 120;    // 预览里回答截断到多少字（与 DSH 的 120 字同口径）

const turnRail = {
    ticks: [],       // [{ el: 用户消息节点, tick: 刻度按钮 }]
    active: -1,      // 当前阅读位置落在第几问上
    hover: -1,       // 指针 / 焦点停在第几问上（-1 = 没停）
    previewEl: null,
    rafId: 0
};

/** 消息区里所有"提问那个气泡"（按文档顺序）。 */
function turnRailTurnEls() {
    const box = $('messages');
    const out = [];
    if (!box) { return out; }
    for (let i = 0; i < box.children.length; i++) {
        const el = box.children[i];
        if (el.classList && el.classList.contains('msg') && el.classList.contains('user')) { out.push(el); }
    }
    return out;
}

/** 压成一行并截断（预览卡里只放得下这么多）。 */
function turnRailClip(text, limit) {
    const s = String(text == null ? '' : text).replace(/\s+/g, ' ').trim();
    return s.length > limit ? s.slice(0, limit) + '…' : s;
}

/**
 * 这一问的回答摘要：往后收集助手气泡的正文，直到下一条提问为止。
 *
 * <p>返回 `{ text, typing }` —— typing 表示这一轮还在流式输出（预览卡里淡一点，跟"已经有结论"区分开）。
 */
function turnRailAnswer(userEl) {
    let text = '';
    let typing = false;
    let node = userEl.nextElementSibling;
    while (node) {
        if (node.classList && node.classList.contains('msg')) {
            if (node.classList.contains('user')) { break; }
            if (node.classList.contains('assistant')) {
                const md = node.querySelector('.md');
                if (md) {
                    if (md.classList.contains('typing')) { typing = true; }
                    const t = md.textContent.trim();
                    if (t) { text += (text ? ' ' : '') + t; }
                }
            }
        }
        if (text.length > TURN_RAIL_A_CLIP * 3) { break; } // 够截断了，别为一条预览扫完整个会话
        node = node.nextElementSibling;
    }
    return { text: text, typing: typing };
}

/** 按最新的提问列表重建刻度（节点没变就原样留着，保住 hover / 焦点）。 */
function turnRailRebuild(turns) {
    const track = $('turn-rail-track');
    turnRail.ticks = [];
    turnRail.active = -1;
    turnRail.hover = -1;
    turnRailHidePreview();
    if (!track) { return; }
    track.innerHTML = '';
    turns.forEach(function (el, i) {
        const tick = document.createElement('button');
        tick.type = 'button';
        tick.className = 'turn-tick';
        tick.innerHTML = '<span class="mk"></span>';
        const q = turnRailClip(el.querySelector('.md') ? el.querySelector('.md').textContent : '', TURN_RAIL_Q_CLIP);
        tick.setAttribute('aria-label', '第 ' + (i + 1) + ' 次提问：' + (q || '（没有文字）'));
        tick.addEventListener('mouseenter', function () { turnRailShowPreview(i); });
        tick.addEventListener('focus', function () { turnRailShowPreview(i); });
        tick.addEventListener('click', function () { turnRailScrollTo(i); });
        track.appendChild(tick);
        turnRail.ticks.push({ el: el, tick: tick });
    });
}

/** 重建 / 重算整条导航：消息变了、宽度变了、显示状态可能变了都走这里。 */
function turnRailRefresh() {
    const rail = $('turn-rail');
    const area = $('msg-area');
    if (!rail || !area) { return; }
    const turns = turnRailTurnEls();
    let same = turns.length === turnRail.ticks.length;
    if (same) {
        for (let i = 0; i < turns.length; i++) {
            if (turnRail.ticks[i].el !== turns[i]) { same = false; break; }
        }
    }
    if (!same) { turnRailRebuild(turns); }
    // 用 .msg-area 的宽度判隐藏：它把消息区与刻度条一起包着，藏不藏刻度都不改变它自己的宽度。
    // 若改用 #messages 的宽度判，藏掉后消息区宽 22px、又够阈值了 —— 会来回闪。
    // 高度也判一道：窗口被压得很矮时消息区只剩几像素，沟槽里连一个刻度都站不下。
    const show = turnRail.ticks.length > 0 &&
        area.clientWidth >= TURN_RAIL_MIN_WIDTH &&
        area.clientHeight >= TURN_RAIL_MIN_HEIGHT;
    rail.classList.toggle('hidden', !show);
    if (show) {
        turnRailUpdateActive(true);
        turnRailUpdateHints();
    }
}

/** 当前阅读位置落在哪一问上：贴底时就是最后一问，否则取"顶端已经滚过阅读线"的最后那一问。 */
function turnRailUpdateActive(force) {
    const box = $('messages');
    if (!box || !turnRail.ticks.length) { return; }
    let idx;
    if (box.scrollHeight - box.clientHeight - box.scrollTop <= 4) {
        idx = turnRail.ticks.length - 1;
    } else {
        const line = box.getBoundingClientRect().top + Math.min(140, box.clientHeight * 0.34);
        idx = 0;
        // 从后往前找：贴着阅读线的那一问通常就在最后一屏里，找到就停
        for (let i = turnRail.ticks.length - 1; i >= 0; i--) {
            if (turnRail.ticks[i].el.getBoundingClientRect().top <= line) { idx = i; break; }
        }
    }
    if (idx === turnRail.active && !force) { return; }
    turnRail.active = idx;
    turnRail.ticks.forEach(function (t, i) { t.tick.classList.toggle('active', i === idx); });
    // 指针不在轨道上时把活跃刻度带进视野；指针在轨道上就让用户自己滚（与 DSH 同一条口径）
    if (turnRail.hover < 0) { turnRailEnsureTickVisible(idx); }
    turnRailUpdateHints();
}

/** 刻度多于沟槽高度时在框内滚：把当前刻度挪进可视区，两端渐变交给 updateHints。 */
function turnRailEnsureTickVisible(i) {
    const track = $('turn-rail-track');
    const t = turnRail.ticks[i];
    if (!track || !t) { return; }
    const tickRect = t.tick.getBoundingClientRect();
    const trackRect = track.getBoundingClientRect();
    const top = tickRect.top - trackRect.top; // 相对轨道可视区（不依赖 offsetParent 是哪一层）
    if (top < 2) {
        track.scrollTop += top - 2;
    } else if (top + tickRect.height > track.clientHeight - 2) {
        track.scrollTop += top + tickRect.height - track.clientHeight + 2;
    }
}

/** 轨道还能往上 / 往下滚时把那一端淡出去（方向指示就是这条渐变）。 */
function turnRailUpdateHints() {
    const track = $('turn-rail-track');
    if (!track) { return; }
    const max = track.scrollHeight - track.clientHeight;
    track.classList.toggle('can-up', track.scrollTop > 1);
    track.classList.toggle('can-down', max > 1 && track.scrollTop < max - 1);
}

function turnRailHidePreview() {
    turnRail.hover = -1;
    if (turnRail.previewEl) { turnRail.previewEl.classList.add('hidden'); }
}

/**
 * 出预览卡：问题一行 + 回答至多三行。
 *
 * <p>卡片跟着刻度走并夹在轨道高度以内 —— 沟槽只有 22px 宽，卡片是往左浮到消息区上的。
 */
function turnRailShowPreview(i) {
    const rail = $('turn-rail');
    const t = turnRail.ticks[i];
    if (!rail || !t) { return; }
    turnRail.hover = i;
    if (!turnRail.previewEl) {
        const el = document.createElement('div');
        el.className = 'turn-rail-preview hidden';
        rail.appendChild(el);
        turnRail.previewEl = el;
    }
    const p = turnRail.previewEl;
    const md = t.el.querySelector('.md');
    const q = turnRailClip(md ? md.textContent : '', TURN_RAIL_Q_CLIP);
    const a = turnRailAnswer(t.el);
    p.innerHTML = '<div class="n">第 ' + (i + 1) + ' / ' + turnRail.ticks.length + ' 次提问</div>' +
        '<div class="q">' + escapeHtml(q || '（没有文字）') + '</div>' +
        '<div class="a' + (a.typing ? ' typing' : '') + '">' +
        escapeHtml(turnRailClip(a.text, TURN_RAIL_A_CLIP) || (a.typing ? '正在分析…' : '（本次没有结论）')) +
        '</div>';
    p.classList.remove('hidden');
    const railRect = rail.getBoundingClientRect();
    const tickRect = t.tick.getBoundingClientRect();
    const top = tickRect.top - railRect.top + tickRect.height / 2 - p.offsetHeight / 2;
    p.style.top = Math.max(0, Math.min(top, Math.max(0, rail.clientHeight - p.offsetHeight))) + 'px';
}

/** 点到哪一问就滚到哪一问（顶到消息区上沿，留 8px 余量）。 */
function turnRailScrollTo(i) {
    const box = $('messages');
    const t = turnRail.ticks[i];
    if (!box || !t) { return; }
    const top = t.el.getBoundingClientRect().top - box.getBoundingClientRect().top + box.scrollTop - 8;
    const reduce = window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const target = Math.max(0, top);
    if (box.scrollTo && !reduce) {
        box.scrollTo({ top: target, behavior: 'smooth' });
    } else {
        box.scrollTop = target;
    }
}

/** 把焦点挪到第 i 个刻度（预览跟着焦点走）。 */
function turnRailFocus(i) {
    const t = turnRail.ticks[i];
    if (t) { t.tick.focus(); }
}

/** 一次性接线：调用点在 main() 里（DOM 是静态的，登录与否都能先挂上）。 */
function initTurnRail() {
    const box = $('messages');
    const rail = $('turn-rail');
    const track = $('turn-rail-track');
    const area = $('msg-area');
    if (!box || !rail || !track || !area) { return; }
    // 只看直接子节点：流式增量改的是气泡内部，不该让刻度跟着重建
    new MutationObserver(function () { turnRailRefresh(); }).observe(box, { childList: true });
    // 滚动一次能打出几十个事件，按帧合一次
    box.addEventListener('scroll', function () {
        if (turnRail.rafId) { return; }
        turnRail.rafId = requestAnimationFrame(function () {
            turnRail.rafId = 0;
            turnRailUpdateActive(false);
        });
    }, { passive: true });
    track.addEventListener('scroll', turnRailUpdateHints, { passive: true });
    if (window.ResizeObserver) {
        // 观察 .msg-area：窗口缩放 / 铺满切换都走它（它的宽度不受刻度条藏不藏影响）
        new ResizeObserver(function () { turnRailRefresh(); }).observe(area);
    } else {
        window.addEventListener('resize', turnRailRefresh);
    }
    rail.addEventListener('mouseleave', function () {
        if (!rail.contains(document.activeElement)) { turnRailHidePreview(); }
    });
    rail.addEventListener('focusout', function (e) {
        if (!rail.contains(e.relatedTarget)) { turnRailHidePreview(); }
    });
    rail.addEventListener('keydown', function (e) {
        if (turnRail.hover < 0) { return; }
        if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
            e.preventDefault();
            const step = e.key === 'ArrowDown' ? 1 : -1;
            turnRailFocus(Math.max(0, Math.min(turnRail.ticks.length - 1, turnRail.hover + step)));
        } else if (e.key === 'Home' || e.key === 'End') {
            e.preventDefault();
            turnRailFocus(e.key === 'Home' ? 0 : turnRail.ticks.length - 1);
        } else if (e.key === 'Escape') {
            turnRailHidePreview();
        }
    });
    turnRailRefresh();
}

(async function main() {
    try {
        const me = await api('GET', '/api/auth/me');
        if (me && me.loggedIn) {
            state.me = me;
            hideLogin();
            applyUser();
            await afterAuth();
        } else {
            if (me && me.needAccessCode) {
                $('login-code-field').classList.remove('hidden');
            }
            showLogin();
        }
    } catch (e) {
        showLogin();
    }
    ['login-username', 'login-code', 'login-password'].forEach(function (id) {
        const el = $(id);
        if (el) { el.addEventListener('keydown', function (e) { if (e.key === 'Enter') { doLogin(); } }); }
    });
    ['pwd-old', 'pwd-new', 'pwd-confirm'].forEach(function (id) {
        const el = $(id);
        if (el) { el.addEventListener('keydown', function (e) { if (e.key === 'Enter') { submitPassword(); } }); }
    });
    // Ctrl+Enter（Mac 上 Cmd+Enter）直接发送提问。
    // 绑在整个提问面板上而不是只绑文本框：焦点在分支下拉、模型下拉上时也能发。
    // e.repeat 是长按自动重复，必须挡掉，否则一按就连续提交好几次。
    const askPanel = $('ask-panel');
    if (askPanel) {
        askPanel.addEventListener('keydown', function (e) {
            if (e.key !== 'Enter' || !(e.ctrlKey || e.metaKey) || e.repeat) { return; }
            e.preventDefault();
            ask();
        });
    }
    const switcher = $('project-switch');
    if (switcher) { switcher.addEventListener('change', function () { switchProject(switcher.value); }); }

    // 问答配置 / 分支：默认都收起；模型 / 思考级别改了要刷新浮层里那行摘要
    toggleAskSetup(false);
    toggleBranchPop(false);
    // 浮层：点它自己和那颗按钮以外的地方就收起；Esc 也收（只在它真开着时拦一下，
    // 免得跟"Esc 退出铺满"那条打架 —— 所以这个监听走 capture，并且拦住冒泡）
    document.addEventListener('click', function (ev) {
        const boxes = [$('ask-setup'), $('branch-pop')];
        const open = boxes.some(function (box) { return box && !box.classList.contains('hidden'); });
        if (!open) { return; }
        const inside = boxes.some(function (box) { return box && box.contains(ev.target); })
            || ($('btn-ask-cfg') && $('btn-ask-cfg').contains(ev.target))
            || ($('btn-branch') && $('btn-branch').contains(ev.target));
        if (inside) { return; }
        closePopovers();
    });
    document.addEventListener('keydown', function (ev) {
        if (ev.key !== 'Escape') { return; }
        const open = [$('ask-setup'), $('branch-pop')].some(function (box) {
            return box && !box.classList.contains('hidden');
        });
        if (open) {
            closePopovers();
            ev.stopPropagation();
        }
    }, true);
    const msel = $('model-select');
    if (msel) { msel.addEventListener('change', updateAskSummary); }
    const tsel = $('thinking-select');
    if (tsel) { tsel.addEventListener('change', updateAskSummary); }

    // 提问输入区：默认展开；文本框里改了内容要同步折叠态的摘要条（附件那边在 renderAttachments 里同步）
    syncAskbox();
    const qbox = $('question');
    if (qbox) { qbox.addEventListener('input', updateAskboxSummary); }

    // 全屏是页面内的铺满层（没调原生全屏 API），Esc 由这里收：浏览器那边没有 fullscreenchange 可听
    document.addEventListener('keydown', function (e) {
        if (e.key !== 'Escape') { return; }
        const panel = $('ask-panel');
        if (panel && panel.classList.contains('panel-full')) { setPanelFull(false); }
    });
    // 消息区右侧的轮次导航：只读 #messages 里已经画出来的消息，与提问流程互不影响
    initTurnRail();
    updateAskSummary();
})();
