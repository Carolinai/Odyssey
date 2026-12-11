// 项目组设置页（智能支持优化轮 Task 2）：组列表 / 建组 / 改名 / 删除 / 成员管理。
// 后端接口：GET /api/project-groups、POST（建组）、PUT /{id}（改名）、DELETE /{id}、
//   POST /{id}/members {user, isPriority}、DELETE /{id}/members/{user}、PUT /{id}/priority/{user}。
// 项目组用于「委派转发」：转给组时优先接收人（★，同组唯一）直接成为会话归属人。
// XSS 防线：列表一律 createElement + textContent，不拼 innerHTML。
// 交互遵循「显式保存」：建组/改名在弹层内点「保存」才提交；成员的添加/移除/设优先各自显式点击提交。

const el = id => document.getElementById(id);

let groups = [];       // 组列表缓存（含 members）
let editingId = null;  // 建组/改名弹层当前编辑的组 id；null = 新建
let managingId = null; // 成员管理弹层当前组 id
let userNames = {};    // 账号→姓名映射（users/names 全量兜底，照 knowledge.js creatorName 模式）

/** 账号 → 展示名：优先姓名映射，缺失回显账号 */
function displayName(account) {
    if (!account) return '';
    const name = userNames[String(account)];
    return (name && String(name).trim()) ? String(name) : String(account);
}

/**
 * 成员展示名（冒烟反馈）：姓名优先、缺失回显账号。
 * full=true 显示「姓名（账号）」（成员管理弹层表格）；否则只显姓名（组列表摘要行，紧凑）。
 */
function memberLabel(m, full) {
    const user = String(m.user || '');
    const mapped = displayName(user);
    const name = (m.name && String(m.name).trim() && String(m.name) !== user)
        ? String(m.name) : mapped;
    if (!name || name === user) return user || '—';
    return full ? name + '（' + user + '）' : name;
}

/** 组创建人展示名：后端 createdByName 优先（T5 同款旁注），缺失走前端映射兜底，再缺失回显账号 */
function creatorName(group) {
    return group.createdByName || displayName(group.created_by) || '—';
}

function pad(n) { return String(n).padStart(2, '0'); }
function fmtDate(ms) {
    if (!ms) return '—';
    const d = new Date(ms);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
        + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
}

// ---------- 组列表 ----------

async function loadList() {
    const box = el('pg-list');
    try {
        const data = await api('/api/project-groups');
        groups = data.groups || [];
    } catch (e) {
        box.textContent = '加载失败：' + e.message;
        return;
    }
    renderList();
}

