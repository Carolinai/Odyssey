// 智能支持页（spec-smart-support-m1 Task 13 + m2 Task 6）：
// 左侧会话列表（新建/切换/删除 + 状态徽标）与待认领折叠区（认领协作），
// 右侧会话头部工具条（状态/认领提示/关联工单/转研发/标记解决/草稿/回填）+ 对话区
// （流式回答 + 「分析过程」折叠块 + 三档标注 + 反问卡片）。
// 提问走 POST ask 拿 askId，再订阅 SSE 事件流（status=工具轮次、content=答案增量、
// question/question_answered=反问卡、done/error=收口）；已收 seq 存 sessionStorage，
// 页面刷新后自动接回未完成的流（askId 名单已随 m2 按 askId 精确关联移除）。
// XSS 防线：用户内容一律 textContent，助手回答/草稿/知识正文经 renderMd（内部先转义 HTML）。

const listEl = document.getElementById('support-session-list');
const msgsEl = document.getElementById('support-messages');
const inputEl = document.getElementById('support-input');
const sendBtn = document.getElementById('support-send');
const attachBtn = document.getElementById('support-attach');
const fileInput = document.getElementById('support-file');
const chipsEl = document.getElementById('support-chips');

// M2 新增元素：待认领区 / 会话头部工具条 / 草稿弹层
const claimToggleEl = document.getElementById('support-claim-toggle');
const claimCountEl = document.getElementById('support-claim-count');
const claimListEl = document.getElementById('support-claim-list');
const headEl = document.getElementById('support-head');
const headTitleEl = document.getElementById('support-head-title');
const headStatusEl = document.getElementById('support-head-status');
const headClaimedEl = document.getElementById('support-head-claimed');
const headLinkedEl = document.getElementById('support-head-linked');
const escalateBtn = document.getElementById('support-escalate');
const resolveBtn = document.getElementById('support-resolve');
const draftBtn = document.getElementById('support-draft');
const ticketNoEl = document.getElementById('support-ticket-no');
const linkTicketBtn = document.getElementById('support-link-ticket');
const draftMask = document.getElementById('draft-mask');
const draftBody = document.getElementById('draft-body');
const draftCopyBtn = document.getElementById('draft-copy');
const draftCloseBtn = document.getElementById('draft-close');

const PENDING_KEY = 'odyssey.support.pending';   // {askId, sessionId, since}，刷新后接回流用

/** 图片扩展名（与后端 ImageController 实际接收的五类对齐）：走 /api/images 上传 */
const IMAGE_EXTS = ['jpg', 'jpeg', 'png', 'webp', 'gif'];

/** 会话状态 → 中文徽标文案（与后端状态机 open/escalated/claimed/resolved 对应） */
const STATUS_LABELS = { open: '进行中', escalated: '待认领', claimed: '处理中', resolved: '已解决' };

let sessions = [];        // 会话列表缓存
let currentId = null;     // 当前会话 id
let streaming = false;    // 是否有进行中的回答流（期间禁止再次提问/上传）
let uploading = false;    // 附件上传中（期间禁止发送）
let pendingFiles = [];    // 待发送附件：{img:true,name,url} 或 {img:false,name,uuid,kind}
let es = null;            // 当前 EventSource
let doneSeen = false;     // 当前流是否已收到 done/error（收到后 onerror 不再重连）
let reconnectFails = 0;   // 连续重连失败次数（超过上限停止）
let reconnectTimer = null;
let curAsk = null;        // 进行中的提问状态：{askId, sessionId, since, round, acc, traceLines, bubble, contentEl, traceBody, qaCard}

// M2 新增状态
let currentUser = null;       // 当前登录账号（/api/auth/me），用于待认领池识别自己的会话
let claimSessions = [];       // 待认领池缓存
let claimOpen = false;        // 待认领折叠区是否展开（用户手动收起后尊重其选择）
let claimTouched = false;     // 用户是否手动操作过折叠区（之前有单时自动展开一次）
let curLinkedTicket = null;   // 当前会话关联的工单快照 {number,name,status_name,customer_name}
let curDraft = '';            // 最近一次生成的工单草稿原文（复制用）
let resolving = false;        // 标记解决请求进行中（同步调 AI 提炼，防重复点击）

// ---------- sessionStorage：未完成流接回 ----------

function savePending(state) {
    try { sessionStorage.setItem(PENDING_KEY, JSON.stringify(state)); } catch (e) { /* 忽略 */ }
}
function loadPending() {
    try {
        const p = JSON.parse(sessionStorage.getItem(PENDING_KEY));
        return (p && p.askId && p.sessionId) ? p : null;
    } catch (e) { return null; }
}
function clearPending() {
    try { sessionStorage.removeItem(PENDING_KEY); } catch (e) { /* 忽略 */ }
}

// ---------- 左栏：会话列表 ----------

async function loadSessions() {
    const data = await api('/api/support/sessions');
    sessions = data.sessions || [];
    renderSessions();
}

