// 工单问答页（spec-phase2 §4.1）：左侧会话列表（新建/切换/删除），右侧多轮对话区。
// 回答 Markdown 渲染（renderMd），引用工单渲染为可点击芯片（跳转 ONES 工单页）。
// 会话与消息由后端持久化（SQLite），刷新/重登不丢。

const ONES_TASK_URL = 'http://10.10.191.213/project/#/team/3HHnQbuG/project/NfvccPP54SaDCYAS/task/';

const listEl = document.getElementById('qa-session-list');
const msgsEl = document.getElementById('qa-messages');
const inputEl = document.getElementById('qa-input');
const sendBtn = document.getElementById('qa-send');

let sessions = [];       // 会话列表缓存
let currentId = null;    // 当前会话 id
let sending = false;     // 防重复提交（ask 为同步接口，耗时可达数十秒）

// ---------- 会话列表 ----------

async function loadSessions() {
    const data = await api('/api/qa/sessions');
    sessions = data.sessions || [];
    renderSessions();
}

function renderSessions() {
    listEl.innerHTML = '';
    if (sessions.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'qa-empty-side';
        tip.textContent = '暂无会话，点击上方新建';
        listEl.appendChild(tip);
        return;
    }
    sessions.forEach(s => {
        const item = document.createElement('div');
        item.className = 'qa-session-item' + (s.id === currentId ? ' active' : '');
        const title = document.createElement('span');
        title.className = 'qa-session-title';
        title.textContent = s.title || '（未命名会话）';
        title.title = s.title || '';
        item.appendChild(title);
        const del = document.createElement('button');
        del.type = 'button';
        del.className = 'qa-session-del';
        del.textContent = '×';
        del.title = '删除会话';
        del.addEventListener('click', async e => {
            e.stopPropagation();
            if (!confirm('删除会话「' + (s.title || '未命名') + '」及其全部消息？')) return;
            del.disabled = true;
            try {
                await api('/api/qa/sessions/' + s.id, { method: 'DELETE' });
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
    const data = await api('/api/qa/sessions', {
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
    currentId = id;
    renderSessions();
    await loadMessages(id);
}

// ---------- 对话区 ----------

function showWelcome() {
    msgsEl.className = 'qa-messages qa-empty';
    msgsEl.innerHTML = '<div><h2>工单问答</h2><p>'
        + '用自然语言向工单库提问：提到工单号（如 #380933）、客户名、产品线或描述关键词，'
        + '助手会先检索工单、评论、流转记录与解决经验，再据此回答并附上引用的工单。<br>'
        + 'AI 回答可能不准确，请以工单实际数据为准。</p></div>';
}

async function loadMessages(id) {
    const data = await api('/api/qa/sessions/' + id + '/messages');
    msgsEl.className = 'qa-messages';
    msgsEl.innerHTML = '';
    (data.messages || []).forEach(m => appendBubble(m.role, m.content_md, m.ref_tickets || []));
    scrollToBottom();
    // 空会话给欢迎语兜底
    if ((data.messages || []).length === 0) showWelcome();
}

function appendBubble(role, content, refTickets) {
    const bubble = document.createElement('div');
    bubble.className = 'qa-bubble qa-bubble-' + (role === 'user' ? 'user' : 'assistant');
    const roleEl = document.createElement('div');
    roleEl.className = 'qa-role';
    roleEl.textContent = role === 'user' ? '我' : '工单助手';
    bubble.appendChild(roleEl);

    const contentEl = document.createElement('div');
    contentEl.className = 'qa-content';
    if (role === 'user') {
        contentEl.textContent = content;
    } else {
        contentEl.innerHTML = renderMd(content || '');
        // 回答正文里的 #工单号 同样渲染为可点击链接
        linkTicketNumbers(contentEl);
    }
    bubble.appendChild(contentEl);

    // 引用工单芯片：点击跳 ONES 工单页
    if (role !== 'user' && refTickets && refTickets.length > 0) {
        const refsEl = document.createElement('div');
        refsEl.className = 'qa-refs';
        refTickets.forEach(t => {
            const a = document.createElement('a');
            a.className = 'qa-ref-chip';
            a.href = ONES_TASK_URL + t.uuid;
            a.target = '_blank';
            a.rel = 'noopener';
            a.textContent = '#' + t.number + ' ' + (t.name || '');
            a.title = '打开 ONES 工单';
            refsEl.appendChild(a);
        });
        bubble.appendChild(refsEl);
    }
    msgsEl.appendChild(bubble);
}

/** 把助手段落中出现的 #工单号 替换为 ONES 跳转链接（仅替换纯文本节点，不动已生成的标签） */
function linkTicketNumbers(root) {
    const re = /#(\d{3,8})/g;
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null);
    const nodes = [];
    while (walker.nextNode()) nodes.push(walker.currentNode);
    nodes.forEach(node => {
        if (!re.test(node.nodeValue)) { re.lastIndex = 0; return; }
        re.lastIndex = 0;
        const span = document.createElement('span');
        let last = 0, m;
        re.lastIndex = 0;
        while ((m = re.exec(node.nodeValue)) !== null) {
            span.appendChild(document.createTextNode(node.nodeValue.slice(last, m.index)));
            const a = document.createElement('a');
            // 工单号跳转没有 uuid，退化为跳经验库检索？直接用文本提示，这里链接到看板
            a.href = '/ticket-prepair.html?number=' + m[1];
            a.target = '_blank';
            a.rel = 'noopener';
            a.textContent = m[0];
            span.appendChild(a);
            last = m.index + m[0].length;
        }
        span.appendChild(document.createTextNode(node.nodeValue.slice(last)));
        node.parentNode.replaceChild(span, node);
    });
}

function scrollToBottom() {
    msgsEl.scrollTop = msgsEl.scrollHeight;
}

// ---------- 提问 ----------

async function send() {
    const question = inputEl.value.trim();
    if (!question || sending) return;
    if (currentId === null) {
        await newSession();
    }
    sending = true;
    sendBtn.disabled = true;
    inputEl.value = '';

    // 先渲染用户气泡与等待态
    msgsEl.className = 'qa-messages';
    appendBubble('user', question, []);
    const waiting = document.createElement('div');
    waiting.className = 'qa-bubble qa-bubble-assistant';
    waiting.innerHTML = '<div class="qa-role">工单助手</div><div class="qa-content qa-sending">正在检索工单库并生成回答…</div>';
    msgsEl.appendChild(waiting);
    scrollToBottom();

    try {
        const data = await api('/api/qa/sessions/' + currentId + '/ask', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ question: question })
        });
        waiting.remove();
        if (data.answered) {
            appendBubble('assistant', data.message.content_md, data.message.ref_tickets || []);
        } else {
            appendBubble('assistant', '**' + (data.message || '回答失败') + '**', []);
        }
        await loadSessions(); // 标题/排序可能变化
    } catch (e) {
        waiting.remove();
        appendBubble('assistant', '**提问失败：' + e.message + '**', []);
    } finally {
        sending = false;
        sendBtn.disabled = false;
        inputEl.focus();
        scrollToBottom();
    }
}

sendBtn.addEventListener('click', send);
inputEl.addEventListener('keydown', e => {
    // Enter 发送、Shift+Enter 换行
    if (e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        send();
    }
});
document.getElementById('qa-new').addEventListener('click', newSession);

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadSessions();
    inputEl.focus();
})();
