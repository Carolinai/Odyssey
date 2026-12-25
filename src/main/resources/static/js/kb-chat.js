// 知识库问答页（AI 知识库 B2 Task 14）：左侧会话列表 + 右侧消息流（SSE 流式）+ 引用预览 + 反馈。
// 后端接口（Task 13 已交付，全部 snake_case 响应，字段已与 KbChatController 逐一对照）：
//   POST /api/kb/chats                     {scope_folder_id}（"ALL"=全部知识库）→ {conversation_id, title}
//   GET  /api/kb/chats                     本人会话列表（Store 排序：置顶在前 + last_ask_at 倒序）
//   GET  /api/kb/chats/{id}/messages       消息列表 [{message_id, conversation_id, role, content,
//                                          citations, images, feedback, feedback_note, created_at}]
//   POST /api/kb/chats/{id}/ask            {question} → SSE 流（event: delta{text}/citations[数组]/done{}/error{message}）
//   POST /api/kb/messages/{id}/feedback    {feedback:"有用"|"无用"|null, note?}
//   GET  /api/kb/documents/{id}/file       原文件下载流（引用预览；attachment 头）
//   GET  /api/kb/folders                   文件夹列表 [{folder_id, name, parent_id, doc_count, ...}]
// citation 结构：{doc_id, file_name, locator, text_snippet, source_kind}
// 交互要点：提问用 fetch + ReadableStream 读 SSE（EventSource 不支持 POST）；
//   delta 追加渲染（真流式自带打字机效果）、citations 在当前 assistant 气泡下渲染引用列表、
//   done 结束后重拉消息列表补 message_id（反馈按钮挂在其上）；PDF 引用带 #page=N 原生定位。
// XSS 防线：全部 createElement + textContent，不拼 innerHTML。

const kbc = id => document.getElementById(id);

// ---------- 页面状态 ----------
let conversations = [];   // 会话列表缓存（GET /chats 原样数组）
let folders = [];         // 文件夹缓存（scope 名称展示 + 新建下拉）
let currentId = null;     // 当前会话 id；null = 未选中（空态）
let asking = false;       // 流式回答进行中：禁切换会话/新建/再发问，防流写入已分离的 DOM
let fbMessageId = null;   // 「无用」弹层当前反馈的消息 id

// ---------- 通用小工具 ----------

/** 会话标题（首轮提问后后端落「首条提问前 30 字符」；未提问显示占位） */
function kbcConvTitle(conv) {
    const t = conv && conv.title ? String(conv.title).trim() : '';
    return t || '新对话';
}

/** scope_folder_id → 展示名："ALL"=全部知识库，其余查文件夹名（已删除回退占位文案） */
function kbcScopeName(scopeId) {
    if (!scopeId) return '未知范围';
    if (scopeId === 'ALL') return '全部知识库';
    const folder = folders.find(f => f.folder_id === scopeId);
    return folder ? folder.name : '文件夹已删除';
}

/** locator → PDF 页码（「第3页」「page 3」；解析不出返回 null，不带 #page） */
function kbcParsePage(locator) {
    const text = String(locator || '');
    let m = text.match(/第\s*(\d+)\s*页/);
    if (m) return m[1];
    m = text.match(/page\s*(\d+)/i);
    return m ? m[1] : null;
}

/** 引用点击地址：PDF 带 #page=N（浏览器原生定位）；其它格式同 URL（attachment 头触发下载） */
function kbcCiteUrl(cite) {
    const url = '/api/kb/documents/' + encodeURIComponent(String(cite.doc_id || '')) + '/file';
    const isPdf = /\.pdf$/i.test(String(cite.file_name || ''));
    const page = isPdf ? kbcParsePage(cite.locator) : null;
    return page ? url + '#page=' + page : url;
}

/** 当前时间 yyyy-MM-dd HH:mm（流式期间 user 气泡即时展示用，与后端落库格式一致） */
function kbcNowText() {
    const p = n => String(n).padStart(2, '0');
    const d = new Date();
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate())
        + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
}

/** 消息流滚到底部（提问/每次 delta 追加后调用） */
function kbcScrollBottom() {
    const box = kbc('kbc-messages');
    box.scrollTop = box.scrollHeight;
}

// ---------- 会话列表 ----------

/** 拉取会话列表并重绘（保持当前选中不变） */
async function kbcLoadConversations() {
    conversations = await api('/api/kb/chats');
    if (currentId && !conversations.some(c => c.conversation_id === currentId)) {
        currentId = null; // 当前会话已被删除等场景：回空态
    }
    kbcRenderConvList();
}

