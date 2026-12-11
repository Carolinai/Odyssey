// 用户管理页（用户体系 Task 4）：用户列表 / 建号 / 重置密码 / 改派角色 / 禁用切换。
// 后端接口：GET /api/users（列表 + 角色下拉数据）、POST /api/users（建号）、
//   PUT /api/users/{account}/password（重置）、PUT /api/users/{account}/role（改派）、
//   PUT /api/users/{account}/disabled（禁用/启用）。
// 页面仅 super_admin 可达（/api/users 权限点=users；菜单按权限下发后其他角色无入口，直连地址也 403）。
// XSS 防线：列表一律 createElement + textContent，不拼 innerHTML。
// 交互遵循「显式保存」：建号/重置密码在弹层内点「保存」才提交；角色改派在下拉选择后点「保存」提交；禁用切换需 appConfirm。

const el = id => document.getElementById(id);
const ACCOUNT_PATTERN = /^[a-zA-Z0-9_-]{2,32}$/;

let users = [];   // 用户列表缓存（后端 users 字段）
let roles = [];   // 角色下拉数据（后端 roles 字段：roleKey/name/builtIn）
let resettingAccount = null; // 重置密码弹层当前账号
let saving = false;          // 任意保存请求进行中（弹层按钮防重复提交）

/** 角色 key → 显示名：缺失回显 key */
function roleName(key) {
    const r = roles.find(x => x && x.roleKey === key);
    return (r && r.name && String(r.name).trim()) ? String(r.name) : (key || '—');
}

function pad(n) { return String(n).padStart(2, '0'); }
function fmtDate(ms) {
    if (!ms) return '—';
    const d = new Date(ms);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
        + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
}

// ---------- 列表 ----------

async function loadList() {
    const box = el('um-list');
    try {
        const data = await api('/api/users');
        users = data.users || [];
        roles = data.roles || [];
    } catch (e) {
        box.textContent = '加载失败：' + e.message;
        return;
    }
    renderList();
}

function renderList() {
    const box = el('um-list');
    box.innerHTML = '';
    if (users.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'empty-hint';
        tip.textContent = '还没有用户：点右上「+ 新建用户」创建第一个账号';
        box.appendChild(tip);
        return;
    }
    const table = document.createElement('table');
    table.className = 'sync-table';
    const thead = document.createElement('thead');
    const headRow = document.createElement('tr');
    ['姓名', '账号', '角色', '绑定', '状态', '创建时间', '操作'].forEach(t => {
        const th = document.createElement('th');
        th.textContent = t;
        headRow.appendChild(th);
    });
    thead.appendChild(headRow);
    table.appendChild(thead);
    const tbody = document.createElement('tbody');
    users.forEach(u => {
        const isSuper = u.role === 'super_admin';
        const tr = document.createElement('tr');
        // 姓名（缺失回显账号）
        const tdName = document.createElement('td');
        tdName.textContent = (u.name && String(u.name).trim()) ? String(u.name) : String(u.account || '');
        tr.appendChild(tdName);
        // 账号
        const tdAccount = document.createElement('td');
        tdAccount.textContent = String(u.account || '');
        tdAccount.className = 'um-account';
        tr.appendChild(tdAccount);
        // 角色：super_admin 账号只读展示；其余为下拉 + 显式「保存」按钮（防自锁由后端兜底）
        const tdRole = document.createElement('td');
        if (isSuper) {
            tdRole.textContent = roleName(u.role);
        } else {
            const wrap = document.createElement('div');
            wrap.className = 'um-role-cell';
            const select = document.createElement('select');
            select.className = 'um-role-select';
            roles.forEach(r => {
                const opt = document.createElement('option');
                opt.value = r.roleKey;
                opt.textContent = r.name || r.roleKey;
                if (r.roleKey === u.role) opt.selected = true;
                select.appendChild(opt);
            });
            const saveBtn = document.createElement('button');
            saveBtn.type = 'button';
            saveBtn.className = 'icon-btn';
            saveBtn.textContent = '保存';
            saveBtn.addEventListener('click', () => changeRole(u, select.value));
            wrap.appendChild(select);
            wrap.appendChild(saveBtn);
            tdRole.appendChild(wrap);
        }
        tr.appendChild(tdRole);
        // 绑定标识：Jenkins 绑定 / 本地
        const tdBind = document.createElement('td');
        if (u.jenkinsBound) {
            const tag = document.createElement('span');
            tag.className = 'um-tag';
            tag.textContent = 'Jenkins 绑定';
            tdBind.appendChild(tag);
        } else {
            tdBind.textContent = '本地';
        }
        tr.appendChild(tdBind);
        // 状态：正常 / 已禁用徽标
        const tdStatus = document.createElement('td');
        if (u.disabled) {
            const badge = document.createElement('span');
            badge.className = 'um-badge-disabled';
            badge.textContent = '已禁用';
            tdStatus.appendChild(badge);
        } else {
            tdStatus.textContent = '正常';
            tdStatus.className = 'um-ok';
        }
        tr.appendChild(tdStatus);
        // 创建时间
        const tdTime = document.createElement('td');
        tdTime.textContent = fmtDate(u.createdAt);
        tr.appendChild(tdTime);
        // 操作：重置密码 / 禁用（启用）
        const tdOps = document.createElement('td');
        const pwBtn = document.createElement('button');
        pwBtn.type = 'button';
        pwBtn.className = 'icon-btn';
        pwBtn.textContent = '重置密码';
        pwBtn.addEventListener('click', () => openReset(u));
        tdOps.appendChild(pwBtn);
        const disBtn = document.createElement('button');
        disBtn.type = 'button';
        disBtn.className = 'icon-btn';
        disBtn.style.marginLeft = '6px';
        disBtn.textContent = u.disabled ? '启用' : '禁用';
        disBtn.addEventListener('click', () => toggleDisabled(u));
        tdOps.appendChild(disBtn);
        tr.appendChild(tdOps);
        tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    box.appendChild(table);
}

// ---------- 建号弹层（显式保存） ----------

function openCreate() {
    el('um-f-account').value = '';
    el('um-f-name').value = '';
    el('um-f-password').value = '';
    // 角色下拉：内置角色在前、按后端顺序；列表尚未加载完时也兜底三内置角色
    const select = el('um-f-role');
    select.innerHTML = '';
    const options = roles.length ? roles : [
        { roleKey: 'super_admin', name: '超级管理员' },
        { roleKey: 'admin', name: '管理员' },
        { roleKey: 'member', name: '普通成员' }
    ];
    options.forEach(r => {
        const opt = document.createElement('option');
        opt.value = r.roleKey;
        opt.textContent = r.name || r.roleKey;
        select.appendChild(opt);
    });
    select.value = 'member'; // 默认普通成员，防误建超管
    el('um-new-mask').style.display = 'flex';
    el('um-f-account').focus();
}

function closeCreate() {
    el('um-new-mask').style.display = 'none';
}

async function saveCreate() {
    if (saving) return; // 防重复提交
    const account = el('um-f-account').value.trim();
    const name = el('um-f-name').value.trim();
    const password = el('um-f-password').value;
    const role = el('um-f-role').value;
    if (!account) { toast('账号不能为空'); return; }
    if (!ACCOUNT_PATTERN.test(account)) { toast('账号须为 2-32 位字母、数字、下划线或中划线'); return; }
    if (password.length < 6) { toast('初始密码不能少于 6 位'); return; }
    if (!role) { toast('请选择角色'); return; }
    saving = true;
    const saveBtn = el('um-new-save');
    saveBtn.disabled = true;
    try {
        await api('/api/users', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ account: account, name: name, password: password, role: role })
        });
        toast('已创建');
        closeCreate();
        await loadList();
    } catch (e) {
        toast('创建失败：' + e.message);
    } finally {
        saving = false;
        saveBtn.disabled = false;
    }
}