function renderSessions() {
    listEl.innerHTML = '';
    if (sessions.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'support-empty-side';
        tip.textContent = '暂无会话，点击上方新建';
        listEl.appendChild(tip);
        return;
    }
    // 未完成直播所在会话（pending 记录）：切走后列表里也标「分析中…」，用户知道哪个在跑
    const livePending = loadPending();
    sessions.forEach(s => {
        const item = document.createElement('div');
        item.className = 'support-session-item' + (s.id === currentId ? ' active' : '');
        const title = document.createElement('span');
        title.className = 'support-session-title';
        title.textContent = s.title || '（未命名会话）';
        title.title = s.title || '';
        item.appendChild(title);
        if (livePending && livePending.sessionId === s.id) {
            const live = document.createElement('span');
            live.className = 'support-live-mark';
            live.textContent = '分析中…';
            item.appendChild(live);
        }
        // 状态徽标：open 灰 / escalated 橙 / claimed 蓝 / resolved 绿
        const badge = document.createElement('span');
        badge.className = 'support-status-badge support-status-' + (s.status || 'open');
        badge.textContent = STATUS_LABELS[s.status] || s.status || '';
        item.appendChild(badge);
        // 删除按钮仅会话创建人可见（终审 M-3）：认领人删除必 404，不渲染按钮
        if (s.created_by === currentUser) {
            const del = document.createElement('button');
            del.type = 'button';
            del.className = 'support-session-del';
            del.textContent = '×';
            del.title = '删除会话';
            del.addEventListener('click', async e => {
                e.stopPropagation();
                if (!confirm('删除会话「' + (s.title || '未命名') + '」及其全部消息与附件？')) return;
                del.disabled = true;
                try {
                    // 删的是正在流式输出的会话：先断流清理，避免悬挂的 EventSource
                    if (streaming && curAsk && curAsk.sessionId === s.id) cleanupStream();
                    await api('/api/support/sessions/' + s.id, { method: 'DELETE' });
                    if (currentId === s.id) { currentId = null; showWelcome(); }
                    await loadSessions();
                } finally {
                    del.disabled = false;
                }
            });
            item.appendChild(del);
        }
        item.addEventListener('click', () => switchSession(s.id));
        listEl.appendChild(item);
    });
}

async function newSession() {
    const data = await api('/api/support/sessions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({})
    });
    currentId = data.id;
    curLinkedTicket = null;
    showWelcome();
    await loadSessions();
    renderHeader();
}

async function switchSession(id) {
    if (currentId === id) return;
    // 正在流式输出的回答属于旧会话：切走即断开本地订阅（回答服务端仍会完成）；
    // 保留 pending，切回该会话时接回直播（页内切换不触发 init 的真导航接回）
    if (streaming) cleanupStream(true);
    currentId = id;
    curLinkedTicket = null; // 关联工单快照随后由 loadMessages 按新会话刷新
    renderSessions();
    renderHeader();
    await loadMessages(id);
    // 切到的会话正是未完成直播所在：重建直播画面并全量回放接回
    const pending = loadPending();
    if (pending && pending.sessionId === id) resumeStream(pending);
}

// ---------- 待认领池（M2）：转研发的会话在此列出，任何登录用户可认领 ----------

async function loadClaimPool() {
    try {
        const data = await api('/api/support/claim-pool');
        claimSessions = data.sessions || [];
    } catch (e) {
        return; // 轮询失败保留上次列表，不打断页面
    }
    // 同步导航红点（common.js 的 30s 轮询在别的页面兜底，本页认领/转研发后立即校正）
    if (typeof setMenuBadge === 'function') setMenuBadge('support', claimSessions.length);
    claimCountEl.textContent = claimSessions.length;
    claimCountEl.classList.toggle('zero', claimSessions.length === 0);
    renderClaimPool();
    // 首次发现有待领会话且用户未手动操作过折叠区时，自动展开一次
    if (!claimTouched && claimSessions.length > 0) claimOpen = true;
    claimListEl.style.display = claimOpen && claimSessions.length > 0 ? 'flex' : 'none';
}

function renderClaimPool() {
    claimListEl.innerHTML = '';
    if (claimSessions.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'support-empty-side';
        tip.textContent = '暂无待认领会话';
        claimListEl.appendChild(tip);
        return;
    }
    claimSessions.forEach(s => {
        const row = document.createElement('div');
        row.className = 'support-claim-item';
        const title = document.createElement('span');
        title.className = 'support-claim-title';
        title.textContent = s.title || '（未命名会话）';
        title.title = '会话 #' + s.id + '：' + (s.title || '');
        row.appendChild(title);
        if (s.created_by === currentUser) {
            // 自己转研发的会话不能自己认领（后端 400），只给提示
            const mine = document.createElement('span');
            mine.className = 'support-claim-mine';
            mine.textContent = '我的会话';
            row.appendChild(mine);
        } else {
            const btn = document.createElement('button');
            btn.type = 'button';
            btn.className = 'support-claim-btn';
            btn.textContent = '认领';
            btn.addEventListener('click', async () => {
                btn.disabled = true;
                try {
                    await api('/api/support/sessions/' + s.id + '/claim', { method: 'POST' });
                    toast('认领成功，已打开会话');
                    currentId = s.id;
                    curLinkedTicket = null;
                    await loadSessions(); // 认领后会话进入本人列表（内部已 renderSessions）
                    renderHeader();
                    await loadMessages(s.id);
                    loadClaimPool();
                } catch (e) {
                    if (e.status === 409) {
                        alert('该会话已被他人认领，列表即将刷新');
                        loadClaimPool();
                    } else {
                        alert('认领失败：' + e.message);
                        btn.disabled = false;
                    }
                }
            });
            row.appendChild(btn);
        }
        claimListEl.appendChild(row);
    });
}