function renderList() {
    const box = el('pg-list');
    box.innerHTML = '';
    if (groups.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'empty-hint';
        tip.textContent = '还没有项目组：点右上「+ 新建项目组」创建第一个组';
        box.appendChild(tip);
        return;
    }
    const table = document.createElement('table');
    table.className = 'sync-table';
    const thead = document.createElement('thead');
    const headRow = document.createElement('tr');
    ['组名', '成员', '创建人', '创建时间', '操作'].forEach(t => {
        const th = document.createElement('th');
        th.textContent = t;
        headRow.appendChild(th);
    });
    thead.appendChild(headRow);
    table.appendChild(thead);
    const tbody = document.createElement('tbody');
    groups.forEach(group => {
        const tr = document.createElement('tr');
        // 组名（点击进成员管理）
        const tdName = document.createElement('td');
        const nameLink = document.createElement('a');
        nameLink.href = 'javascript:void(0)';
        nameLink.textContent = group.name || '（未命名）';
        nameLink.addEventListener('click', () => openMembers(group.id));
        tdName.appendChild(nameLink);
        tr.appendChild(tdName);
        // 成员摘要：账号 + ★ 优先接收人
        const tdMembers = document.createElement('td');
        const members = group.members || [];
        if (members.length === 0) {
            tdMembers.textContent = '（暂无成员）';
        } else {
            members.forEach((m, i) => {
                if (i > 0) tdMembers.appendChild(document.createTextNode('、'));
                if (m.isPriority === 1) {
                    const tag = document.createElement('span');
                    tag.className = 'pg-priority-tag';
                    tag.textContent = '★ ' + memberLabel(m, false);
                    tdMembers.appendChild(tag);
                } else {
                    tdMembers.appendChild(document.createTextNode(memberLabel(m, false)));
                }
            });
        }
        tr.appendChild(tdMembers);
        // 创建人（冒烟反馈：显示中文姓名；后端 createdByName 优先，缺失走前端映射兜底）
        const tdBy = document.createElement('td');
        tdBy.textContent = creatorName(group);
        tr.appendChild(tdBy);
        // 创建时间
        const tdTime = document.createElement('td');
        tdTime.textContent = fmtDate(group.created_at);
        tr.appendChild(tdTime);
        // 操作：改组名 / 删除
        const tdOps = document.createElement('td');
        const renameBtn = document.createElement('button');
        renameBtn.type = 'button';
        renameBtn.className = 'icon-btn';
        renameBtn.textContent = '改组名';
        renameBtn.addEventListener('click', () => openEdit(group));
        const delBtn = document.createElement('button');
        delBtn.type = 'button';
        delBtn.className = 'icon-btn';
        delBtn.style.marginLeft = '6px';
        delBtn.textContent = '删除';
        delBtn.addEventListener('click', () => removeGroup(group));
        tdOps.appendChild(renameBtn);
        tdOps.appendChild(delBtn);
        tr.appendChild(tdOps);
        tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    box.appendChild(table);
}

// ---------- 建组 / 改名弹层（显式保存） ----------

/** 打开建组/改名弹层；group 为空 = 新建 */
function openEdit(group) {
    editingId = group ? group.id : null;
    el('pg-edit-title').textContent = group ? '改组名：' + (group.name || '') : '新建项目组';
    el('pg-f-name').value = group ? (group.name || '') : '';
    el('pg-edit-mask').style.display = 'flex';
    el('pg-f-name').focus();
}

function closeEdit() {
    el('pg-edit-mask').style.display = 'none';
    editingId = null;
}

async function saveEdit() {
    if (saving) return; // 防重复提交
    const name = el('pg-f-name').value.trim();
    if (!name) { toast('项目组名称不能为空'); return; }
    if (name.length > 50) { toast('项目组名称不能超过 50 字'); return; }
    saving = true;
    const saveBtn = el('pg-edit-save');
    saveBtn.disabled = true;
    try {
        if (editingId) {
            await api('/api/project-groups/' + editingId, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name })
            });
        } else {
            await api('/api/project-groups', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ name: name })
            });
        }
        toast('已保存');
        closeEdit();
        await loadList();
    } catch (e) {
        toast('保存失败：' + e.message);
    } finally {
        saving = false;
        saveBtn.disabled = false;
    }
}

// ---------- 删除 ----------

async function removeGroup(group) {
    if (!(await appConfirm('确认删除项目组「' + (group.name || '') + '」？其成员列表将一并删除。'))) return;
    try {
        await api('/api/project-groups/' + group.id, { method: 'DELETE' });
        toast('已删除');
        await loadList();
    } catch (e) {
        toast('删除失败：' + e.message);
    }
}

// ---------- 成员管理弹层 ----------

function openMembers(groupId) {
    managingId = groupId;
    const group = groups.find(g => g.id === groupId);
    el('pg-member-title').textContent = '成员管理：' + (group ? (group.name || '') : '#' + groupId);
    el('pg-m-user').value = '';
    el('pg-m-priority').checked = false;
    el('pg-member-mask').style.display = 'flex';
    renderMembers(groupId);
    el('pg-m-user').focus();
}

function closeMembers() {
    el('pg-member-mask').style.display = 'none';
    managingId = null;
}

