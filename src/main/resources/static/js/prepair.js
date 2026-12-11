// 预修复单页面：手动生成（工单号检索 + 基准分支 + 可选粘贴 commit 降级）、
// 进度轮询（GET /api/tasks/{task 对应的 pre_repair id 详情轮询）、列表与 Markdown 查看/导出
// 后端接口：POST /api/tickets/prepair（触发）、GET 列表/详情/lookup/gitlab-status

const el = id => document.getElementById(id);

// ONES 工单详情页地址（列表工单列跳转用），与其它工单页面一致
const ONES_TASK_URL = 'http://10.10.191.213/project/#/team/3HHnQbuG/project/NfvccPP54SaDCYAS/task/';

let pollTimer = null;
let currentPrepair = null;  // 弹层当前预修复单
let lookupTicket = null;    // 工单号检索结果 {uuid, number, name, customer_name}
let gitlabConfigured = false;

const STATUS_LABEL = {
    pending: '排队中', running: '生成中', done: '完成', failed: '失败'
};

// ---------- 时间 ----------

function pad(n) { return String(n).padStart(2, '0'); }
function fmtTime(ms) {
    if (!ms) return '—';
    const d = new Date(ms);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
        + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
}

// ---------- 生成 ----------

async function lookupTicketByNumber() {
    const number = parseInt(el('g-number').value, 10);
    const box = el('g-ticket');
    if (!number) { box.style.display = 'none'; lookupTicket = null; return; }
    const t = await api('/api/tickets/prepair/lookup?number=' + number);
    if (!t.found) {
        lookupTicket = null;
        box.style.display = 'block';
        box.textContent = '未找到工单 #' + number + '（可能尚未同步，请先到「工单同步」执行同步）';
        return;
    }
    lookupTicket = t;
    box.style.display = 'block';
    box.innerHTML = '#' + t.number + ' ' + escapeHtml(t.name || '')
        + '　客户：<strong>' + escapeHtml(t.customer_name || '-') + '</strong>'
        + '　状态：' + escapeHtml(t.status_name || '-');
}