claimToggleEl.addEventListener('click', () => {
    claimTouched = true;
    claimOpen = !claimOpen;
    claimToggleEl.classList.toggle('open', claimOpen);
    claimListEl.style.display = claimOpen && claimSessions.length > 0 ? 'flex' : 'none';
});

// ---------- 会话头部工具条（M2）：状态徽标 / 认领提示 / 关联工单 / 操作按钮 ----------

/**
 * 按当前会话（sessions 缓存行含 status/created_by/claimed_by）渲染头部。
 * 找不到会话行（刚新建、列表未返回等）时隐藏整个工具条。
 */
function renderHeader() {
    const s = sessions.find(x => x.id === currentId);
    if (!s) { headEl.style.display = 'none'; return; }
    headEl.style.display = 'flex';
    headTitleEl.textContent = s.title || '（未命名会话）';
    headTitleEl.title = s.title || '';
    headStatusEl.textContent = STATUS_LABELS[s.status] || s.status || '';
    headStatusEl.className = 'support-status-badge support-status-' + (s.status || 'open');
    // 认领提示：创建人看到「已由 xx 认领」，认领人看到自己已认领
    if (s.status === 'claimed' && s.claimed_by) {
        headClaimedEl.textContent = s.claimed_by === currentUser
            ? '我已认领，可与创建人协作续聊'
            : '已由 ' + s.claimed_by + ' 认领';
    } else if (s.status === 'escalated' && s.created_by === currentUser) {
        headClaimedEl.textContent = '已转研发，等待认领';
    } else {
        headClaimedEl.textContent = '';
    }
    // 关联工单徽标：#号 + 状态名，悬停看工单名与客户
    if (curLinkedTicket) {
        headLinkedEl.textContent = '#' + curLinkedTicket.number + ' ' + (curLinkedTicket.status_name || '');
        headLinkedEl.title = (curLinkedTicket.name || '')
            + (curLinkedTicket.customer_name ? '（客户：' + curLinkedTicket.customer_name + '）' : '');
        headLinkedEl.style.display = '';
    } else {
        headLinkedEl.style.display = 'none';
    }
    // 按钮可见性：转研发仅 open 态（列表内 open 会话必为本人创建）；
    // 标记解决在非终态均可（创建人或认领人）；草稿/回填对参与者始终可用
    escalateBtn.style.display = s.status === 'open' ? '' : 'none';
    resolveBtn.style.display = s.status !== 'resolved' ? '' : 'none';
}

// ---------- 右栏：消息渲染 ----------

function showWelcome() {
    msgsEl.className = 'support-messages support-empty';
    msgsEl.innerHTML = '<div><h2>智能支持</h2><p>'
        + '向支持助手描述问题（可附日志、截图、归档包等附件），助手会自动检索客户环境、工单、'
        + '经验库与代码仓库逐步排查，并给出结论与建议。<br>'
        + '分析过程可在「分析过程」折叠块中展开查看；AI 回答可能不准确，请结合实际情况判断。</p></div>';
}

async function loadMessages(id) {
    const data = await api('/api/support/sessions/' + id + '/messages');
    const messages = data.messages || [];
    msgsEl.className = 'support-messages';
    msgsEl.innerHTML = '';
    messages.forEach(m => {
        if (m.role === 'assistant') {
            // m2 起 assistant 消息直接携带 askId（按 ask 精确关联，替代 M1 按序映射）
            appendAssistantBubble(m, m.askId || null);
        } else {
            appendUserBubble(m);
        }
    });
    // 会话级关联工单快照（M2 Task 4）：未关联或工单已删为 null
    if (id === currentId) {
        curLinkedTicket = data.linkedTicket || null;
        renderHeader();
    }
    scrollToBottom();
    if (messages.length === 0) showWelcome();
    return messages;
}

/** 用户消息：文本经 textContent（pre-wrap），附件名渲染为只读芯片 */
function appendUserBubble(m) {
    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-user';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    roleEl.textContent = '我';
    bubble.appendChild(roleEl);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.textContent = m.content_md || '';
    bubble.appendChild(contentEl);
    appendAttachmentChips(bubble, m.attachments || []);
    msgsEl.appendChild(bubble);
}

/** 消息附带的附件元数据 → 只读文件名芯片（图片附件 M1 不落 attachments，此处多为文件名） */
function appendAttachmentChips(bubble, attachments) {
    if (!attachments.length) return;
    const box = document.createElement('div');
    box.className = 'support-msg-atts';
    attachments.forEach(a => {
        const chip = document.createElement('span');
        chip.className = 'support-msg-att';
        chip.textContent = '📎 ' + (a.name || '附件');
        box.appendChild(chip);
    });
    bubble.appendChild(box);
}