// ---------- 重置密码弹层（显式保存） ----------

function openReset(user) {
    resettingAccount = String(user.account || '');
    el('um-pw-title').textContent = '重置密码：' + resettingAccount;
    el('um-pw-input').value = '';
    el('um-pw-mask').style.display = 'flex';
    el('um-pw-input').focus();
}

function closeReset() {
    el('um-pw-mask').style.display = 'none';
    resettingAccount = null;
}

async function saveReset() {
    if (saving || !resettingAccount) return; // 防重复提交
    const password = el('um-pw-input').value;
    if (password.length < 6) { toast('新密码不能少于 6 位'); return; }
    saving = true;
    const saveBtn = el('um-pw-save');
    saveBtn.disabled = true;
    try {
        await api('/api/users/' + encodeURIComponent(resettingAccount) + '/password', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ password: password })
        });
        toast('密码已重置');
        closeReset();
    } catch (e) {
        toast('重置失败：' + e.message);
    } finally {
        saving = false;
        saveBtn.disabled = false;
    }
}

// ---------- 改派角色（显式保存） ----------

async function changeRole(user, role) {
    if (!role || role === user.role) { toast('角色未变化'); return; }
    try {
        await api('/api/users/' + encodeURIComponent(user.account) + '/role', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ role: role })
        });
        toast('角色已改为「' + roleName(role) + '」');
        await loadList();
    } catch (e) {
        toast('改派失败：' + e.message);
        await loadList(); // 回滚下拉显示（如后端拒绝改 super_admin）
    }
}

// ---------- 禁用切换 ----------

async function toggleDisabled(user) {
    const disabling = !user.disabled;
    const ok = await appConfirm(disabling
        ? '确认禁用账号「' + (user.account || '') + '」？禁用后该账号立即无法登录与访问。'
        : '确认启用账号「' + (user.account || '') + '」？');
    if (!ok) return;
    try {
        await api('/api/users/' + encodeURIComponent(user.account) + '/disabled', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ disabled: disabling })
        });
        toast(disabling ? '已禁用' : '已启用');
        await loadList();
    } catch (e) {
        toast('操作失败：' + e.message);
    }
}

// ---------- 事件绑定与初始化 ----------

el('um-new').addEventListener('click', openCreate);
el('um-new-save').addEventListener('click', saveCreate);
el('um-new-cancel').addEventListener('click', closeCreate);
el('um-new-close').addEventListener('click', closeCreate);
el('um-new-mask').addEventListener('click', e => {
    if (e.target === el('um-new-mask')) closeCreate();
});
el('um-f-password').addEventListener('keydown', e => {
    if (e.key === 'Enter') saveCreate();
});

el('um-pw-save').addEventListener('click', saveReset);
el('um-pw-cancel').addEventListener('click', closeReset);
el('um-pw-close').addEventListener('click', closeReset);
el('um-pw-mask').addEventListener('click', e => {
    if (e.target === el('um-pw-mask')) closeReset();
});
el('um-pw-input').addEventListener('keydown', e => {
    if (e.key === 'Enter') saveReset();
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadList();
})();