/** 渲染左侧会话卡片（后端已排好序：置顶在前 + last_ask_at 倒序，前端原序展示） */
function kbcRenderConvList() {
    const box = kbc('kbc-conv-list');
    box.innerHTML = '';
    if (conversations.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'kbc-conv-empty';
        tip.textContent = '还没有对话，点上方「+ 新对话」开始';
        box.appendChild(tip);
        return;
    }
    conversations.forEach(conv => {
        const item = document.createElement('div');
        item.className = 'kbc-conv-item' + (conv.conversation_id === currentId ? ' active' : '');
        item.title = kbcConvTitle(conv);

        const titleRow = document.createElement('div');
        titleRow.className = 'kbc-conv-title-row';
        // 置顶标识（置顶 UI/上限是 B6，此处只展示后端排序结果）
        if (Number(conv.is_pinned) === 1) {
            const pin = document.createElement('span');
            pin.className = 'kbc-conv-pin';
            pin.textContent = '置顶';
            titleRow.appendChild(pin);
        }
        const title = document.createElement('span');
        title.className = 'kbc-conv-title';
        title.textContent = kbcConvTitle(conv);
        titleRow.appendChild(title);
        item.appendChild(titleRow);

        const meta = document.createElement('div');
        meta.className = 'kbc-conv-meta';
        meta.textContent = kbcScopeName(conv.scope_folder_id)
            + (conv.last_ask_at ? ' · ' + conv.last_ask_at : '');
        item.appendChild(meta);

        item.addEventListener('click', () => {
            if (asking) { toast('回答生成中，请稍候'); return; }
            if (conv.conversation_id !== currentId) kbcOpenConversation(conv.conversation_id);
        });
        box.appendChild(item);
    });
}

// ---------- 消息流渲染 ----------

/** 打开会话：更新头部范围/标题 + 拉消息列表渲染 */
async function kbcOpenConversation(id) {
    currentId = id;
    kbcRenderConvList();
    const conv = conversations.find(c => c.conversation_id === id) || null;
    kbc('kbc-title').textContent = conv ? kbcConvTitle(conv) : '知识库问答';
    kbc('kbc-scope').textContent = '【' + (conv ? kbcScopeName(conv.scope_folder_id) : '未知范围') + '】';
    kbc('kbc-input').disabled = false;
    kbc('kbc-input').placeholder = '输入问题，Enter 发送，Shift+Enter 换行';
    kbc('kbc-send').disabled = false;
    await kbcLoadMessages();
    kbc('kbc-input').focus();
}

/** 拉取并渲染当前会话消息历史（含 citations 与反馈状态） */
async function kbcLoadMessages() {
    const box = kbc('kbc-messages');
    box.innerHTML = '';
    if (!currentId) return;
    let messages = [];
    try {
        messages = await api('/api/kb/chats/' + encodeURIComponent(currentId) + '/messages');
    } catch (e) {
        kbcShowGuide('消息加载失败：' + e.message);
        return;
    }
    if (!Array.isArray(messages) || messages.length === 0) {
        kbcShowGuide('会话暂无消息，在下方输入框提出第一个问题');
        return;
    }
    messages.forEach(msg => kbcAppendHistoryMessage(msg));
    kbcScrollBottom();
}

/** 空态/错误引导文案（占满消息区居中） */
function kbcShowGuide(text) {
    const box = kbc('kbc-messages');
    box.innerHTML = '';
    const tip = document.createElement('div');
    tip.className = 'kbc-empty-guide';
    tip.textContent = text;
    box.appendChild(tip);
}

/** 历史消息（含 message_id，assistant 带引用列表与反馈按钮） */
function kbcAppendHistoryMessage(msg) {
    const isUser = msg.role === 'user';
    const row = kbcBuildBubble(isUser, msg.content, msg.created_at || '');
    const body = row.querySelector('.kbc-row-body');
    if (!isUser) {
        kbcRenderCitations(Array.isArray(msg.citations) ? msg.citations : [], body);
        kbcRenderFeedback(msg, body);
    }
    kbc('kbc-messages').appendChild(row);
}

/**
 * 构造一条消息行：.kbc-row（user/assistant 决定对齐与配色）
 * > .kbc-avatar > .kbc-row-body（> .kbc-bubble + .kbc-msg-extra：引用/反馈挂这里）
 */
