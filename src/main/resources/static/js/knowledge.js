// 排查知识库页（智能支持 m2 Task 6）：列表/关键词检索/新增/编辑/删除。
// 后端接口：GET /api/support/knowledge?q=、POST（手动新增）、PUT /{id}、DELETE /{id}。
// 会话标记解决时 AI 提炼的条目（source=session）与手动条目（source=manual）共用本页维护。
// XSS 防线：列表与表单一律 createElement + textContent，详情正文经 renderMd（内部先转义）。
// 交互遵循「显式保存」：新增/编辑均在弹层内点「保存」才提交，不做改值即存。

const el = id => document.getElementById(id);

let items = [];        // 列表缓存
let editingId = null;  // 当前编辑的知识 id；null = 新增
let saving = false;    // 保存请求进行中（防重复提交）
let userNames = {};    // 账号→姓名映射（users/names，后端未带 createdByName 时前端兜底翻译）

/** 账号 → 展示名：优先姓名映射，缺失回显账号（冒烟反馈 2 兜底口径） */
function displayName(account) {
    if (!account) return '';
    const name = userNames[String(account)];
    return (name && String(name).trim()) ? String(name) : String(account);
}

/** 创建人展示名：后端 createdByName 优先（T5 已输出），缺失走前端映射翻译，再缺失回显账号 */
function creatorName(item) {
    return item.createdByName || displayName(item.created_by) || '—';
}

/** 来源 → 中文标签 */
const SOURCE_LABELS = { session: '会话提炼', manual: '手动' };

function pad(n) { return String(n).padStart(2, '0'); }
function fmtDate(ms) {
    if (!ms) return '—';
    const d = new Date(ms);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
        + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
}

// ---------- 列表 ----------

