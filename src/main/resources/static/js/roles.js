// 角色管理页（用户体系 Task 5）：角色卡片列表 + 权限点矩阵勾选（显式保存）/ 自建角色 / 删除。
// 后端接口：GET /api/roles（角色列表 + 各自权限点 + userCount）、POST /api/roles（自建角色）、
//   PUT /api/roles/{key}/permissions（全量替换权限集）、DELETE /api/roles/{key}（删除自建角色）。
// 页面仅 super_admin 可达（/api/roles 权限点=roles；菜单按权限下发后其他角色无入口，直连地址也 403）。
// XSS 防线：渲染一律 createElement + textContent，不拼 innerHTML。
// 交互遵循「显式保存」：权限勾选在每张卡片内点「保存权限」才提交；新建角色在弹层内点「保存」提交；删除需 appConfirm。

const el = id => document.getElementById(id);

// 权限点展示口径：与 PermissionRegistry.ALL_PAGE_KEYS 同源（勾选 value 即权限点 key），
// 按页面菜单分组分区展示；20 个权限点全部覆盖，顺序即勾选顺序。
const PERMISSION_SECTIONS = [
    { title: 'AI 能力', keys: ['support', 'support-dashboard', 'knowledge', 'ticket-insights'] },
    { title: '工单', keys: ['ticket-dashboard', 'ticket-reports', 'ticket-prepair', 'ticket-qa', 'ticket-sync'] },
    { title: '运维与工具', keys: ['env', 'build-info', 'jenkins', 'rsa', 'feedback'] },
    { title: '系统', keys: ['config', 'group-management', 'menus', 'audit', 'users', 'roles'] }
];
const PERMISSION_LABELS = {
    'support': '智能支持',
    'support-dashboard': '支持看板',
    'knowledge': '排查知识',
    'ticket-insights': '经验库',
    'ticket-dashboard': '工单看板',
    'ticket-reports': 'AI 报告',
    'ticket-prepair': '预修复单',
    'ticket-qa': '工单问答',
    'ticket-sync': '工单同步',
    'env': '客户列表',
    'build-info': '构建信息',
    'jenkins': 'Jenkins 视图',
    'rsa': 'RSA 工具',
    'feedback': '建议反馈',
    'config': '全局配置',
    'group-management': '项目组设置',
    'menus': '菜单管理',
    'audit': '审计日志',
    'users': '用户管理',
    'roles': '角色管理'
};

let roles = [];    // 角色列表缓存（后端 roles 字段：roleKey/name/builtIn/permissions/userCount）
let saving = false; // 任意保存请求进行中（防重复提交）

/** 权限点 key → 展示名（未知 key 回显 key 自身，防新增权限点漏配） */
function permLabel(key) {
    return PERMISSION_LABELS[key] || key;
}

// ---------- 列表渲染 ----------

async function loadList() {
    const box = el('rm-list');
    try {
        const data = await api('/api/roles');
        roles = data.roles || [];
    } catch (e) {
        box.textContent = '加载失败：' + e.message;
        return;
    }
    renderList();
}

function renderList() {
    const box = el('rm-list');
    box.innerHTML = '';
    if (roles.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'empty-hint';
        tip.textContent = '还没有角色：点右上「+ 新建角色」创建';
        box.appendChild(tip);
        return;
    }
    roles.forEach(role => box.appendChild(renderCard(role)));
}