/** 助手消息：renderMd 渲染 + 三档标注（有 askId 才可点，无 askId 只回显标注结果） */
function appendAssistantBubble(m, askId) {
    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-assistant';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    roleEl.textContent = '支持助手';
    bubble.appendChild(roleEl);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.innerHTML = renderMd(m.content_md || '');
    bubble.appendChild(contentEl);
    bubble.appendChild(buildMarkRow(askId, m.mark || null));
    msgsEl.appendChild(bubble);
    return bubble;
}

/**
 * 三档标注行：已解决 / 未解决 / 不算问题 → POST /api/support/asks/{askId}/mark。
 * m2 起 mark 归属为「会话参与人」（创建人或认领人，后端 canParticipate），
 * assistant 消息携带的 askId 直接渲染按钮；无 askId 的旧消息只回显已有标注。
 * 防重复提交：请求进行中整行禁用（data-busy），完成后按当前档高亮。
 */
function buildMarkRow(askId, mark) {
    const row = document.createElement('div');
    row.className = 'support-mark-row';
    if (!askId) {
        if (mark) {
            const staticEl = document.createElement('span');
            staticEl.className = 'support-mark-static';
            staticEl.textContent = '标注：' + MARK_LABELS[mark];
            row.appendChild(staticEl);
        }
        return row;
    }
    const label = document.createElement('span');
    label.className = 'support-mark-label';
    label.textContent = '这条回答：';
    row.appendChild(label);
    MARK_KEYS.forEach(key => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'support-mark-btn support-mark-' + key
            + (mark === key ? ' mark-active' : '');
        btn.textContent = MARK_LABELS[key];
        btn.addEventListener('click', async () => {
            if (row.dataset.busy === '1') return; // 防重复提交
            row.dataset.busy = '1';
            row.querySelectorAll('button').forEach(b => { b.disabled = true; });
            try {
                await api('/api/support/asks/' + askId + '/mark', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ mark: key })
                });
                // 本地回显：清掉旧档高亮，点亮当前档
                row.querySelectorAll('.support-mark-btn').forEach(b => b.classList.remove('mark-active'));
                btn.classList.add('mark-active');
                toast('已标注：' + MARK_LABELS[key]);
            } catch (e) {
                toast('标注失败：' + e.message);
            } finally {
                row.dataset.busy = '0';
                row.querySelectorAll('button').forEach(b => { b.disabled = false; });
            }
        });
        row.appendChild(btn);
    });
    return row;
}

const MARK_KEYS = ['resolved', 'unresolved', 'not_issue'];
const MARK_LABELS = { resolved: '已解决', unresolved: '未解决', not_issue: '不算问题' };

/** 「分析过程」折叠块：lines 为「第N轮 工具(参数摘要)」文本数组（流式时实时追加） */
function buildTraceBlock(lines) {
    const details = document.createElement('details');
    details.className = 'support-trace';
    details.open = true; // 流式进行中默认展开，收口后可手动折叠
    const summary = document.createElement('summary');
    summary.textContent = '分析过程';
    details.appendChild(summary);
    const body = document.createElement('div');
    body.className = 'support-trace-body';
    (lines || []).forEach(t => {
        const line = document.createElement('div');
        line.textContent = t;
        body.appendChild(line);
    });
    details.appendChild(body);
    return details;
}

function scrollToBottom() {
    msgsEl.scrollTop = msgsEl.scrollHeight;
}

// ---------- 附件：图片走 /api/images，其余走会话附件端点 ----------

function isImageFile(name) {
    const dot = name.lastIndexOf('.');
    const ext = dot >= 0 ? name.substring(dot + 1).toLowerCase() : '';
    return IMAGE_EXTS.includes(ext);
}

attachBtn.addEventListener('click', () => {
    if (streaming) { toast('回答生成中，暂不能上传附件'); return; }
    fileInput.click();
});

fileInput.addEventListener('change', async () => {
    const files = Array.from(fileInput.files || []);
    fileInput.value = ''; // 先复位，允许下次重复选择同一文件
    if (files.length === 0 || uploading) return;
    uploading = true;
    attachBtn.disabled = true;
    sendBtn.disabled = true;
    try {
        for (const f of files) {
            if (isImageFile(f.name)) {
                if (f.size > 10 * 1024 * 1024) { alert('「' + f.name + '」超过 10MB，已跳过'); continue; }
                const fd = new FormData();
                fd.append('file', f);
                const r = await api('/api/images', { method: 'POST', body: fd });
                pendingFiles.push({ img: true, name: r.name, url: r.url });
            } else {
                if (f.size > 100 * 1024 * 1024) { alert('「' + f.name + '」超过 100MB，已跳过'); continue; }
                if (!currentId) await newSession(); // 会话附件端点需要会话归属
                const fd = new FormData();
                fd.append('file', f);
                const r = await api('/api/support/sessions/' + currentId + '/attachments', { method: 'POST', body: fd });
                pendingFiles.push({ img: false, name: r.name, uuid: r.uuid, kind: r.kind });
            }
            renderChips();
        }
        toast('附件已上传，随下一条提问发送');
    } catch (e) {
        alert('上传失败：' + e.message);
    } finally {
        uploading = false;
        attachBtn.disabled = false;
        sendBtn.disabled = false;
    }
});