async function loadList() {
    const box = el('kn-list');
    const q = el('kn-q').value.trim();
    try {
        const data = await api('/api/support/knowledge' + (q ? '?q=' + encodeURIComponent(q) : ''));
        items = data.items || [];
    } catch (e) {
        box.textContent = '加载失败：' + e.message;
        return;
    }
    box.innerHTML = '';
    if (items.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'empty-hint';
        tip.textContent = q ? '没有匹配的知识条目'
            : '还没有知识条目：会话标记解决时自动沉淀，或点右上「+ 新增知识」手动添加';
        box.appendChild(tip);
        return;
    }
    const table = document.createElement('table');
    table.className = 'sync-table';
    const thead = document.createElement('thead');
    const headRow = document.createElement('tr');
    ['标题', '来源', '创建人', '更新时间', '操作'].forEach(t => {
        const th = document.createElement('th');
        th.textContent = t;
        headRow.appendChild(th);
    });
    thead.appendChild(headRow);
    table.appendChild(thead);
    const tbody = document.createElement('tbody');
    items.forEach(item => {
        const tr = document.createElement('tr');
        // 标题（点击看详情）
        const tdTitle = document.createElement('td');
        const titleLink = document.createElement('a');
        titleLink.href = 'javascript:void(0)';
        titleLink.textContent = item.title || '（无标题）';
        titleLink.addEventListener('click', () => openView(item.id));
        tdTitle.appendChild(titleLink);
        tr.appendChild(tdTitle);
        // 来源徽标
        const tdSrc = document.createElement('td');
        const src = document.createElement('span');
        src.className = 'kn-src kn-src-' + (item.source === 'manual' ? 'manual' : 'session');
        src.textContent = SOURCE_LABELS[item.source] || item.source || '—';
        tdSrc.appendChild(src);
        tr.appendChild(tdSrc);
        // 创建人（优化单 14：显示中文姓名；后端 createdByName 优先，缺失走前端映射兜底）
        const tdBy = document.createElement('td');
        tdBy.textContent = creatorName(item);
        tr.appendChild(tdBy);
        // 更新时间
        const tdTime = document.createElement('td');
        tdTime.textContent = fmtDate(item.updated_at);
        tr.appendChild(tdTime);
        // 操作：编辑 / 删除
        const tdOps = document.createElement('td');
        const editBtn = document.createElement('button');
        editBtn.type = 'button';
        editBtn.className = 'icon-btn';
        editBtn.textContent = '编辑';
        editBtn.addEventListener('click', () => openEdit(item));
        const delBtn = document.createElement('button');
        delBtn.type = 'button';
        delBtn.className = 'icon-btn';
        delBtn.style.marginLeft = '6px';
        delBtn.textContent = '删除';
        delBtn.addEventListener('click', () => removeItem(item));
        tdOps.appendChild(editBtn);
        tdOps.appendChild(delBtn);
        tr.appendChild(tdOps);
        tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    box.appendChild(table);
}

// ---------- 详情弹层 ----------

async function openView(id) {
    const item = items.find(x => x.id === id);
    el('kn-view-title').textContent = item ? (item.title || '（无标题）') : '知识 #' + id;
    el('kn-view-meta').textContent = item
        ? '来源：' + (SOURCE_LABELS[item.source] || item.source || '—')
            + ' · 创建人：' + creatorName(item)
            + ' · 更新：' + fmtDate(item.updated_at)
        : '';
    el('kn-view-body').innerHTML = item ? renderMd(item.content_md || '（内容为空）') : '加载中…';
    el('kn-view-mask').style.display = 'flex';
}

// ---------- 新增 / 编辑弹层（显式保存） ----------

/** 打开编辑弹层；item 为空 = 新增 */
function openEdit(item) {
    editingId = item ? item.id : null;
    el('kn-edit-title').textContent = item ? '编辑知识 #' + item.id : '新增知识';
    el('kn-f-title').value = item ? (item.title || '') : '';
    el('kn-f-content').value = item ? (item.content_md || '') : '';
    updateCount();
    el('kn-edit-mask').style.display = 'flex';
    el('kn-f-content').focus();
}

function closeEdit() {
    el('kn-edit-mask').style.display = 'none';
    editingId = null;
}

/** 正文字数提示（≤2000，超出标红，后端同样校验） */
function updateCount() {
    const len = el('kn-f-content').value.length;
    const hint = el('kn-count');
    hint.textContent = len + ' / 2000 字';
    hint.classList.toggle('over', len > 2000);
}

async function saveEdit() {
    if (saving) return; // 防重复提交
    const contentMd = el('kn-f-content').value;
    if (!contentMd.trim()) { toast('知识内容不能为空'); return; }
    if (contentMd.length > 2000) { toast('知识内容不能超过 2000 字'); return; }
    const title = el('kn-f-title').value.trim();
    const body = { contentMd: contentMd };
    if (title) body.title = title; // 标题留空由后端取正文首行
    saving = true;
    const saveBtn = el('kn-edit-save');
    saveBtn.disabled = true;
    try {
        if (editingId) {
            await api('/api/support/knowledge/' + editingId, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body)
            });
        } else {
            await api('/api/support/knowledge', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body)
            });
        }
        toast('已保存');
        closeEdit();
        loadList();
    } catch (e) {
        toast('保存失败：' + e.message);
    } finally {
        saving = false;
        saveBtn.disabled = false;
    }
}

// ---------- 删除 ----------

async function removeItem(item) {
    if (!(await appConfirm('确认删除知识条目「' + (item.title || '无标题') + '」？'))) return;
    try {
        await api('/api/support/knowledge/' + item.id, { method: 'DELETE' });
        toast('已删除');
        loadList();
    } catch (e) {
        toast('删除失败：' + e.message);
    }
}

// ---------- 事件绑定与初始化 ----------

el('kn-search').addEventListener('click', loadList);
el('kn-q').addEventListener('keydown', e => {
    if (e.key === 'Enter') loadList();
});
el('kn-new').addEventListener('click', () => openEdit(null));
el('kn-edit-save').addEventListener('click', saveEdit);
el('kn-edit-cancel').addEventListener('click', closeEdit);
el('kn-edit-close').addEventListener('click', closeEdit);
el('kn-edit-mask').addEventListener('click', e => {
    if (e.target === el('kn-edit-mask')) closeEdit();
});
el('kn-f-content').addEventListener('input', updateCount);
el('kn-view-close').addEventListener('click', () => { el('kn-view-mask').style.display = 'none'; });
el('kn-view-mask').addEventListener('click', e => {
    if (e.target === el('kn-view-mask')) el('kn-view-mask').style.display = 'none';
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadList();
    // 姓名映射兜底：后端正常时列表已带 createdByName；此拉取覆盖旧后端/映射缺失场景，
    // 到达后重刷一次列表让创建人显示中文姓名（冒烟反馈 2）
    api('/api/support/users/names').then(map => {
        userNames = map || {};
        loadList();
    }).catch(() => { /* 拉取失败按账号回显 */ });
})();