function kbcBuildBubble(isUser, content, timeText) {
    const row = document.createElement('div');
    row.className = 'kbc-row ' + (isUser ? 'kbc-row-user' : 'kbc-row-assistant');

    const avatar = document.createElement('div');
    avatar.className = 'kbc-avatar ' + (isUser ? 'kbc-avatar-user' : 'kbc-avatar-ai');
    avatar.textContent = isUser ? '我' : '答';
    row.appendChild(avatar);

    const bodyEl = document.createElement('div');
    bodyEl.className = 'kbc-row-body';

    const bubble = document.createElement('div');
    bubble.className = 'kbc-bubble ' + (isUser ? 'kbc-bubble-user' : 'kbc-bubble-assistant');
    bubble.textContent = String(content == null ? '' : content); // textContent 防注入
    bodyEl.appendChild(bubble);

    if (timeText) {
        const meta = document.createElement('div');
        meta.className = 'kbc-meta';
        meta.textContent = timeText;
        bodyEl.appendChild(meta);
    }

    row.appendChild(bodyEl);
    row.__bubble = bubble; // 流式追加正文时免重复查询
    return row;
}

/** assistant 气泡下追加流式正文（textContent 追加，真流式自带打字机效果） */
function kbcAppendDelta(row, text) {
    row.__bubble.textContent += text;
    kbcScrollBottom();
}

/** assistant 气泡内显示错误文案（红字样式，独立于正文） */
function kbcShowError(row, message) {
    const bodyEl = row.querySelector('.kbc-row-body');
    const tip = document.createElement('div');
    tip.className = 'kbc-bubble-error';
    tip.textContent = message;
    bodyEl.appendChild(tip);
    kbcScrollBottom();
}

/** 引用列表：「引用来源」小标题 + 每条（文件名 + locator 徽标 + 片段摘要），点击预览/下载 */
function kbcRenderCitations(citations, bodyEl) {
    if (!citations || citations.length === 0) return;
    const box = document.createElement('div');
    box.className = 'kbc-citations';

    const title = document.createElement('div');
    title.className = 'kbc-cite-title';
    title.textContent = '引用来源（' + citations.length + '）';
    box.appendChild(title);

    citations.forEach(cite => {
        const item = document.createElement('div');
        item.className = 'kbc-cite';
        item.title = '点击打开原始文件';

        const head = document.createElement('div');
        head.className = 'kbc-cite-head';
        const name = document.createElement('span');
        name.className = 'kbc-cite-file';
        name.textContent = String(cite.file_name || '未知文件');
        head.appendChild(name);
        if (cite.locator) {
            const loc = document.createElement('span');
            loc.className = 'kbc-cite-locator';
            loc.textContent = String(cite.locator);
            head.appendChild(loc);
        }
        item.appendChild(head);

        const snippet = document.createElement('div');
        snippet.className = 'kbc-cite-snippet';
        snippet.textContent = String(cite.text_snippet || '');
        item.appendChild(snippet);

        item.addEventListener('click', () => {
            window.open(kbcCiteUrl(cite), '_blank'); // PDF 打开预览（#page 定位），其余触发下载
        });
        box.appendChild(item);
    });
    bodyEl.appendChild(box);
}

/** 反馈行：「有用 / 无用」小按钮，已反馈态高亮；「无用」弹原因输入 */
function kbcRenderFeedback(msg, bodyEl) {
    if (msg.message_id == null) return; // 流式中的气泡无消息 id，done 后重拉历史才挂反馈
    const box = document.createElement('div');
    box.className = 'kbc-feedback';

    const useful = document.createElement('button');
    useful.type = 'button';
    useful.className = 'kbc-fb-btn' + (msg.feedback === '有用' ? ' picked' : '');
    useful.textContent = '👍 有用';
    useful.addEventListener('click', () => kbcSendFeedback(msg.message_id, '有用', ''));

    const useless = document.createElement('button');
    useless.type = 'button';
    useless.className = 'kbc-fb-btn' + (msg.feedback === '无用' ? ' picked' : '');
    useless.textContent = '👎 无用';
    useless.addEventListener('click', () => {
        fbMessageId = msg.message_id;
        kbc('kbc-fb-note').value = '';
        kbc('kbc-fb-error').style.display = 'none';
        kbc('kbc-fb-mask').style.display = 'flex';
    });

    box.appendChild(useful);
    box.appendChild(useless);
    if (msg.feedback === '无用' && msg.feedback_note) {
        const note = document.createElement('span');
        note.className = 'kbc-fb-note';
        note.title = msg.feedback_note;
        note.textContent = '备注：' + msg.feedback_note;
        box.appendChild(note);
    }
    bodyEl.appendChild(box);
}