/** 待发送附件芯片：图片为可点击放大的缩略图，其他为文件名芯片；均可移除 */
function renderChips() {
    chipsEl.innerHTML = '';
    chipsEl.style.display = pendingFiles.length ? 'flex' : 'none';
    pendingFiles.forEach((f, i) => {
        if (f.img) {
            const thumb = document.createElement('div');
            thumb.className = 'support-thumb';
            const img = document.createElement('img');
            img.src = f.url;
            img.alt = f.name;
            img.title = f.name + '（点击放大）';
            img.addEventListener('click', () => openLightbox(f.url));
            thumb.appendChild(img);
            thumb.appendChild(chipDelBtn(i, f.name));
            chipsEl.appendChild(thumb);
        } else {
            const chip = document.createElement('span');
            chip.className = 'support-chip';
            chip.title = f.name + '（' + (f.kind || 'file') + '）';
            const name = document.createElement('span');
            name.className = 'support-chip-name';
            name.textContent = '📎 ' + f.name;
            chip.appendChild(name);
            chip.appendChild(chipDelBtn(i, f.name));
            chipsEl.appendChild(chip);
        }
    });
}

function chipDelBtn(index, name) {
    const del = document.createElement('button');
    del.type = 'button';
    del.className = 'support-chip-del';
    del.textContent = '×';
    del.title = '移除 ' + name;
    del.addEventListener('click', () => {
        pendingFiles.splice(index, 1);
        renderChips();
    });
    return del;
}

function clearPendingFiles() {
    pendingFiles = [];
    renderChips();
}

/** 点击缩略图放大：全屏半透明遮罩 + 居中大图，点击任意处关闭（同 env.js 的 lightbox） */
function openLightbox(src) {
    let box = document.getElementById('support-lightbox');
    if (!box) {
        box = document.createElement('div');
        box.id = 'support-lightbox';
        box.className = 'image-lightbox';
        box.addEventListener('click', () => { box.style.display = 'none'; });
        document.body.appendChild(box);
    }
    box.innerHTML = '';
    const img = document.createElement('img');
    img.src = src;
    box.appendChild(img);
    box.style.display = 'flex';
}

// ---------- 提问与 SSE 流 ----------

async function send() {
    const question = inputEl.value.trim();
    if (!question || streaming || uploading) return;
    if (!currentId) await newSession();

    streaming = true;
    sendBtn.disabled = true;
    attachBtn.disabled = true;

    // 图片走 /api/images 上传，提问时以 imageNames（上传返回的 name）传给后端转 AI；
    // 其他附件照旧 attachmentIds。名单发送时从 pendingFiles 现取，芯片已移除的图片不会带上
    const imageNames = pendingFiles.filter(f => f.img).map(f => f.name);
    const attachmentIds = pendingFiles.filter(f => !f.img).map(f => f.uuid);

    // 先本地渲染用户气泡与临时助手气泡
    msgsEl.className = 'support-messages';
    appendUserBubble({ content_md: question, attachments: pendingFiles.filter(f => !f.img) });
    const keptFiles = pendingFiles.slice();
    clearPendingFiles();
    inputEl.value = '';

    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-assistant';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    roleEl.textContent = '支持助手';
    bubble.appendChild(roleEl);
    const traceBlock = buildTraceBlock([]);
    bubble.appendChild(traceBlock);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.textContent = '正在分析…';
    bubble.appendChild(contentEl);
    msgsEl.appendChild(bubble);
    scrollToBottom();

    curAsk = {
        askId: null, sessionId: currentId, since: 0, round: 0, acc: '',
        traceLines: [], bubble: bubble, contentEl: contentEl,
        traceBlock: traceBlock, traceBody: traceBlock.querySelector('.support-trace-body')
    };

    let data;
    try {
        data = await api('/api/support/sessions/' + currentId + '/ask', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ question: question, attachmentIds: attachmentIds, imageNames: imageNames })
        });
    } catch (e) {
        restoreOnFailure(e.message, question, keptFiles);
        return;
    }
    if (!data.asked) {
        // need_ai_config / 空提问等：后端未落库，本地气泡一并撤掉并还原输入
        restoreOnFailure(data.message || '提问失败', question, keptFiles);
        return;
    }
    curAsk.askId = data.askId;
    savePending({ askId: data.askId, sessionId: currentId, since: 0 });
    connectEvents(data.askId, 0);
}

/** 提问失败（未开始流式）的现场还原：撤掉本地气泡、恢复输入与附件芯片 */
function restoreOnFailure(message, question, files) {
    if (curAsk && curAsk.bubble) curAsk.bubble.remove();
    // 本地用户气泡 = 最后一条非助手气泡
    const bubbles = msgsEl.querySelectorAll('.support-bubble-user');
    if (bubbles.length) bubbles[bubbles.length - 1].remove();
    inputEl.value = question;
    pendingFiles = files;
    renderChips();
    curAsk = null;
    streaming = false;
    sendBtn.disabled = false;
    attachBtn.disabled = false;
    appendNotice('提问失败：' + message);
    scrollToBottom();
}

/** 灰色提示条（不进消息流持久化） */
function appendNotice(text) {
    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-assistant';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    roleEl.textContent = '提示';
    bubble.appendChild(roleEl);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.innerHTML = renderMd('**' + text + '**');
    bubble.appendChild(contentEl);
    msgsEl.appendChild(bubble);
}