function escapeHtml(s) {
    return String(s == null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/** 属性值转义（title 等双引号包裹的属性，需额外转义引号） */
function escapeAttr(s) {
    return escapeHtml(s).replace(/"/g, '&quot;');
}

function setProgress(percent, stage) {
    el('g-progress').style.display = 'block';
    el('g-stage').textContent = stage || '执行中…';
    el('g-percent').textContent = percent + '%';
    el('g-bar').style.width = Math.max(0, Math.min(100, percent)) + '%';
}

/** 生成进度轮询：轮 pre_repair 详情（后端任务体已在写 progress 到任务表，但详情接口足够） */
async function pollPrepair(id) {
    let r;
    try {
        r = await api('/api/tickets/prepair/' + id);
    } catch (e) {
        pollTimer = setTimeout(() => pollPrepair(id), 5000);
        return;
    }
    const p = r.prepair;
    if (!p) { pollTimer = setTimeout(() => pollPrepair(id), 5000); return; }
    if (p.status === 'pending' || p.status === 'running') {
        setProgress(50, STATUS_LABEL[p.status] + '（AI 生成中，约 1~2 分钟）');
        pollTimer = setTimeout(() => pollPrepair(id), 3000);
    } else if (p.status === 'done') {
        setProgress(100, '完成');
        setTimeout(() => { el('g-progress').style.display = 'none'; }, 1500);
        loadList();
        openView(id);
    } else {
        el('g-progress').style.display = 'none';
        loadList();
        alert('生成失败：' + (p.error || '未知原因'));
    }
}

async function startGenerate() {
    if (!lookupTicket) {
        await lookupTicketByNumber();
        if (!lookupTicket) { toast('请先填写并查找工单号'); return; }
    }
    const paste = el('g-paste').value.trim();
    const body = {
        ticket_uuid: lookupTicket.uuid,
        base_branch: el('g-base').value.trim()
    };
    if (paste) body.paste_commits = paste;
    const resp = await api('/api/tickets/prepair', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
    });
    if (!resp.started) {
        alert(resp.message || '触发失败');
        return;
    }
    toast('已开始生成');
    setProgress(5, '排队中…');
    pollPrepair(resp.id);
}

// ---------- 列表 ----------

function statusCell(p) {
    if (p.status === 'done') return '<span class="st-done">完成</span>';
    if (p.status === 'failed') return '<span class="st-failed">失败</span>';
    return '<span class="progress">' + (STATUS_LABEL[p.status] || p.status) + '…</span>';
}

async function loadList() {
    const rows = (await api('/api/tickets/prepair')).prepairs || [];
    const box = el('prepair-list');
    if (rows.length === 0) {
        box.innerHTML = '<div class="empty-hint" style="padding:8px 0;">还没有预修复单，上方填写工单号生成第一份</div>';
        return;
    }
    const trs = rows.map(p => {
        // 工单标题可点击跳转 ONES 详情页（未同步的工单没有 uuid，纯文本展示）
        const ticketCell = p.ticket_uuid
            ? '<a href="' + ONES_TASK_URL + p.ticket_uuid + '" target="_blank" rel="noopener">'
                + '<strong>#' + (p.ticket_number == null ? '—' : p.ticket_number) + '</strong>　'
                + escapeHtml(p.ticket_name || '（工单未同步）') + '</a>'
            : '<strong>#' + (p.ticket_number == null ? '—' : p.ticket_number) + '</strong>　'
                + escapeHtml(p.ticket_name || '（工单未同步）');
        return '<tr>'
        + '<td>' + ticketCell + '</td>'
        + '<td>' + escapeHtml(p.customer_name || '-') + '</td>'
        + '<td title="' + escapeAttr(p.main_branches || '') + '">' + escapeHtml(p.main_branches || '-') + '</td>'
        + '<td title="' + escapeAttr(p.base_branch || '') + '">' + escapeHtml(p.base_branch || '-') + '</td>'
        + '<td>' + statusCell(p) + '</td>'
        + '<td>' + fmtTime(p.finished_at || p.created_at) + '</td>'
        + '<td><button class="icon-btn" onclick="openView(' + p.id + ')">查看</button></td>'
        + '</tr>';
    }).join('');
    box.innerHTML = '<table class="data-table"><thead><tr>'
        + '<th>工单</th><th>客户</th><th>主线分支</th><th>基准分支</th><th>状态</th><th>时间</th><th></th>'
        + '</tr></thead><tbody>' + trs + '</tbody></table>';
}

// ---------- 查看与导出 ----------

async function openView(id) {
    const r = await api('/api/tickets/prepair/' + id);
    const p = r.prepair;
    if (!p) { toast('预修复单不存在'); return; }
    currentPrepair = p;
    el('view-title').textContent = '预修复单 · 工单 #' + (p.ticket_number == null ? '—' : p.ticket_number)
        + (p.compare_mode === 'paste' ? '（粘贴模式）' : '');
    el('view-body').innerHTML = p.content_md
        ? renderMd(p.content_md)
        : '<div class="page-hint">还没有内容：状态 ' + (STATUS_LABEL[p.status] || p.status)
            + (p.error ? '，失败原因：' + escapeHtml(p.error) : '') + '</div>';
    el('view-mask').style.display = 'flex';
}

function exportMd() {
    if (!currentPrepair || !currentPrepair.content_md) { toast('没有可导出的内容'); return; }
    const blob = new Blob([currentPrepair.content_md], { type: 'text/markdown;charset=utf-8' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = '预修复单-#' + (currentPrepair.ticket_number == null ? currentPrepair.id : currentPrepair.ticket_number) + '.md';
    a.click();
    URL.revokeObjectURL(a.href);
}

// ---------- 初始化 ----------

el('g-lookup').addEventListener('click', () => lookupTicketByNumber().catch(e => toast(e.message)));
el('g-number').addEventListener('change', () => lookupTicketByNumber().catch(e => toast(e.message)));
el('g-start').addEventListener('click', () => startGenerate().catch(e => alert('触发失败：' + e.message)));
el('view-close').addEventListener('click', () => { el('view-mask').style.display = 'none'; });
el('view-export').addEventListener('click', exportMd);
el('view-mask').addEventListener('click', e => {
    if (e.target === el('view-mask')) el('view-mask').style.display = 'none';
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    api('/api/tickets/prepair/gitlab-status')
        .then(r => { gitlabConfigured = !!r.configured; el('g-paste-wrap').style.display = 'block'; })
        .catch(() => { el('g-paste-wrap').style.display = 'block'; });
    loadList();

    // 从看板下钻等入口带 ?number= 进入时预填并自动查找
    const urlNumber = new URLSearchParams(location.search).get('number');
    if (urlNumber && /^\d+$/.test(urlNumber)) {
        el('g-number').value = urlNumber;
        lookupTicketByNumber().catch(() => {});
    }
})();