/** 渲染单张角色卡片：头部（名称/徽标/用户数/删除）+ 权限点矩阵 + 保存权限按钮 */
function renderCard(role) {
    const isSuper = role.roleKey === 'super_admin';
    const card = document.createElement('div');
    card.className = 'rm-card';
    card.dataset.roleKey = role.roleKey;

    // 头部：角色名 + builtIn 徽标 + key + 用户数 +（非内置）删除按钮
    const head = document.createElement('div');
    head.className = 'rm-card-head';
    const title = document.createElement('h3');
    title.textContent = String(role.name || role.roleKey);
    head.appendChild(title);
    if (isSuper) {
        const badge = document.createElement('span');
        badge.className = 'rm-badge-super';
        badge.textContent = '内置 · 权限恒为全部';
        head.appendChild(badge);
    } else if (role.builtIn) {
        const tag = document.createElement('span');
        tag.className = 'rm-tag';
        tag.textContent = '内置角色';
        head.appendChild(tag);
    }
    const keySpan = document.createElement('span');
    keySpan.className = 'rm-role-key';
    keySpan.textContent = String(role.roleKey);
    head.appendChild(keySpan);
    const countSpan = document.createElement('span');
    countSpan.className = 'rm-user-count';
    const n = Number(role.userCount || 0);
    countSpan.textContent = n > 0 ? ('该角色下 ' + n + ' 个用户') : '无用户';
    head.appendChild(countSpan);
    const spacer = document.createElement('div');
    spacer.className = 'rm-card-head-spacer';
    head.appendChild(spacer);
    if (!role.builtIn) {
        const delBtn = document.createElement('button');
        delBtn.type = 'button';
        delBtn.className = 'icon-btn';
        delBtn.textContent = '删除';
        delBtn.addEventListener('click', () => removeRole(role));
        head.appendChild(delBtn);
    }
    card.appendChild(head);

    // 权限点矩阵：按组分区勾选；super_admin 只读（勾选恒为全部且禁用）
    const savedSet = new Set(Array.isArray(role.permissions) ? role.permissions : []);
    const matrix = document.createElement('div');
    matrix.className = 'rm-matrix';
    PERMISSION_SECTIONS.forEach(section => {
        const group = document.createElement('div');
        group.className = 'rm-matrix-group';
        const groupTitle = document.createElement('div');
        groupTitle.className = 'rm-matrix-group-title';
        groupTitle.textContent = section.title;
        group.appendChild(groupTitle);
        const items = document.createElement('div');
        items.className = 'rm-matrix-items';
        section.keys.forEach(key => {
            const label = document.createElement('label');
            const input = document.createElement('input');
            input.type = 'checkbox';
            input.value = key;
            input.dataset.permKey = key;
            if (isSuper) {
                input.checked = true;
                input.disabled = true;
                label.className = 'disabled';
            } else {
                input.checked = savedSet.has(key);
            }
            input.addEventListener('change', () => markDirty(card));
            const span = document.createElement('span');
            span.textContent = permLabel(key);
            label.appendChild(input);
            label.appendChild(span);
            items.appendChild(label);
        });
        group.appendChild(items);
        matrix.appendChild(group);
    });
    card.appendChild(matrix);

    if (isSuper) {
        // 只读说明：不提供保存按钮
        const note = document.createElement('div');
        note.className = 'rm-super-note';
        note.textContent = '超级管理员权限恒为全部页面权限点，不可修改。';
        card.appendChild(note);
        return card;
    }

    // 保存区：显式保存按钮（修改勾选后高亮提示未保存）
    const foot = document.createElement('div');
    foot.className = 'rm-empty-tip';
    foot.style.marginTop = '10px';
    const saveBtn = document.createElement('button');
    saveBtn.type = 'button';
    saveBtn.className = 'btn btn-primary';
    saveBtn.textContent = '保存权限';
    saveBtn.addEventListener('click', () => savePermissions(role, card));
    foot.appendChild(saveBtn);
    const hint = document.createElement('span');
    hint.className = 'rm-save-hint';
    hint.style.marginLeft = '10px';
    hint.textContent = '';
    foot.appendChild(hint);
    card.appendChild(foot);
    return card;
}

/** 勾选变化时提示「有未保存的修改」（显式保存口径） */
function markDirty(card) {
    const hint = card.querySelector('.rm-save-hint');
    if (hint) hint.textContent = '有未保存的修改';
}

// ---------- 保存权限（显式提交） ----------

async function savePermissions(role, card) {
    if (saving) return; // 防重复提交
    const keys = [];
    card.querySelectorAll('input[type="checkbox"][data-perm-key]').forEach(input => {
        if (input.checked) keys.push(input.value);
    });
    saving = true;
    const saveBtn = card.querySelector('button.btn-primary');
    if (saveBtn) saveBtn.disabled = true;
    try {
        await api('/api/roles/' + encodeURIComponent(role.roleKey) + '/permissions', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ permissions: keys })
        });
        toast('权限已保存，实时生效');
        await loadList(); // 回读后端权威状态（去重/校验后的结果）
    } catch (e) {
        toast('保存失败：' + e.message);
    } finally {
        saving = false;
        if (saveBtn) saveBtn.disabled = false;
    }
}

// ---------- 新建角色弹层（显式保存） ----------

function openCreate() {
    el('rm-f-name').value = '';
    el('rm-new-mask').style.display = 'flex';
    el('rm-f-name').focus();
}

function closeCreate() {
    el('rm-new-mask').style.display = 'none';
}

async function saveCreate() {
    if (saving) return; // 防重复提交
    const name = el('rm-f-name').value.trim();
    if (!name) { toast('角色名称不能为空'); return; }
    if (name.length > 50) { toast('角色名称不能超过 50 字'); return; }
    saving = true;
    const saveBtn = el('rm-new-save');
    saveBtn.disabled = true;
    try {
        await api('/api/roles', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ name: name })
        });
        toast('已创建，默认无权限');
        closeCreate();
        await loadList();
    } catch (e) {
        toast('创建失败：' + e.message);
    } finally {
        saving = false;
        saveBtn.disabled = false;
    }
}

// ---------- 删除角色（appConfirm；角色下有用户时后端拒绝并提示转移） ----------

async function removeRole(role) {
    const n = Number(role.userCount || 0);
    const ok = await appConfirm(n > 0
        ? '角色「' + (role.name || role.roleKey) + '」下仍有 ' + n + ' 个用户，须先在用户管理页转移后才能删除。仍要尝试删除吗？'
        : '确认删除角色「' + (role.name || role.roleKey) + '」？删除后不可恢复。');
    if (!ok) return;
    try {
        await api('/api/roles/' + encodeURIComponent(role.roleKey), { method: 'DELETE' });
        toast('已删除');
        await loadList();
    } catch (e) {
        toast('删除失败：' + e.message);
    }
}

// ---------- 事件绑定与初始化 ----------

el('rm-new').addEventListener('click', openCreate);
el('rm-new-save').addEventListener('click', saveCreate);
el('rm-new-cancel').addEventListener('click', closeCreate);
el('rm-new-close').addEventListener('click', closeCreate);
el('rm-new-mask').addEventListener('click', e => {
    if (e.target === el('rm-new-mask')) closeCreate();
});
el('rm-f-name').addEventListener('keydown', e => {
    if (e.key === 'Enter') saveCreate();
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadList();
})();