/** 订阅某次提问的事件流；断线时用最新 since 重建 EventSource（避免固定 since=0 重复回放） */
function connectEvents(askId, since) {
    doneSeen = false;
    es = new EventSource('/api/support/asks/' + askId + '/events?since=' + since);
    es.onmessage = ev => {
        let event;
        try { event = JSON.parse(ev.data); } catch (e) { return; }
        reconnectFails = 0;
        // since 只前进不回退，重连时用它构造新 URL，保证不重放已收事件
        if (typeof event.seq === 'number' && curAsk) {
            curAsk.since = Math.max(curAsk.since, event.seq);
            savePending({ askId: askId, sessionId: curAsk.sessionId, since: curAsk.since });
        }
        if (event.type === 'status') {
            addTraceLine(event.data);
        } else if (event.type === 'question') {
            // 反问卡片（M2 Task 5）：AI ask_user_question 挂起等待作答
            appendQuestionCard(String(event.data || ''));
        } else if (event.type === 'question_answered') {
            // 用户（或另一端）已作答：收起输入框、保留问答对
            markQuestionAnswered(String(event.data || ''));
        } else if (event.type === 'content') {
            if (!curAsk) return;
            curAsk.acc += String(event.data || '');
            curAsk.contentEl.innerHTML = renderMd(curAsk.acc); // renderMd 内部先转义，防注入
            scrollToBottom();
        } else if (event.type === 'done') {
            doneSeen = true;
            es.close();
            finishStream(askId, event.data && event.data.ok === true);
        } else if (event.type === 'error') {
            doneSeen = true;
            es.close();
            showStreamError('回答失败：' + String(event.data || '未知错误'));
        }
    };
    es.onerror = () => {
        if (doneSeen || !curAsk || curAsk.askId !== askId) return;
        // 统一主动 close 后按最新 since 重建：浏览器自动重连同 URL 会带着旧 since 重复回放
        es.close();
        if (++reconnectFails > 20) {
            showStreamError('连接中断且多次重连失败，请稍后刷新页面查看结果');
            return;
        }
        appendReconnectHint();
        reconnectTimer = setTimeout(() => connectEvents(askId, curAsk ? curAsk.since : since), 1500);
    };
}

/** 断线提示：在临时气泡下方给一行灰色说明（重复提示只保留一条） */
function appendReconnectHint() {
    if (!curAsk) return;
    let hint = curAsk.bubble.querySelector('.support-reconnect-hint');
    if (!hint) {
        hint = document.createElement('div');
        hint.className = 'support-reconnect-hint support-mark-static';
        hint.style.marginTop = '4px';
        curAsk.bubble.appendChild(hint);
    }
    hint.textContent = '连接中断，正在重连…';
}

function addTraceLine(data) {
    if (!curAsk) return;
    curAsk.round++;
    const d = data || {};
    let args = '';
    try { args = JSON.stringify(d.input || {}); } catch (e) { args = ''; }
    if (args.length > 80) args = args.substring(0, 80) + '…';
    const line = '第' + curAsk.round + '轮 ' + (d.tool || '?') + '(' + args + ')';
    curAsk.traceLines.push(line);
    const el = document.createElement('div');
    el.textContent = line;
    curAsk.traceBody.appendChild(el);
    curAsk.traceBody.scrollTop = curAsk.traceBody.scrollHeight;
    scrollToBottom();
}

/**
 * 反问卡片（M2 Task 5）：SSE question 事件 → 消息流中渲染问题卡（问题文本 + 输入框 + 提交）。
 * 提交走 POST /api/support/asks/{askId}/answer（400=反问已超时/已结束）；
 * 作答成功或收到 question_answered 事件后收起输入框、显示「已回答」回执。
 * 卡片挂在消息流上而非临时回答气泡上，断线重连/收口刷新均不破坏其作答状态。
 */
function appendQuestionCard(text) {
    if (!curAsk) return;
    if (curAsk.qaCard) return; // 重连回放等场景只保留一张卡
    const card = document.createElement('div');
    card.className = 'support-question-card';
    const tag = document.createElement('div');
    tag.className = 'support-question-tag';
    tag.textContent = '助手需要补充信息';
    card.appendChild(tag);
    const q = document.createElement('div');
    q.className = 'support-question-text';
    q.textContent = text; // textContent 防注入
    card.appendChild(q);
    const row = document.createElement('div');
    row.className = 'support-question-row';
    const input = document.createElement('input');
    input.type = 'text';
    input.placeholder = '输入回答后提交，AI 将据此继续排查';
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'btn btn-primary';
    btn.textContent = '提交回答';
    row.appendChild(input);
    row.appendChild(btn);
    card.appendChild(row);
    const done = document.createElement('div');
    done.className = 'support-question-done';
    done.style.display = 'none';
    card.appendChild(done);
    msgsEl.appendChild(card);
    curAsk.qaCard = { card: card, row: row, input: input, btn: btn, done: done };
    scrollToBottom();

    const submit = async () => {
        const answer = input.value.trim();
        if (!answer || btn.disabled) return;
        btn.disabled = true;
        input.disabled = true;
        try {
            await api('/api/support/asks/' + curAsk.askId + '/answer', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ answer: answer })
            });
            markQuestionAnswered(answer);
            toast('已回答，AI 正在继续排查');
        } catch (e) {
            // 400 = 当前没有等待中的反问（已超时/已被另一端作答）：收起输入框并说明
            done.style.display = 'block';
            done.textContent = '反问已结束（' + e.message + '），无需再作答';
        }
    };
    btn.addEventListener('click', submit);
    input.addEventListener('keydown', e => {
        if (e.key === 'Enter') { e.preventDefault(); submit(); }
    });
}