/** 反馈回写：成功后重拉历史（简化做法：按钮态与备注统一由重渲染刷新） */
async function kbcSendFeedback(messageId, feedback, note) {
    try {
        await api('/api/kb/messages/' + encodeURIComponent(String(messageId)) + '/feedback', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ feedback: feedback, note: note })
        });
        toast('已提交反馈');
        await kbcLoadMessages();
    } catch (e) {
        toast('反馈失败：' + e.message);
    }
}

// ---------- 提问（SSE 流式） ----------

/** 发送问题：POST ask + ReadableStream 手工解析 SSE（EventSource 不支持 POST） */
async function kbcAsk() {
    const input = kbc('kbc-input');
    const question = input.value.trim();
    if (!question || asking || !currentId) return;

    asking = true;
    input.value = '';
    input.disabled = true;
    kbc('kbc-send').disabled = true;

    // 即时渲染 user 气泡 + 空 assistant 气泡（delta 逐段追加）
    kbc('kbc-messages').appendChild(kbcBuildBubble(true, question, kbcNowText()));
    const row = kbcBuildBubble(false, '', '');
    kbc('kbc-messages').appendChild(row);
    kbcScrollBottom();

    let streamError = null;
    try {
        const resp = await fetch('/api/kb/chats/' + encodeURIComponent(currentId) + '/ask', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ question: question })
        });
        // 校验类错误（400/403/404）在 SSE 建立前返回：HTTP 状态非 200，直接展示 message
        if (!resp.ok) {
            let message = '请求失败（HTTP ' + resp.status + '）';
            try {
                const body = await resp.json();
                if (body && body.message) message = body.message;
            } catch (e) { /* 忽略非 JSON 响应体 */ }
            kbcShowError(row, message);
            return;
        }
        if (!resp.body) { // 无 ReadableStream（极老浏览器）：明确报错不静默
            kbcShowError(row, '当前浏览器不支持流式响应，请更换现代浏览器');
            return;
        }

        // 逐块解码 + 按 SSE 事件块（\n\n 分隔）切分解析
        const reader = resp.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let buf = '';
        for (;;) {
            const chunk = await reader.read();
            if (chunk.done) break;
            buf += decoder.decode(chunk.value, { stream: true });
            let sep;
            while ((sep = buf.indexOf('\n\n')) >= 0) {
                const block = buf.slice(0, sep);
                buf = buf.slice(sep + 2);
                kbcHandleSseBlock(block, row, err => { streamError = err; });
            }
        }
        // 兜底：服务端最后一块可能缺结束空行
        if (buf.trim()) kbcHandleSseBlock(buf, row, err => { streamError = err; });
        if (streamError) kbcShowError(row, streamError);
    } catch (e) {
        kbcShowError(row, '网络异常：' + e.message);
    } finally {
        asking = false;
        input.disabled = false;
        kbc('kbc-send').disabled = false;
        // done 后重拉会话列表（首轮提问后标题已落库）与消息列表（补 message_id + 反馈按钮，
        // 内容以落库为准；error 场景也能对齐服务端实际落库结果）
        try {
            await kbcLoadConversations();
            await kbcLoadMessages();
        } catch (e) { /* 刷新失败不打断：本轮渲染已可用 */ }
    }
}

/**
 * 解析一个 SSE 事件块：event 行取事件名，data 行（可多行）拼 JSON。
 * delta → 追加正文；citations → 当前 assistant 气泡下渲染引用；done → 结束；
 * error → 记录错误文案（调用方收尾时统一展示）。
 */
function kbcHandleSseBlock(block, row, onError) {
    let event = 'message';
    const dataLines = [];
    block.split('\n').forEach(line => {
        if (line.indexOf('event:') === 0) {
            event = line.slice(6).trim();
        } else if (line.indexOf('data:') === 0) {
            dataLines.push(line.slice(5).replace(/^ /, ''));
        }
    });
    if (dataLines.length === 0) return;
    let payload;
    try {
        payload = JSON.parse(dataLines.join('\n'));
    } catch (e) {
        return; // 坏块跳过，不中断整条流
    }
    if (event === 'delta') {
        kbcAppendDelta(row, payload && typeof payload.text === 'string' ? payload.text : '');
    } else if (event === 'citations') {
        kbcRenderCitations(Array.isArray(payload) ? payload : [], row.querySelector('.kbc-row-body'));
    } else if (event === 'error') {
        onError(payload && payload.message ? payload.message : '问答失败，请稍后重试');
    }
    // done：无需处理（finally 统一收尾）
}