function renderMembers(groupId) {
    const box = el('pg-member-list');
    box.innerHTML = '';
    const group = groups.find(g => g.id === groupId);
    const members = group ? (group.members || []) : [];
    if (members.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'empty-hint';
        tip.textContent = '暂无成员：上方输入登录账号添加。转给组时会话归属优先接收人（★），组无成员时无法转派。';
        box.appendChild(tip);
        return;
    }
    const table = document.createElement('table');
    table.className = 'sync-table';
    const thead = document.createElement('thead');
    const headRow = document.createElement('tr');
    ['成员', '角色', '添加时间', '操作'].forEach(t => {
        const th = document.createElement('th');
        th.textContent = t;
        headRow.appendChild(th);
    });
    thead.appendChild(headRow);
    table.appendChild(thead);
    const tbody = document.createElement('tbody');
    members.forEach(m => {
        const tr = document.createElement('tr');
        // 成员：姓名（账号）——姓名优先、映射缺失回显账号
        const tdUser = document.createElement('td');
        tdUser.textContent = memberLabel(m, true);
        tr.appendChild(tdUser);
        // 角色：优先接收人★ / 普通成员
        const tdRole = document.createElement('td');
        if (m.isPriority === 1) {
            const tag = document.createElement('span');
            tag.className = 'pg-priority-tag';
            tag.textContent = '★ 优先接收人';
            tdRole.appendChild(tag);
        } else {
            tdRole.textContent = '普通成员';
        }
        tr.appendChild(tdRole);
        // 添加时间
        const tdTime = document.createElement('td');
        tdTime.textContent = fmtDate(m.createdAt);
        tr.appendChild(tdTime);
        // 操作：设为优先接收人 / 移除
        const tdOps = document.createElement('td');
        if (m.isPriority !== 1) {
            const priBtn = document.createElement('button');
            priBtn.type = 'button';
            priBtn.className = 'icon-btn';
            priBtn.textContent = '设为优先接收人';
            priBtn.addEventListener('click', () => setPriority(m));
            tdOps.appendChild(priBtn);
        }
        const delBtn = document.createElement('button');
        delBtn.type = 'button';
        delBtn.className = 'icon-btn';
        delBtn.style.marginLeft = '6px';
        delBtn.textContent = '移除';
        delBtn.addEventListener('click', () => removeMember(m));
        tdOps.appendChild(delBtn);
        tr.appendChild(tdOps);
        tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    box.appendChild(table);
}

/** 成员操作后刷新组列表并就地重渲染成员弹层 */
async function refreshAfterMemberChange() {
    await loadList();
    if (managingId !== null) renderMembers(managingId);
}

async function addMember() {
    if (adding) return; // 防重复提交
    if (managingId === null) return;
    const user = el('pg-m-user').value.trim();
    if (!user) { toast('请填写成员账号'); return; }
    const isPriority = el('pg-m-priority').checked;
    adding = true;
    const addBtn = el('pg-m-add');
    addBtn.disabled = true;
    try {
        await api('/api/project-groups/' + managingId + '/members', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ user: user, isPriority: isPriority })
        });
        toast(isPriority ? '已添加并设为优先接收人' : '已添加');
        el('pg-m-user').value = '';
        el('pg-m-priority').checked = false;
        await refreshAfterMemberChange();
        el('pg-m-user').focus();
    } catch (e) {
        toast('添加失败：' + e.message);
    } finally {
        adding = false;
        addBtn.disabled = false;
    }
}

async function setPriority(member) {
    if (managingId === null) return;
    if (!(await appConfirm('确认将「' + (member.user || '') + '」设为优先接收人？同组原优先接收人将被替换。'))) return;
    try {
        await api('/api/project-groups/' + managingId + '/priority/' + encodeURIComponent(member.user), {
            method: 'PUT'
        });
        toast('已设为优先接收人');
        await refreshAfterMemberChange();
    } catch (e) {
        toast('设置失败：' + e.message);
    }
}

async function removeMember(member) {
    if (managingId === null) return;
    if (!(await appConfirm('确认从组内移除成员「' + (member.user || '') + '」？'))) return;
    try {
        await api('/api/project-groups/' + managingId + '/members/' + encodeURIComponent(member.user), {
            method: 'DELETE'
        });
        toast('已移除');
        await refreshAfterMemberChange();
    } catch (e) {
        toast('移除失败：' + e.message);
    }
}

// ---------- 事件绑定与初始化 ----------

let saving = false; // 建组/改名保存请求进行中
let adding = false; // 成员添加请求进行中

el('pg-new').addEventListener('click', () => openEdit(null));
el('pg-edit-save').addEventListener('click', saveEdit);
el('pg-edit-cancel').addEventListener('click', closeEdit);
el('pg-edit-close').addEventListener('click', closeEdit);
el('pg-edit-mask').addEventListener('click', e => {
    if (e.target === el('pg-edit-mask')) closeEdit();
});
el('pg-f-name').addEventListener('keydown', e => {
    if (e.key === 'Enter') saveEdit();
});
el('pg-m-add').addEventListener('click', addMember);
el('pg-m-user').addEventListener('keydown', e => {
    if (e.key === 'Enter') addMember();
});
el('pg-member-close').addEventListener('click', closeMembers);
el('pg-member-done').addEventListener('click', closeMembers);
el('pg-member-mask').addEventListener('click', e => {
    if (e.target === el('pg-member-mask')) closeMembers();
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadList();
    // 姓名映射兜底（照 knowledge.js）：后端正常时列表已带 name/createdByName；
    // 此拉取覆盖映射缺失场景，到达后重刷列表让成员/创建人显示中文姓名
    api('/api/support/users/names').then(map => {
        userNames = map || {};
        loadList();
    }).catch(() => { /* 拉取失败按账号回显 */ });
})();