/**
 * 反问已作答：收起输入框，显示「已回答」回执（幂等，事件与本地提交都可能触发）。
 * 收起后清掉 qaCard 引用：一次提问中模型可多次反问（AskUserTool 可重复调用），
 * 下一个 question 事件需能渲染新卡，不能被上一张已答的卡挡住。
 */
function markQuestionAnswered(answerText) {
    const qa = curAsk && curAsk.qaCard;
    if (!qa) return;
    curAsk.qaCard = null; // 先摘引用：允许同流内的下一次反问建新卡
    qa.row.style.display = 'none';
    qa.done.style.display = 'block';
    qa.done.textContent = '已回答：' + (answerText || '');
}

/** 正常收口：清 pending → 刷新会话列表与消息（标注按钮回显）→ 把分析过程折叠块挂回最后一条回答 */
async function finishStream(askId, ok) {
    const traceLines = curAsk ? curAsk.traceLines : [];
    const sessionId = curAsk ? curAsk.sessionId : currentId;
    cleanupStream();
    try {
        await loadSessions();
        if (currentId === sessionId) {
            const messages = await loadMessages(sessionId);
            // 把本次提问的工具轮次折叠块挂到刚生成的最后一条 assistant 气泡上
            if (traceLines.length && messages.length) {
                const bubbles = msgsEl.querySelectorAll('.support-bubble-assistant');
                const last = bubbles[bubbles.length - 1];
                if (last) {
                    const roleEl = last.querySelector('.support-role');
                    last.insertBefore(buildTraceBlockClosed(traceLines), roleEl.nextSibling);
                }
            }
        }
    } catch (e) {
        appendNotice('刷新消息失败：' + e.message);
    }
    scrollToBottom();
}

/** 收口后的折叠块默认收起（数据已持久化，分析过程只是回看） */
function buildTraceBlockClosed(lines) {
    const block = buildTraceBlock(lines);
    block.open = false;
    return block;
}

/** 流式失败收口：拉一次消息与服务端状态对齐，错误文案补一条提示（重新拉取会清掉临时气泡） */
async function showStreamError(message) {
    const sessionId = curAsk ? curAsk.sessionId : currentId;
    cleanupStream();
    try { await loadMessages(sessionId); } catch (e) { /* 拉取失败保留现场 */ }
    appendNotice(message);
    scrollToBottom();
}

/**
 * 断流清理（切换/删除会话、正常/失败收口共用）：关 EventSource、清临时状态。
 * keepPending=true 时保留 sessionStorage pending——页内切换会话（非真导航）用：
 * 服务端流仍在跑，切回该会话时靠 pending 接回直播（init 的存在性检查只在真导航触发）；
 * 正常/失败收口与删除会话路径不传参，照旧清 pending。
 */
function cleanupStream(keepPending) {
    if (es) { es.close(); es = null; }
    if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
    if (!keepPending) clearPending();
    curAsk = null;
    streaming = false;
    doneSeen = true;
    sendBtn.disabled = false;
    attachBtn.disabled = false;
}

/**
 * 从 pending 接回直播（init 真导航与 switchSession 页内切换共用）：
 * 建临时直播气泡与 curAsk 状态，since=0 全量回放环形缓冲重建完整画面
 * （status 行 + content 增量 + 反问卡）；若该 ask 实际已完成，回放即刻收到
 * done，finishStream 正常收尾清理，无需特判。调用前需已 loadMessages。
 */
function resumeStream(pending) {
    msgsEl.className = 'support-messages';
    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-assistant';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    roleEl.textContent = '支持助手';
    bubble.appendChild(roleEl);
    const traceBlock = buildTraceBlock([]);
    bubble.appendChild(traceBlock);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.textContent = '正在接续上次的回答…';
    bubble.appendChild(contentEl);
    msgsEl.appendChild(bubble);
    scrollToBottom();
    curAsk = {
        // since 从 0 起：接回走全量回放（SseHub 每 askId 缓冲 1000 条/2 小时），
        // 重放 status 行与 content 增量重建完整直播画面——assistant 未落库前消息流里
        // 本来没有它，不会与已落库消息重复；流式中途断线重连（onerror）才用最新 since 续传
        askId: pending.askId, sessionId: pending.sessionId, since: 0,
        round: 0, acc: '', traceLines: [], bubble: bubble, contentEl: contentEl,
        traceBlock: traceBlock, traceBody: traceBlock.querySelector('.support-trace-body')
    };
    streaming = true;
    sendBtn.disabled = true;
    attachBtn.disabled = true;
    connectEvents(pending.askId, 0);
}

// ---------- 会话状态与草稿操作（M2） ----------