// ---------- 新建对话（先选 scope） ----------

/** 打开新建弹层：下拉 = 全部知识库 + 文件夹树（按层级缩进平铺） */
async function kbcOpenScopeModal() {
    if (asking) { toast('回答生成中，请稍候'); return; }
    try {
        folders = await api('/api/kb/folders');
    } catch (e) {
        toast('文件夹加载失败：' + e.message);
        return;
    }
    const select = kbc('kbc-scope-select');
    select.innerHTML = '';
    const all = document.createElement('option');
    all.value = 'ALL';
    all.textContent = '全部知识库';
    select.appendChild(all);
    // 文件夹按树缩进（父链深度 × 2 空格）；环状脏数据深度上限防死循环
    const depthOf = id => {
        let depth = 0;
        let cur = folders.find(f => f.folder_id === id);
        while (cur && depth < 10) { depth++; cur = folders.find(f => f.folder_id === (cur.parent_id || null)); }
        return depth;
    };
    folders.slice().sort((a, b) => String(a.name).localeCompare(String(b.name), 'zh')).forEach(f => {
        const opt = document.createElement('option');
        opt.value = f.folder_id;
        opt.textContent = '　'.repeat(Math.max(0, depthOf(f.folder_id) - 1)) + String(f.name);
        select.appendChild(opt);
    });
    kbc('kbc-scope-error').style.display = 'none';
    kbc('kbc-scope-mask').style.display = 'flex';
}

/** 创建会话并切换（POST /chats 成功后本地插入列表头并选中） */
async function kbcCreateConversation() {
    const scope = kbc('kbc-scope-select').value;
    if (!scope) {
        kbc('kbc-scope-error').textContent = '请先选择知识库文件夹';
        kbc('kbc-scope-error').style.display = 'block';
        return;
    }
    try {
        const created = await api('/api/kb/chats', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ scope_folder_id: scope })
        });
        kbc('kbc-scope-mask').style.display = 'none';
        await kbcLoadConversations();
        kbcOpenConversation(created.conversation_id);
    } catch (e) {
        kbc('kbc-scope-error').textContent = e.message;
        kbc('kbc-scope-error').style.display = 'block';
    }
}

// ---------- 「无用」反馈弹层 ----------

/** 提交无用反馈（原因可选填） */
async function kbcSubmitUseless() {
    const note = kbc('kbc-fb-note').value.trim();
    const messageId = fbMessageId;
    kbc('kbc-fb-mask').style.display = 'none';
    if (messageId != null) await kbcSendFeedback(messageId, '无用', note);
}

// ---------- 初始化 ----------

async function kbcInit() {
    // 页面权限门卫（kb-chat 未登记权限点：登录即可，与后端 B2 口径一致）
    if (!(await guardPage('kb-chat'))) return;

    // 新建对话
    kbc('kbc-new').addEventListener('click', kbcOpenScopeModal);
    kbc('kbc-scope-close').addEventListener('click', () => { kbc('kbc-scope-mask').style.display = 'none'; });
    kbc('kbc-scope-cancel').addEventListener('click', () => { kbc('kbc-scope-mask').style.display = 'none'; });
    kbc('kbc-scope-save').addEventListener('click', kbcCreateConversation);

    // 发送：按钮 + Enter（Shift+Enter 换行）
    kbc('kbc-send').addEventListener('click', kbcAsk);
    kbc('kbc-input').addEventListener('keydown', e => {
        if (e.key === 'Enter' && !e.shiftKey) {
            e.preventDefault();
            kbcAsk();
        }
    });

    // 无用反馈弹层
    kbc('kbc-fb-close').addEventListener('click', () => { kbc('kbc-fb-mask').style.display = 'none'; });
    kbc('kbc-fb-cancel').addEventListener('click', () => { kbc('kbc-fb-mask').style.display = 'none'; });
    kbc('kbc-fb-save').addEventListener('click', kbcSubmitUseless);

    // 初次加载：有历史会话默认进最近一个（后端已按置顶+时间排好），否则展示空态引导
    try {
        await kbcLoadConversations();
    } catch (e) {
        kbcShowGuide('会话加载失败：' + e.message);
        return;
    }
    if (conversations.length > 0) {
        await kbcOpenConversation(conversations[0].conversation_id);
    } else {
        kbcShowGuide('点击左侧「+ 新对话」，选择知识库范围后开始提问');
    }
}

document.addEventListener('DOMContentLoaded', kbcInit);
