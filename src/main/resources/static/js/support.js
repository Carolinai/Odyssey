// 智能支持页（spec-smart-support-m1 Task 13）：左侧会话列表（新建/切换/删除），
// 右侧对话区（流式回答 + 「分析过程」折叠块 + 三档标注）。
// 提问走 POST ask 拿 askId，再订阅 SSE 事件流（status=工具轮次、content=答案增量、done/error=收口）；
// askId 与已收 seq 存 sessionStorage，页面刷新后自动接回未完成的流。
// XSS 防线：用户内容一律 textContent，助手回答经 renderMd（内部先转义 HTML）。

const listEl = document.getElementById('support-session-list');
const msgsEl = document.getElementById('support-messages');
const inputEl = document.getElementById('support-input');
const sendBtn = document.getElementById('support-send');
const attachBtn = document.getElementById('support-attach');
const fileInput = document.getElementById('support-file');
const chipsEl = document.getElementById('support-chips');

const ASKIDS_KEY = 'odyssey.support.askids';     // {sessionId: [askId...]}，与 assistant 消息按序对应
const PENDING_KEY = 'odyssey.support.pending';   // {askId, sessionId, since}，刷新后接回流用

/** 图片扩展名（与后端 ImageController 实际接收的五类对齐）：走 /api/images 上传 */
const IMAGE_EXTS = ['jpg', 'jpeg', 'png', 'webp', 'gif'];

let sessions = [];        // 会话列表缓存
let currentId = null;     // 当前会话 id
let streaming = false;    // 是否有进行中的回答流（期间禁止再次提问/上传）
let uploading = false;    // 附件上传中（期间禁止发送）
let pendingFiles = [];    // 待发送附件：{img:true,name,url} 或 {img:false,name,uuid,kind}
let es = null;            // 当前 EventSource
let doneSeen = false;     // 当前流是否已收到 done/error（收到后 onerror 不再重连）
let reconnectFails = 0;   // 连续重连失败次数（超过上限停止）
let reconnectTimer = null;
let curAsk = null;        // 进行中的提问状态：{askId, sessionId, since, round, acc, traceLines, bubble, contentEl, traceBody}

// ---------- sessionStorage：已知 askId 与未完成流 ----------

function loadAskIds(sessionId) {
    try {
        const map = JSON.parse(sessionStorage.getItem(ASKIDS_KEY)) || {};
        return Array.isArray(map[sessionId]) ? map[sessionId] : [];
    } catch (e) { return []; }
}

/** 记录 askId（与 assistant 消息按顺序对应，刷新后标注按钮仍可用）；仅 done.ok=true 时记，失败/空回答没有 assistant 消息 */
function rememberAskId(sessionId, askId) {
    try {
        const map = JSON.parse(sessionStorage.getItem(ASKIDS_KEY)) || {};
        const list = Array.isArray(map[sessionId]) ? map[sessionId] : [];
        if (!list.includes(askId)) list.push(askId);
        map[sessionId] = list.slice(-100); // 防无限膨胀
        sessionStorage.setItem(ASKIDS_KEY, JSON.stringify(map));
    } catch (e) { /* 存储失败不影响主流程 */ }
}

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
    sessions.forEach(s => {
        const item = document.createElement('div');
        item.className = 'support-session-item' + (s.id === currentId ? ' active' : '');
        const title = document.createElement('span');
        title.className = 'support-session-title';
        title.textContent = s.title || '（未命名会话）';
        title.title = s.title || '';
        item.appendChild(title);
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
    showWelcome();
    await loadSessions();
}

async function switchSession(id) {
    if (currentId === id) return;
    // 正在流式输出的回答属于旧会话：切走即断流（回答服务端仍会完成，之后重进会话可见）
    if (streaming) cleanupStream();
    currentId = id;
    renderSessions();
    await loadMessages(id);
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
    const askIds = loadAskIds(id); // 与 assistant 消息按顺序对应（后端 1 ask = 1 assistant 消息）
    let assistantIdx = 0;
    msgsEl.className = 'support-messages';
    msgsEl.innerHTML = '';
    messages.forEach(m => {
        if (m.role === 'assistant') {
            appendAssistantBubble(m, askIds[assistantIdx] || null);
            assistantIdx++;
        } else {
            appendUserBubble(m);
        }
    });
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
 * askId 未知（本次浏览器没问过这条）时：有标注只静态回显，无标注不渲染按钮。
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

/** 正常收口：清 pending → 刷新会话列表与消息（标注按钮回显）→ 把分析过程折叠块挂回最后一条回答 */
async function finishStream(askId, ok) {
    const traceLines = curAsk ? curAsk.traceLines : [];
    const sessionId = curAsk ? curAsk.sessionId : currentId;
    cleanupStream();
    // 仅成功收口（done.ok=true，后端落了 assistant 消息）才记 askId；
    // 失败/空回答没有 assistant 消息，记了会占用标注映射的位置导致其后标注整体错位
    if (ok) {
        rememberAskId(sessionId, askId);
    }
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

/** 断流清理（切换/删除会话、正常/失败收口共用）：关 EventSource、清 pending 与临时状态 */
function cleanupStream() {
    if (es) { es.close(); es = null; }
    if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
    clearPending();
    curAsk = null;
    streaming = false;
    doneSeen = true;
    sendBtn.disabled = false;
    attachBtn.disabled = false;
}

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
    if (streaming) cleanupStream();
    await newSession();
});

(async function init() {
    try {
        await loadSessions();
    } catch (e) {
        appendNotice('加载会话失败：' + e.message);
        return;
    }
    // 断线接回：上次页面刷新/关闭时有未完成的提问，切到对应会话并从已收最大 seq 继续订阅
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
        askId: pending.askId, sessionId: pending.sessionId, since: pending.since || 0,
        round: 0, acc: '', traceLines: [], bubble: bubble, contentEl: contentEl,
        traceBlock: traceBlock, traceBody: traceBlock.querySelector('.support-trace-body')
    };
    streaming = true;
    sendBtn.disabled = true;
    attachBtn.disabled = true;
    connectEvents(pending.askId, curAsk.since);
})();