/** 转研发：仅 open 态会话出现此按钮（列表内 open 会话必为本人创建），confirm 后进待认领池 */
escalateBtn.addEventListener('click', async () => {
    if (!currentId) return;
    if (!(await appConfirm('确认将该会话转研发？转入后进入待认领池，其他同事可认领并协作续聊。'))) return;
    escalateBtn.disabled = true;
    try {
        await api('/api/support/sessions/' + currentId + '/escalate', { method: 'POST' });
        toast('已转研发，进入待认领池');
        await loadSessions();
        renderHeader();
        loadClaimPool();
    } catch (e) {
        alert('转研发失败：' + e.message);
    } finally {
        escalateBtn.disabled = false;
    }
});

/** 标记解决：同步调 AI 提炼知识（可能数秒），按钮 loading 态防重复点击 */
resolveBtn.addEventListener('click', async () => {
    if (!currentId || resolving) return;
    if (!(await appConfirm('确认标记该会话已解决？标记后将由 AI 自动提炼排查知识（可能需要数秒）。'))) return;
    resolving = true;
    resolveBtn.disabled = true;
    resolveBtn.textContent = '解决中…';
    try {
        const data = await api('/api/support/sessions/' + currentId + '/resolve', { method: 'POST' });
        await loadSessions();
        renderHeader();
        if (data.knowledgeId) {
            toast('已标记解决，并沉淀到排查知识库');
        } else if (data.knowledgeError) {
            // AI 提炼失败不阻断终态：提示手动编辑
            alert('已标记解决，但 AI 提炼失败：' + data.knowledgeError
                + '\n请到「排查知识」页手动编辑沉淀内容。');
        } else {
            toast('已标记解决');
        }
    } catch (e) {
        alert('标记解决失败：' + e.message);
    } finally {
        resolving = false;
        resolveBtn.disabled = false;
        resolveBtn.textContent = '标记解决';
    }
});

/** 生成工单草稿：纯拼装接口，返回 Markdown 弹层展示 */
draftBtn.addEventListener('click', async () => {
    if (!currentId) return;
    draftBtn.disabled = true;
    try {
        const data = await api('/api/support/sessions/' + currentId + '/draft', { method: 'POST' });
        curDraft = data.draft || '';
        draftBody.innerHTML = renderMd(curDraft); // renderMd 内部先转义，防注入
        draftMask.style.display = 'flex';
    } catch (e) {
        alert('生成草稿失败：' + e.message);
    } finally {
        draftBtn.disabled = false;
    }
});

draftCopyBtn.addEventListener('click', () => { if (curDraft) copyText(curDraft); });
draftCloseBtn.addEventListener('click', () => { draftMask.style.display = 'none'; });
draftMask.addEventListener('click', e => { if (e.target === draftMask) draftMask.style.display = 'none'; });

/** 回填关联工单号：后端校验存在（400=无效/不存在），成功后重拉消息刷新顶部关联徽标 */
linkTicketBtn.addEventListener('click', async () => {
    const raw = ticketNoEl.value.trim();
    if (!raw) { toast('请先输入工单号'); return; }
    if (!currentId) return;
    linkTicketBtn.disabled = true;
    try {
        await api('/api/support/sessions/' + currentId + '/link-ticket', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ ticketNumber: raw })
        });
        ticketNoEl.value = '';
        toast('已关联工单 #' + raw);
        await loadMessages(currentId); // linkedTicket 快照随 messages 返回，重拉刷新徽标
    } catch (e) {
        alert('回填失败：' + e.message);
    } finally {
        linkTicketBtn.disabled = false;
    }
});
ticketNoEl.addEventListener('keydown', e => {
    if (e.key === 'Enter') { e.preventDefault(); linkTicketBtn.click(); }
});

// ---------- 事件绑定与初始化 ----------

sendBtn.addEventListener('click', send);
inputEl.addEventListener('keydown', e => {
    // Enter 发送、Shift+Enter 换行
    if (e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        send();
    }
});
document.getElementById('support-new').addEventListener('click', async () => {
    // 新建会话切走正在流式的旧会话：保留 pending，切回时可接回直播
    if (streaming) cleanupStream(true);
    await newSession();
});

(async function init() {
    // 当前登录账号（待认领池里识别自己的会话用；失败不阻塞主流程）
    try {
        const me = await api('/api/auth/me');
        currentUser = me ? me.user : null;
    } catch (e) { /* 未登录：api() 已统一跳登录页 */ }
    try {
        await loadSessions();
    } catch (e) {
        appendNotice('加载会话失败：' + e.message);
        return;
    }
    renderHeader();
    // 待认领池：立即加载 + 30s 轮询（红点与折叠区列表同源）
    loadClaimPool();
    setInterval(loadClaimPool, 30000);
    // 断线接回：上次页面刷新/关闭时有未完成的提问，切到对应会话并重建直播画面
    const pending = loadPending();
    if (!pending) { inputEl.focus(); return; }
    if (!sessions.some(s => s.id === pending.sessionId)) {
        clearPending(); // 会话已被删除：丢弃接回状态
        inputEl.focus();
        return;
    }
    currentId = pending.sessionId;
    renderSessions();
    try {
        await loadMessages(currentId);
    } catch (e) { /* 消息拉取失败也继续接回流 */ }
    resumeStream(pending);
})();
