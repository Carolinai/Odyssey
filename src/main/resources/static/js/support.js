// 智能支持页（spec-smart-support-m1/m2 + 优化轮 Task 7）：
// 左侧会话列表按状态分组（进行中 / 已解决，优化单 11），右侧头部工具条（状态徽标 /
// 标题+改名 / 绑定客户 / 归属提示 / 转派 / 标记解决 / 草稿 / 回填）+ 对话区（流式回答 +
// 「分析过程」折叠块 + 反问卡片 + 三档标注）。
// 优化轮要点（优化单 1~15）：消息所属人（自己的标「我」、他人的显示姓名）、转派提示用
// 姓名、per-ask 模型切换下拉与 AI 消息标模型名、会话改名、新建会话先选客户（确认无误后
// 才创建，确认前不能提问）、renderMd 表格、30s 轮询状态 diff 自动刷新、消息北京时间 +
// AI 耗时、流式中「停止」按钮（POST cancel）、转派弹层（个人 / 项目组）、只读态（非
// 归属人与 resolved 输入区禁用）、附件文本弹窗预览。
// 提问走 POST ask 拿 askId，再订阅 SSE 事件流（status=工具轮次、content=答案增量、
// question/question_answered=反问卡、done/error=收口）；已收 seq 存 sessionStorage，
// 页面刷新后自动接回未完成的流。单归属人模型：写操作仅当前归属人（owner），
// 原提问人与 resolved 后所有人只读。
// XSS 防线：用户内容一律 textContent，助手回答/草稿/知识正文经 renderMd（内部先转义 HTML）。

const sideEl = document.getElementById('support-side');
const resizerEl = document.getElementById('support-side-resizer');
const listEl = document.getElementById('support-session-list');
const msgsEl = document.getElementById('support-messages');
const inputEl = document.getElementById('support-input');
const sendBtn = document.getElementById('support-send');
const attachBtn = document.getElementById('support-attach');
const fileInput = document.getElementById('support-file');
const chipsEl = document.getElementById('support-chips');
const modelWrap = document.getElementById('support-model');
const modelBtn = document.getElementById('support-model-btn');
const modelLabel = document.getElementById('support-model-label');
const modelPanel = document.getElementById('support-model-panel');

// 会话头部 / 提示条
const headEl = document.getElementById('support-head');
const headTitleEl = document.getElementById('support-head-title');
const headStatusEl = document.getElementById('support-head-status');
const headCustomerEl = document.getElementById('support-head-customer');
const headLinkedEl = document.getElementById('support-head-linked');
const headOwnerEl = document.getElementById('support-head-owner');
const stateTipEl = document.getElementById('support-state-tip');
const renameBtn = document.getElementById('support-rename');
const forwardBtn = document.getElementById('support-forward');
const resolveBtn = document.getElementById('support-resolve');
const draftBtn = document.getElementById('support-draft');
const ticketNoEl = document.getElementById('support-ticket-no');
const linkTicketBtn = document.getElementById('support-link-ticket');
const forwardBackBtn = document.getElementById('support-forward-back');
const headErrorEl = document.getElementById('support-head-error');

// 转派追踪抽屉 / 提问清单抽屉 / 转回确认浮层（三期 forward-trace Task 2，冒烟调整）
const traceFab = document.getElementById('support-trace-fab');
const tracePanel = document.getElementById('forward-trace-panel');
const traceBody = document.getElementById('forward-trace-body');
const traceCloseBtn = document.getElementById('trace-close');
const questionsFab = document.getElementById('support-questions-fab');
const questionsMask = document.getElementById('questions-mask');
const questionsDrawer = document.getElementById('support-questions-drawer');
const questionsListEl = document.getElementById('questions-list');
const questionsCloseBtn = document.getElementById('questions-close');
const forwardBackPop = document.getElementById('forward-back-pop');
const forwardBackPopText = document.getElementById('forward-back-pop-text');
const forwardBackCancelBtn = document.getElementById('forward-back-cancel');
const forwardBackConfirmBtn = document.getElementById('forward-back-confirm');
const forwardBackPopErrorEl = document.getElementById('forward-back-error');

// 弹层：新建会话选客户 / 转派 / 附件预览 / 工单草稿
const customerMask = document.getElementById('customer-mask');
const customerQ = document.getElementById('customer-q');
const customerListEl = document.getElementById('customer-list');
const customerConfirmBtn = document.getElementById('customer-confirm');
const forwardMask = document.getElementById('forward-mask');
const forwardQ = document.getElementById('forward-q');
const forwardListEl = document.getElementById('forward-list');
const forwardConfirmBtn = document.getElementById('forward-confirm');
const customerErrorEl = document.getElementById('customer-error');
const forwardErrorEl = document.getElementById('forward-error');
const previewMask = document.getElementById('preview-mask');
const previewTitleEl = document.getElementById('preview-title');
const previewContentEl = document.getElementById('preview-content');
const draftMask = document.getElementById('draft-mask');
const draftBody = document.getElementById('draft-body');
const draftCopyBtn = document.getElementById('draft-copy');
const draftCloseBtn = document.getElementById('draft-close');

const PENDING_KEY = 'odyssey.support.pending';   // {askId, sessionId, since}，刷新后接回流用
const GROUP_STATE_KEY = 'odyssey.support.groups'; // 状态分组折叠记忆 {active:bool, resolved:bool}

/** 图片扩展名（与后端 ImageController 实际接收的五类对齐）：走 /api/images 上传 */
const IMAGE_EXTS = ['jpg', 'jpeg', 'png', 'webp', 'gif'];

/** 附件文本预览支持的扩展名（与后端 preview 端点白名单一致，优化单 15） */
const PREVIEW_TEXT_EXTS = ['txt', 'log', 'md', 'csv', 'json', 'xml', 'yaml', 'yml', 'properties', 'conf', 'ini'];

/** 会话状态 → 中文徽标文案（状态机 open/forwarded/resolved） */
const STATUS_LABELS = { open: '进行中', forwarded: '处理中', resolved: '已解决' };

/**
 * 模型特点提示（冒烟反馈 1③）：按模型名前缀映射悬停提示；
 * 未知模型不显示提示（下拉选项文本本就是模型原名）。
 */
const MODEL_HINTS = [
    { key: 'glm-5.3-flash', hint: '响应快，适合常规排查' },
    { key: 'deepseek-v4.1-flash', hint: '分析更深入细致，适合疑难问题' }
];
function modelHint(name) {
    const hit = MODEL_HINTS.find(h => name && String(name).indexOf(h.key) === 0);
    return hit ? hit.hint : '';
}

const DEFAULT_PLACEHOLDER = '描述你遇到的问题，如：XX 客户测试环境 Jenkins 构建一直卡在排队，日志见附件';

let sessions = [];        // 会话列表缓存
let currentId = null;     // 当前会话 id
let streaming = false;    // 是否有进行中的回答流（期间发送按钮变「停止」）
let uploading = false;    // 附件上传中（期间禁止发送）
let pendingFiles = [];    // 待发送附件：{img:true,name,url} 或 {img:false,name,uuid,kind}
let es = null;            // 当前 EventSource
let doneSeen = false;     // 当前流是否已收到 done/error（收到后 onerror 不再重连）
let reconnectFails = 0;   // 连续重连失败次数（超过上限停止）
let reconnectTimer = null;
let resumeSentinel = null; // 接回 5 秒哨兵（pending 接回后未收到任何事件视为 ask 已完结）
let curAsk = null;        // 进行中的提问状态：{askId, sessionId, since, round, acc, traceLines, bubble, contentEl, traceBody, qaCard}

// 优化轮新增状态
let currentUser = null;       // 当前登录账号（/api/auth/me）
let userNames = {};           // 账号→中文姓名映射（/api/support/users/names），缺失时前端按账号回显
let modelOptions = [];        // 每次提问可选模型（/api/support/model-options），≤1 个时隐藏切换器
let selectedModel = '';       // 模型切换器当前选中值（默认取上一次 AI 回答所用模型，无则取第一个选项）
let lastAnswerModel = '';     // 当前会话最后一条 AI 回答所用模型（页面刷新后恢复默认选中的依据）
let statusSnapshot = null;    // 轮询 diff 基准 {id: 'status|owner|title'}
let lastListSig = null;       // 会话列表内容签名（轮询无变化时跳过重渲染，防交互卡顿）
let lastMsgCount = 0;         // 当前会话最近一次渲染的消息条数（轮询比对新消息用）
let curLinkedTicket = null;   // 当前会话关联的工单快照 {number,name,status_name,customer_name}
let curCustomerName = null;   // 当前会话绑定客户（messages 响应透出，存量会话为 null）
let curDraft = '';            // 最近一次生成的工单草稿原文（复制用）
let resolving = false;        // 标记解决请求进行中（同步调 AI 提炼，防重复点击）
let envList = [];             // 客户列表缓存（/api/environments 摘要，新建会话弹层用）
let customerSelected = null;  // 客户弹层当前勾选的客户 {name, alias}
let forwardData = { users: [], groups: [] }; // 转派弹层数据
let forwardSelected = null;   // 转派弹层当前选中项 {type:'user'|'group', value, label}
let forwardType = 'user';     // 转派弹层类型单选

// 转派追踪与提问清单（三期 forward-trace Task 2）
let curForwardLog = [];      // 当前会话转派链（messages 响应 forwardLog，时间正序）
let scrollAnimId = null;     // 提问定位匀速滚动动画帧（再次点击/手动滚动时取消防叠加）
let forwardBackBusy = false; // 转回请求进行中（浮层暂禁关闭，防丢失败提示）
let traceCloseTimer = null;  // 转派面板收起过渡后的隐藏定时器（期间重开需取消）

// ---------- 通用工具 ----------

function pad(n) { return String(n).padStart(2, '0'); }

/** 毫秒 → 北京时间 yyyy-MM-dd HH:mm:ss（用户在国内时区，本地时间即北京时间） */
function fmtTime(ms) {
    if (!ms) return '';
    const d = new Date(Number(ms));
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
        + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
}

/** 会话列表用短时间：MM-dd HH:mm（完整时间悬停可见） */
function fmtShort(ms) {
    const full = fmtTime(ms);
    return full ? full.substring(5, 16) : '';
}

/** AI 回答耗时（优化单 8）：思考+回答总时长，1 分钟内显示秒，超过显示分秒 */
function fmtElapsed(ms) {
    ms = Number(ms);
    if (!ms || ms <= 0) return '';
    if (ms < 1000) return ms + 'ms';
    const s = ms / 1000;
    if (s < 60) return (Math.round(s * 10) / 10) + ' 秒';
    return Math.floor(s / 60) + ' 分 ' + Math.round(s % 60) + ' 秒';
}

/** 账号 → 展示名：优先姓名映射，缺失回显账号（与后端 displayName 同口径） */
function displayName(account) {
    if (!account) return '';
    const name = userNames[String(account)];
    return (name && String(name).trim()) ? String(name) : String(account);
}

function currentSession() {
    return sessions.find(s => s.id === currentId) || null;
}

/** 当前用户是否可写当前会话（归属人且未解决；与后端写口径一致） */
function canWriteCurrent() {
    const s = currentSession();
    if (!s) return true; // 未进入会话（无绑定），发送时会先走选客户流程
    return s.owner === currentUser && s.status !== 'resolved';
}

function extOf(name) {
    const dot = String(name || '').lastIndexOf('.');
    return dot >= 0 ? String(name).substring(dot + 1).toLowerCase() : '';
}

function isImageFile(name) {
    return IMAGE_EXTS.includes(extOf(name));
}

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

// ---------- 左栏：会话列表（按状态分组，优化单 11/12） ----------

function loadGroupState() {
    try {
        const raw = JSON.parse(localStorage.getItem(GROUP_STATE_KEY));
        return (raw && typeof raw === 'object') ? raw : {};
    } catch (e) { return {}; }
}
function saveGroupState(state) {
    try { localStorage.setItem(GROUP_STATE_KEY, JSON.stringify(state)); } catch (e) { /* 忽略 */ }
}

async function loadSessions() {
    const data = await api('/api/support/sessions');
    sessions = data.sessions || [];
    // 内容签名比对：30s 轮询拉到的列表无任何变化时跳过 renderSessions，
    // 避免每次轮询全量重建列表 DOM（冒烟反馈 1② 卡顿排查：轮询期交互卡顿主因）
    const sig = sessions.map(s =>
        [s.id, s.status, s.owner, s.title || '', s.updated_at].join('§')).join('|');
    if (sig !== lastListSig) {
        lastListSig = sig;
        renderSessions();
    }
    // 「转派给我」红点：owner=me 且 forwarded 的会话数（与 common.js 的全站轮询同口径校正）
    if (typeof setMenuBadge === 'function') {
        setMenuBadge('support', sessions.filter(s => s.owner === currentUser && s.status === 'forwarded').length);
    }
    // 30s 轮询感知（优化单 7）：
    // - 当前会话状态/归属/标题变化 → 头部/提示条自动刷新，并补拉一次消息
    //   （原提问人被动看到被转派方接管后的新回答）；
    // - 无状态变化的轮询做一次静默消息条数比对，有新消息才重渲染，
    //   不打无变化的刷新；直播进行中一律不覆盖直播区（收口 finishStream 统一刷新）
    const next = {};
    sessions.forEach(s => { next[s.id] = s.status + '|' + String(s.owner) + '|' + String(s.title || ''); });
    const prev = statusSnapshot;
    statusSnapshot = next;
    if (prev && currentId != null && prev[currentId] !== next[currentId]) {
        renderHeader();
        refreshCurrentMessages(true);
    } else {
        refreshCurrentMessages(false);
    }
}

/**
 * 当前会话消息的被动刷新（优化单 7）：force=true（状态 diff 触发）直接重拉重渲染；
 * 否则先静默拉 messages 比对条数，有新增才重渲染。直播进行中/上传中不执行，
 * 避免覆盖直播气泡或打断附件芯片。
 */
async function refreshCurrentMessages(force) {
    if (!currentId || streaming || uploading) return;
    const id = currentId;
    try {
        const data = await api('/api/support/sessions/' + id + '/messages');
        if (id !== currentId || streaming || uploading) return; // 期间已切走/开播：丢弃
        const messages = data.messages || [];
        if (!force && messages.length === lastMsgCount) return; // 无新消息不重渲染
        await loadMessages(id, data);
    } catch (e) { /* 瞬时失败保留下次轮询重试 */ }
}

function buildSessionItem(s, livePending) {
    const item = document.createElement('div');
    item.className = 'support-session-item' + (s.id === currentId ? ' active' : '');
    const col = document.createElement('div');
    col.className = 'support-session-col';
    const title = document.createElement('span');
    title.className = 'support-session-title';
    title.textContent = s.title || '（未命名会话）';
    title.title = (s.title || '') + '（最近更新：' + fmtTime(s.updated_at) + '）';
    col.appendChild(title);
    // 最近消息时间（优化单 8）：列表行显示 MM-dd HH:mm，悬停看完整北京时间
    const timeEl = document.createElement('span');
    timeEl.className = 'support-session-time';
    timeEl.textContent = fmtShort(s.updated_at);
    col.appendChild(timeEl);
    item.appendChild(col);
    if (livePending && livePending.sessionId === s.id) {
        const live = document.createElement('span');
        live.className = 'support-live-mark';
        live.textContent = '分析中…';
        item.appendChild(live);
    }
    // 状态徽标：open 灰 / forwarded 蓝 / resolved 绿
    const badge = document.createElement('span');
    badge.className = 'support-status-badge support-status-' + (s.status || 'open');
    badge.textContent = STATUS_LABELS[s.status] || s.status || '';
    item.appendChild(badge);
    // 删除按钮仅会话归属人可见（优化轮写口径：删除仅 owner，创建人删除会 400/404）
    if (s.owner === currentUser) {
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
                if (currentId === s.id) { currentId = null; curCustomerName = null; showWelcome(); }
                await loadSessions();
                renderHeader();
            } finally {
                del.disabled = false;
            }
        });
        item.appendChild(del);
    }
    item.addEventListener('click', () => switchSession(s.id));
    return item;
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
    // 未完成直播所在会话（pending 记录）：切走后列表里也标「分析中…」
    const livePending = loadPending();
    // 状态分组（优化单 11）：进行中（open/forwarded）与已解决（resolved）两组折叠显示，
    // 折叠状态记 localStorage
    const groupState = loadGroupState();
    const groups = [
        { key: 'active', label: '进行中', items: sessions.filter(s => s.status !== 'resolved') },
        { key: 'resolved', label: '已解决', items: sessions.filter(s => s.status === 'resolved') }
    ];
    groups.forEach(g => {
        if (g.items.length === 0) return;
        const open = groupState[g.key] !== false; // 默认展开
        const head = document.createElement('div');
        head.className = 'support-group-head' + (open ? ' open' : '');
        const chev = document.createElement('span');
        chev.className = 'support-group-chev';
        chev.textContent = '▸';
        head.appendChild(chev);
        const label = document.createElement('span');
        label.textContent = g.label;
        head.appendChild(label);
        const count = document.createElement('span');
        count.className = 'support-group-count';
        count.textContent = g.items.length;
        head.appendChild(count);
        head.addEventListener('click', () => {
            const st = loadGroupState();
            st[g.key] = !open;
            saveGroupState(st);
            renderSessions();
        });
        listEl.appendChild(head);
        if (!open) return;
        g.items.forEach(s => listEl.appendChild(buildSessionItem(s, livePending)));
    });
}

async function switchSession(id) {
    if (currentId === id) return;
    // 正在流式输出的回答属于旧会话：切走即断开本地订阅（回答服务端仍会完成）；
    // 保留 pending，切回该会话时接回直播（页内切换不触发 init 的真导航接回）
    if (streaming) cleanupStream(true);
    currentId = id;
    curLinkedTicket = null; // 关联工单快照随后由 loadMessages 按新会话刷新
    curForwardLog = [];     // 转派链同步清空：防追踪条在 loadMessages 返回前用旧会话 log + 新会话 created_by 错渲染
    closeQuestionsDrawer(); // 提问清单抽屉按会话现取，换会话先收起防清单串会话
    renderSessions();
    renderHeader();
    await loadMessages(id);
    // 切到的会话正是未完成直播所在：重建直播画面并全量回放接回
    const pending = loadPending();
    if (pending && pending.sessionId === id) resumeStream(pending);
}

// ---------- 新建会话：客户选择弹层（优化单 5） ----------

/** 打开客户选择弹层：拉客户列表 → 渲染候选 → 未确认前不能创建会话 */
async function openCustomerModal() {
    customerSelected = null;
    customerConfirmBtn.disabled = true;
    customerQ.value = '';
    customerErrorEl.style.display = 'none'; // 清上次内联错误
    customerMask.style.display = 'flex';
    renderCustomerList();
    customerQ.focus();
    try {
        envList = await api('/api/environments') || [];
    } catch (e) {
        envList = [];
    }
    renderCustomerList();
}

/** 客户候选列表：按名称/别名过滤（客户端过滤，/api/environments 现成列表接口） */
function renderCustomerList() {
    customerListEl.innerHTML = '';
    const kw = customerQ.value.trim().toLowerCase();
    const hits = envList.filter(env => {
        if (!kw) return true;
        const name = String(env.name || '').toLowerCase();
        const aliases = (env.alias || []).map(a => String(a || '').toLowerCase());
        return name.includes(kw) || aliases.some(a => a.includes(kw));
    });
    if (hits.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'customer-empty';
        tip.textContent = '没有匹配的客户，可点下方「去客户列表新增」';
        customerListEl.appendChild(tip);
        return;
    }
    hits.forEach(env => {
        const row = document.createElement('div');
        row.className = 'customer-item' + (customerSelected && customerSelected.name === env.name ? ' selected' : '');
        const nameEl = document.createElement('span');
        nameEl.className = 'customer-item-name';
        nameEl.textContent = env.name || '';
        row.appendChild(nameEl);
        if (env.alias && env.alias.length) {
            const aliasEl = document.createElement('span');
            aliasEl.className = 'customer-item-alias';
            aliasEl.textContent = '别名：' + env.alias.filter(Boolean).join('、');
            row.appendChild(aliasEl);
        }
        row.addEventListener('click', () => {
            customerSelected = { name: env.name, alias: env.alias };
            customerConfirmBtn.disabled = false;
            renderCustomerList();
        });
        customerListEl.appendChild(row);
    });
}

customerQ.addEventListener('input', renderCustomerList);

/** 确认无误后才 POST createSession（customerName 必填，后端再校验存在性） */
customerConfirmBtn.addEventListener('click', async () => {
    if (!customerSelected) return;
    customerConfirmBtn.disabled = true;
    try {
        const data = await api('/api/support/sessions', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ customerName: customerSelected.name })
        });
        // 切换会话语义：旧的未发送附件芯片清掉（非图片附件归属旧会话目录，带到新会话会失效）
        if (streaming) cleanupStream(true);
        clearPendingFiles();
        customerMask.style.display = 'none';
        currentId = data.id;
        curCustomerName = data.customerName || customerSelected.name;
        curLinkedTicket = null;
        showWelcome();
        await loadSessions();
        renderHeader();
        toast('会话已创建，绑定客户：' + curCustomerName);
        inputEl.focus();
    } catch (e) {
        // 校验错误（如客户不存在）在弹层内红字内联显示，不用浏览器原生弹窗
        customerErrorEl.textContent = '创建会话失败：' + e.message;
        customerErrorEl.style.display = 'block';
        customerConfirmBtn.disabled = false;
    }
});

// ---------- 会话头部工具条：状态徽标 / 归属提示 / 绑定客户 / 操作按钮 / 只读态 ----------

/**
 * 按当前会话（sessions 缓存行含 status/owner/created_by/ownerName）渲染头部、
 * 状态提示条（优化单 7/10/11）与输入区只读态。
 * 找不到会话行（刚新建、列表未返回等）时隐藏整个工具条。
 */
function renderHeader() {
    const s = currentSession();
    if (!s) {
        headEl.style.display = 'none';
        stateTipEl.style.display = 'none';
        // 退出会话详情态：转派追踪按钮/面板一并隐藏、提问抽屉收起（防清单串会话）
        traceFab.style.display = 'none';
        closeTracePanel();
        questionsFab.style.display = 'none';
        closeQuestionsDrawer();
        updateComposer();
        return;
    }
    headEl.style.display = 'flex';
    headTitleEl.textContent = s.title || '（未命名会话）';
    headTitleEl.title = s.title || '';
    headStatusEl.textContent = STATUS_LABELS[s.status] || s.status || '';
    headStatusEl.className = 'support-status-badge support-status-' + (s.status || 'open');
    // 绑定客户徽标（优化单 5）：存量会话为 null 时隐藏
    if (curCustomerName) {
        headCustomerEl.textContent = '客户：' + curCustomerName;
        headCustomerEl.style.display = '';
    } else {
        headCustomerEl.style.display = 'none';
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
    // 转派提示用姓名（优化单 2）：「已转派给 <姓名>」而非账号
    if (s.status === 'forwarded' && s.owner) {
        headOwnerEl.textContent = s.owner === currentUser ? '已转派给你，待处理' : '已转派给 ' + displayName(s.owner);
    } else {
        headOwnerEl.textContent = '';
    }
    // 状态提示条（优化单 7/10/11）：只读 / 已解决 / 转派给我
    if (s.status === 'resolved') {
        stateTipEl.textContent = '会话已解决，全员只读';
        stateTipEl.className = 'support-state-tip readonly';
        stateTipEl.style.display = 'block';
    } else if (s.owner && s.owner !== currentUser) {
        stateTipEl.textContent = '当前由 ' + displayName(s.owner) + ' 处理中，你为只读';
        stateTipEl.className = 'support-state-tip readonly';
        stateTipEl.style.display = 'block';
    } else if (s.status === 'forwarded' && s.owner === currentUser) {
        stateTipEl.textContent = '该会话已转派给你，由你继续处理（可继续提问、转派或标记解决）';
        stateTipEl.className = 'support-state-tip';
        stateTipEl.style.display = 'block';
    } else {
        stateTipEl.style.display = 'none';
    }
    // 按钮可见性（优化轮写口径：写操作仅归属人，resolved 终态全禁）：
    const writable = s.owner === currentUser && s.status !== 'resolved';
    const forwardable = writable && (s.status === 'open' || s.status === 'forwarded');
    // 「转回提交者」（冒烟五轮 1）：会话来自他人（owner ≠ created_by）且 open/forwarded 时
    // 一键转回；open 态转派过的存量映射也会出现（owner=claimed_by 迁移）
    const forwardBackable = writable && s.created_by && s.created_by !== currentUser
        && (s.status === 'open' || s.status === 'forwarded');
    renameBtn.style.display = writable ? '' : 'none';
    forwardBtn.style.display = forwardable ? '' : 'none';
    forwardBackBtn.style.display = forwardBackable ? '' : 'none';
    resolveBtn.style.display = writable ? '' : 'none';
    draftBtn.style.display = writable ? '' : 'none';
    ticketNoEl.style.display = writable ? '' : 'none';
    linkTicketBtn.style.display = writable ? '' : 'none';
    // 头部内联错误（转回失败等）随重渲染清除：成功操作/轮询 diff 后自然消失
    headErrorEl.style.display = 'none';
    // 转派追踪悬浮按钮（有转派链才显示）与提问清单悬浮按钮：仅会话详情态
    renderForwardTrace();
    questionsFab.style.display = 'flex';
    updateComposer();
}

/**
 * 转派追踪（三期 forward-trace Task 2，样式升级改右侧抽屉 + 纵向时间线）：
 * 每个节点一个色点，节点间用带箭头的竖向连线自上（最早）而下连接，文字在点右侧——
 * 「创建人 <姓名> 发起 → 转给 <姓名> → 转给 项目组「xx」（优先接收人 <姓名>）→ 转回提交者」
 * 逐节点展示并附时间。姓名/组名用后端旁注字段（fromName/toName/toGroupName），前端不自行映射；
 * 转回段按「toUser=created_by 且无组」判定并橙色高亮。
 * 姓名为用户可控数据，全程 textContent 拼装（XSS 防线）；
 * 无记录不显示按钮；有记录时悬浮按钮可见，点击抽屉展开（由 openTracePanel 打开）。
 */
function renderForwardTrace() {
    const s = currentSession();
    traceBody.innerHTML = '';
    if (!s || !curForwardLog.length) {
        traceFab.style.display = 'none';
        closeTracePanel();
        return;
    }
    traceFab.style.display = 'flex';
    const buildNode = (isBack, textStr, timeStr) => {
        const node = document.createElement('div');
        node.className = 'support-ft-node';
        const rail = document.createElement('div');
        rail.className = 'support-ft-rail';
        const dot = document.createElement('span');
        dot.className = 'support-ft-dot' + (isBack ? ' back' : '');
        rail.appendChild(dot);
        const body = document.createElement('div');
        body.className = 'support-ft-node-body';
        const text = document.createElement('span');
        text.className = 'support-ft-text';
        text.textContent = textStr;
        body.appendChild(text);
        if (timeStr) {
            const time = document.createElement('span');
            time.className = 'support-ft-time';
            time.textContent = timeStr;
            body.appendChild(time);
        }
        node.appendChild(rail);
        node.appendChild(body);
        return node;
    };
    // 首节点「创建人 发起」：姓名用前端姓名映射（与后端 displayName 同口径），
    // 创建动作无独立时间戳，不显时间；链首 fromUser 仅作数据存在性兜底
    const creatorName = displayName(s.created_by)
        || (curForwardLog[0].fromName || curForwardLog[0].fromUser || '');
    const nodes = [buildNode(false, '创建人 ' + creatorName + ' 发起', '')];
    curForwardLog.forEach(row => {
        const isBack = !row.toGroupName && row.toUser && s.created_by
            && row.toUser === s.created_by;
        let text;
        if (isBack) {
            text = '转回提交者' + (row.toName ? ' ' + row.toName : '');
        } else if (row.toGroupName) {
            text = '转给 项目组「' + row.toGroupName + '」'
                + (row.toUser ? '（优先接收人 ' + (row.toName || '') + '）' : '');
        } else if (row.toUser || row.toName) {
            text = '转给 ' + (row.toName || row.toUser || '');
        } else {
            // 纯组转派记录（无 toUser）且组已删除（toGroupName 解析为 null）：兜底文案
            text = '转给（原项目组已删除）';
        }
        nodes.push(buildNode(isBack, text, row.time ? fmtTime(row.time) : ''));
    });
    // 节点间竖向连线 + 底端箭头：挂在除末节点外的每个节点 rail 上（末节点不画）
    nodes.forEach((node, i) => {
        if (i < nodes.length - 1) {
            const rail = node.querySelector('.support-ft-rail');
            const link = document.createElement('div');
            link.className = 'support-ft-link';
            rail.appendChild(link);
        }
        traceBody.appendChild(node);
    });
}

/**
 * 共享遮罩同步（冒烟调整：两抽屉复用同一遮罩元素，转场不打断/不双重遮罩）：
 * 任一抽屉开着即显示遮罩，全关即隐藏。
 */
function syncPopoverMask() {
    questionsMask.style.display =
        (questionsDrawer.classList.contains('open') || tracePanel.classList.contains('open'))
            ? 'block' : 'none';
}

/** 统一收起全部悬浮层（抽屉 ×2 + 转回确认浮层）：Esc / 点外部遮罩共用入口 */
function closePopovers() {
    closeQuestionsDrawer();
    closeTracePanel();
    closeForwardBackPop();
}

/**
 * 转派追踪抽屉显隐（样式升级：右侧滑入，与提问清单抽屉同形态）。
 * 打开前先收另一抽屉（共享遮罩平滑切换不闪烁）；X / 点外部 / Esc / 再点按钮均可收起。
 */
function openTracePanel() {
    if (traceCloseTimer) { clearTimeout(traceCloseTimer); traceCloseTimer = null; } // 取消未生效的收起隐藏
    closeQuestionsDrawer(); // 连贯切换：已开的提问抽屉平滑滑出，遮罩保持不闪
    traceBody.innerHTML = '';
    renderForwardTrace(); // 打开瞬间现渲染（curForwardLog 即最新）
    if (!curForwardLog.length) { syncPopoverMask(); return; } // 无转派链不展开
    tracePanel.style.display = 'flex';
    // 下一帧再加 open：让 transform 从初始态过渡（右侧滑入动效）
    requestAnimationFrame(() => tracePanel.classList.add('open'));
    tracePanel.setAttribute('aria-hidden', 'false');
    syncPopoverMask();
}
function closeTracePanel() {
    if (traceCloseTimer) { clearTimeout(traceCloseTimer); traceCloseTimer = null; }
    const visible = tracePanel.classList.contains('open')
        || (tracePanel.style.display && tracePanel.style.display !== 'none');
    if (!visible) return;
    tracePanel.classList.remove('open');
    tracePanel.setAttribute('aria-hidden', 'true');
    // 等收起过渡（0.25s）走完再隐藏，保留滑出动效；期间重新打开会被 open 取消
    traceCloseTimer = setTimeout(() => { tracePanel.style.display = 'none'; traceCloseTimer = null; }, 250);
    syncPopoverMask();
}
traceFab.addEventListener('click', () => {
    if (tracePanel.classList.contains('open')) closeTracePanel();
    else openTracePanel();
});
traceCloseBtn.addEventListener('click', closeTracePanel);
// 点外部走共享遮罩统一入口（见 questionsMask 的 closePopovers 绑定）

/**
 * 输入区只读态（优化单 10/11）：非归属人（原提问人只读）与 resolved 全员禁用输入区；
 * 流式回答期间发送按钮变「停止」（其余输入禁用）。
 */
function updateComposer() {
    const s = currentSession();
    const readonly = !!s && (s.status === 'resolved' || (s.owner && s.owner !== currentUser));
    const blocked = readonly || uploading;
    inputEl.disabled = blocked || streaming;
    attachBtn.disabled = blocked || streaming;
    modelBtn.disabled = blocked || streaming;
    if (modelBtn.disabled) closeModelPanel(); // 只读/流式期间面板一并收起
    // 流式中发送按钮保持可用（点击=停止），其余情况按只读/上传态禁用
    sendBtn.disabled = streaming ? false : blocked;
    sendBtn.textContent = streaming ? '停止' : '发送';
    if (readonly) {
        inputEl.placeholder = s.status === 'resolved'
            ? '会话已解决，只能查看' : '当前由 ' + displayName(s.owner) + ' 处理中，你为只读';
    } else {
        inputEl.placeholder = DEFAULT_PLACEHOLDER;
    }
}

// ---------- 右栏：消息渲染 ----------

function showWelcome() {
    msgsEl.className = 'support-messages support-empty';
    msgsEl.innerHTML = '<div><h2>智能支持</h2><p>'
        + '点击左上「新建会话」选择客户后开始提问（可附日志、截图、归档包等附件），助手会围绕所选客户，'
        + '自动检索其环境、工单、经验库与代码仓库逐步排查，并给出结论与建议。<br>'
        + '分析过程可在「分析过程」折叠块中展开查看；AI 回答可能不准确，请结合实际情况判断。</p></div>';
}

/**
 * 消息所属人标注（优化单 1）：chat_message 不落发送人，这里用每条 assistant 消息携带的
 * askUser（后端按 askId 关联 support_ask.user 透出）回填其前一条 user 消息的发送人；
 * 没有关联到 ask 的兜底按当前归属人标注（归属人是当前唯一写者）。
 */
function attributeSenders(messages) {
    for (let i = 0; i < messages.length; i++) {
        const m = messages[i];
        if (m.role === 'assistant' && m.askUser) {
            for (let j = i - 1; j >= 0; j--) {
                if (messages[j].role === 'user') {
                    messages[j].sender = m.askUser;
                    break;
                }
            }
        }
    }
    const s = currentSession();
    messages.forEach(m => {
        if (m.role === 'user' && !m.sender) {
            m.sender = s && s.owner ? s.owner : currentUser;
        }
    });
}

/** prefetched：轮询静默比对已拉到的 messages 响应，直接复用免二次请求（可选） */
async function loadMessages(id, prefetched) {
    const data = prefetched || await api('/api/support/sessions/' + id + '/messages');
    const messages = data.messages || [];
    // 记录最后一条 AI 回答所用模型：页面刷新后模型切换器默认选中它（无则回退第一个选项）
    for (let i = messages.length - 1; i >= 0; i--) {
        if (messages[i].role === 'assistant' && messages[i].model) {
            lastAnswerModel = messages[i].model;
            break;
        }
    }
    attributeSenders(messages);
    msgsEl.className = 'support-messages';
    msgsEl.innerHTML = '';
    messages.forEach(m => {
        if (m.role === 'assistant') {
            // m2 起 assistant 消息直接携带 askId（按 ask 精确关联，替代 M1 按序映射）
            appendAssistantBubble(m);
        } else {
            appendUserBubble(m);
        }
    });
    // 会话级快照：绑定客户（优化轮 Task 6，存量会话 null）与关联工单（M2 Task 4）；
    // 转派链（三期 forward-trace Task 2）随 messages 返回，刷新追踪条数据源
    if (id === currentId) {
        lastMsgCount = messages.length; // 轮询静默比对的基准
        curCustomerName = data.customerName || null;
        curLinkedTicket = data.linkedTicket || null;
        curForwardLog = data.forwardLog || [];
        renderHeader();
    }
    scrollToBottom();
    if (messages.length === 0) showWelcome();
    return messages;
}

/** 用户消息：文本经 textContent（pre-wrap），附件名渲染为芯片（可预览的点击弹窗） */
function appendUserBubble(m) {
    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-user';
    // 消息 id 挂 dataset（三期 forward-trace Task 2）：提问清单滚动定位按 DOM 气泡取位
    if (m.id != null) bubble.dataset.msgId = String(m.id);
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    // 消息所属人（优化单 1）：自己的标「我」，他人的显示姓名
    const sender = m.sender || currentUser;
    roleEl.textContent = sender === currentUser ? '我' : displayName(sender);
    if (m.created_at) {
        const timeEl = document.createElement('span');
        timeEl.className = 'support-msg-time';
        timeEl.textContent = fmtTime(m.created_at);
        roleEl.appendChild(timeEl);
    }
    bubble.appendChild(roleEl);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.textContent = m.content_md || '';
    bubble.appendChild(contentEl);
    appendAttachmentChips(bubble, m.attachments || []);
    msgsEl.appendChild(bubble);
}

/** 附件是否可点击预览（优化单 15）：图片走 lightbox，纯文本类走弹层读文本 */
function attachmentClickable(att) {
    if (!att) return false;
    if (att.source === 'images' || att.kind === 'image') return true;
    return att.kind === 'text' && PREVIEW_TEXT_EXTS.includes(extOf(att.name));
}

/** 消息附带的附件元数据 → 文件名芯片；可预览的类型高亮可点击 */
function appendAttachmentChips(bubble, attachments) {
    if (!attachments.length) return;
    const box = document.createElement('div');
    box.className = 'support-msg-atts';
    attachments.forEach(a => {
        const chip = document.createElement('span');
        chip.className = 'support-msg-att';
        if (attachmentClickable(a)) {
            chip.classList.add('support-msg-att-link');
            chip.title = '点击预览';
            chip.addEventListener('click', () => openAttachmentPreview(a));
        } else {
            chip.title = '不支持预览，请下载后查看';
        }
        chip.textContent = '📎 ' + (a.name || '附件');
        box.appendChild(chip);
    });
    bubble.appendChild(box);
}

/**
 * 附件预览（优化单 15）：图片复用 lightbox；文本类（txt/log/md/csv/json 等纯文本）
 * 弹层读文本（后端 preview 端点，≤200KB）；其他类型芯片不可点（悬停提示下载）。
 */
async function openAttachmentPreview(att) {
    if (!att) return;
    if (att.source === 'images' || att.kind === 'image') {
        openLightbox('/api/images/' + encodeURIComponent(att.name || ''));
        return;
    }
    if (!currentId) { toast('会话不存在，无法预览'); return; }
    // 附件根相对路径：{relPath|uuid}/{name}（旧数据无 relPath 时回退 uuid 目录名）
    const path = (att.relPath || att.uuid || '') + '/' + (att.name || '');
    previewTitleEl.textContent = att.name || '附件预览';
    previewContentEl.textContent = '加载中…';
    previewMask.style.display = 'flex';
    try {
        const data = await api('/api/support/sessions/' + currentId
            + '/attachments/preview?path=' + encodeURIComponent(path));
        previewContentEl.textContent = data.content || '（空文件）';
    } catch (e) {
        previewMask.style.display = 'none';
        toast('预览失败：' + e.message);
    }
}

/** 助手消息：renderMd 渲染 + 模型名标注（优化单 3）+ 时间与耗时（优化单 8）+ 三档标注 */
function appendAssistantBubble(m) {
    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-assistant';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    // AI 消息所属标识用模型名称（优化单 3）；旧数据无 model 回退「支持助手」
    roleEl.textContent = m.model || '支持助手';
    if (m.created_at) {
        const timeEl = document.createElement('span');
        timeEl.className = 'support-msg-time';
        timeEl.textContent = fmtTime(m.created_at)
            + (m.elapsedMs ? ' · 耗时 ' + fmtElapsed(m.elapsedMs) : '');
        roleEl.appendChild(timeEl);
    }
    bubble.appendChild(roleEl);
    const contentEl = document.createElement('div');
    contentEl.className = 'support-content';
    contentEl.innerHTML = renderMd(m.content_md || '');
    bubble.appendChild(contentEl);
    bubble.appendChild(buildMarkRow(m.askId || null, m.mark || null));
    msgsEl.appendChild(bubble);
    return bubble;
}

/**
 * 三档标注行：已解决 / 未解决 / 不算问题 → POST /api/support/asks/{askId}/mark。
 * 归属校验（优化轮）：仅会话当前归属人可标注且 resolved 后全禁——非归属人/终态
 * 只回显已有标注；无 askId 的旧消息只回显标注结果。
 * 防重复提交：请求进行中整行禁用（data-busy），完成后按当前档高亮。
 */
function buildMarkRow(askId, mark) {
    const row = document.createElement('div');
    row.className = 'support-mark-row';
    const operable = !!askId && canWriteCurrent();
    if (!operable) {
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

/** 「分析过程」折叠块：lines 为「第N轮 工具(参数摘要)」文本数组（流式时实时追加）；
 * streaming 为 true 时标题旁挂转圈（流式进行中），收口后的回看折叠块不带 */
function buildTraceBlock(lines, streaming) {
    const details = document.createElement('details');
    details.className = 'support-trace';
    details.open = true; // 流式进行中默认展开，收口后可手动折叠
    const summary = document.createElement('summary');
    summary.textContent = '分析过程';
    if (streaming) {
        const spinner = document.createElement('span');
        spinner.className = 'trace-spinner';
        summary.appendChild(spinner);
    }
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

/** 「正在分析…」加载占位：文字缓慢呼吸 + 三点等速跳动。
 * 首段回答内容到达时整个 contentEl 会被 renderMd 覆盖，占位随之自然消失 */
function buildLoadingContent(text) {
    const el = document.createElement('div');
    el.className = 'support-content support-content-loading';
    const t = document.createElement('span');
    t.className = 'support-loading-text';
    t.textContent = text; // 「正在分析」/「正在接续上次的回答」
    el.appendChild(t);
    const dots = document.createElement('span');
    dots.className = 'support-loading-dots';
    for (let i = 0; i < 3; i++) dots.appendChild(document.createElement('i'));
    el.appendChild(dots);
    return el;
}

function scrollToBottom() {
    // 匀速定位动画进行中不让位（终审加固）：流式跳底不与提问定位动画竞争滚动条
    if (scrollAnimId) return;
    msgsEl.scrollTop = msgsEl.scrollHeight;
}

// ---------- 附件：图片走 /api/images，其余走会话附件端点 ----------

attachBtn.addEventListener('click', () => {
    if (streaming) { toast('回答生成中，暂不能上传附件'); return; }
    if (currentId && !canWriteCurrent()) { toast('当前为只读状态，不能上传附件'); return; }
    if (!currentId) { toast('请先新建会话并选择客户，再上传附件'); return; }
    fileInput.click();
});

fileInput.addEventListener('change', async () => {
    const files = Array.from(fileInput.files || []);
    fileInput.value = ''; // 先复位，允许下次重复选择同一文件
    if (files.length === 0 || uploading) return;
    if (!currentId) { toast('请先新建会话并选择客户，再上传附件'); return; }
    uploading = true;
    updateComposer();
    try {
        for (const f of files) {
            if (isImageFile(f.name)) {
                if (f.size > 10 * 1024 * 1024) { toast('「' + f.name + '」超过 10MB，已跳过'); continue; }
                const fd = new FormData();
                fd.append('file', f);
                const r = await api('/api/images', { method: 'POST', body: fd });
                pendingFiles.push({ img: true, name: r.name, url: r.url });
            } else {
                if (f.size > 100 * 1024 * 1024) { toast('「' + f.name + '」超过 100MB，已跳过'); continue; }
                const fd = new FormData();
                fd.append('file', f);
                const r = await api('/api/support/sessions/' + currentId + '/attachments', { method: 'POST', body: fd });
                pendingFiles.push({ img: false, name: r.name, uuid: r.uuid, kind: r.kind });
            }
            renderChips();
        }
        toast('附件已上传，随下一条提问发送');
    } catch (e) {
        // 上传失败用消息流内灰色提示条（持续可见，toast 1.5s 易错过）
        appendNotice('附件上传失败：' + e.message);
        scrollToBottom();
    } finally {
        uploading = false;
        updateComposer();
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
    // 只读态（非归属人 / resolved）不允许提问
    if (currentId && !canWriteCurrent()) { toast('当前为只读状态，不能提问'); return; }
    // 优化单 5：先确认客户绑定，确认无误创建了会话才能提问（不再隐式创建空会话）
    if (!currentId) {
        openCustomerModal();
        toast('请先选择客户并创建会话');
        return;
    }

    streaming = true;
    updateComposer();

    // 图片走 /api/images 上传，提问时以 imageNames（上传返回的 name）传给后端转 AI；
    // 其他附件照旧 attachmentIds。名单发送时从 pendingFiles 现取，芯片已移除的图片不会带上
    const imageNames = pendingFiles.filter(f => f.img).map(f => f.name);
    const attachmentIds = pendingFiles.filter(f => !f.img).map(f => f.uuid);
    const chosenModel = modelOptions.length > 1 ? String(selectedModel || modelOptions[0] || '') : '';

    // 先本地渲染用户气泡与临时助手气泡
    msgsEl.className = 'support-messages';
    appendUserBubble({ content_md: question, attachments: pendingFiles.filter(f => !f.img), sender: currentUser, created_at: Date.now() });
    const keptFiles = pendingFiles.slice();
    clearPendingFiles();
    inputEl.value = '';

    const bubble = document.createElement('div');
    bubble.className = 'support-bubble support-bubble-assistant';
    const roleEl = document.createElement('div');
    roleEl.className = 'support-role';
    roleEl.textContent = chosenModel || '支持助手'; // 本次使用的模型名（收口后以落库 model 为准）
    bubble.appendChild(roleEl);
    const traceBlock = buildTraceBlock([], true);
    bubble.appendChild(traceBlock);
    const contentEl = buildLoadingContent('正在分析');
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
        const body = { question: question, attachmentIds: attachmentIds, imageNames: imageNames };
        if (chosenModel) body.model = chosenModel; // per-ask 模型切换（优化单 3）
        data = await api('/api/support/sessions/' + currentId + '/ask', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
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

/**
 * 停止按钮（优化单 12）：流式回答期间点击发送位（已变「停止」）→ POST cancel，
 * agent 循环在下一个检查点收口（中间证据缓存待续问注入），SSE 会随后收到 done。
 */
async function cancelAsk() {
    if (!curAsk || !curAsk.askId) return;
    try {
        await api('/api/support/asks/' + curAsk.askId + '/cancel', { method: 'POST' });
        toast('已请求中断，AI 将在当前步骤结束后停止');
    } catch (e) {
        toast('中断失败：' + e.message);
    }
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
    updateComposer();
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
        // 接回哨兵标记：本流收到过事件（resumeStream 的 5 秒哨兵据此放行）
        if (curAsk && curAsk.askId === askId) curAsk.gotEvent = true;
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

/** 正常收口：清 pending → 刷新会话列表与消息（模型名/耗时/标注回显）→ 把分析过程折叠块挂回最后一条回答 */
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
    if (resumeSentinel) { clearTimeout(resumeSentinel); resumeSentinel = null; }
    if (!keepPending) clearPending();
    curAsk = null;
    streaming = false;
    doneSeen = true;
    updateComposer();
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
    const traceBlock = buildTraceBlock([], true);
    bubble.appendChild(traceBlock);
    const contentEl = buildLoadingContent('正在接续上次的回答');
    bubble.appendChild(contentEl);
    msgsEl.appendChild(bubble);
    scrollToBottom();
    curAsk = {
        // since 从 0 起：接回走全量回放（SseHub 每 askId 缓冲 1000 条/2 小时），
        // 重放 status 行与 content 增量重建完整直播画面——assistant 未落库前消息流里
        // 本来没有它，不会与已落库消息重复；流式中途断线重连（onerror）才用最新 since 续传
        askId: pending.askId, sessionId: pending.sessionId, since: 0,
        round: 0, acc: '', traceLines: [], bubble: bubble, contentEl: contentEl,
        traceBlock: traceBlock, traceBody: traceBlock.querySelector('.support-trace-body'),
        gotEvent: false
    };
    streaming = true;
    updateComposer();
    // 5 秒哨兵（生产冒烟缺陷修复，双保险）：SSE 缓冲 2h TTL，后端已在订阅缺终止事件时
    // 补发合成 done；这里兜极端场景（旧页面缓存的后端/网络异常导致合成 done 也没到）——
    // 接回后 5s 内未收到任何事件且未 done，视为 ask 已完结：清 pending、退出 streaming 态、
    // 刷新消息列表（答案若已收口则已落库，不再显示「分析中…」）
    resumeSentinel = setTimeout(() => {
        resumeSentinel = null;
        if (curAsk && curAsk.askId === pending.askId && !curAsk.gotEvent && !doneSeen) {
            cleanupStream();
            loadMessages(pending.sessionId).catch(() => {});
        }
    }, 5000);
    connectEvents(pending.askId, 0);
}

// ---------- 转派（优化单 9）：个人 / 项目组 二选一 ----------

/** 打开转派弹层：个人候选 = 全量账号姓名映射排除自己；项目组 = /api/project-groups 列表 */
async function openForwardModal() {
    forwardType = 'user';
    forwardSelected = null;
    forwardQ.value = '';
    forwardConfirmBtn.disabled = true;
    forwardErrorEl.style.display = 'none'; // 清上次内联错误
    document.querySelectorAll('input[name="forward-type"]').forEach(r => { r.checked = r.value === 'user'; });
    forwardMask.style.display = 'flex';
    forwardData = { users: [], groups: [] };
    renderForwardList();
    // 个人候选：账号→姓名映射（排除自己，后端也拦自转派）；打开时现拉一次最新映射，
    // 避免init 的异步映射尚未返回或期间有新账号登录导致列表缺失/显示账号兜底
    try {
        userNames = await api('/api/support/users/names') || {};
    } catch (e) { /* 拉取失败用 init 时的缓存 */ }
    const users = Object.keys(userNames)
        .filter(u => u !== currentUser)
        .map(u => ({ user: u, name: userNames[u] }));
    forwardData.users = users;
    try {
        const data = await api('/api/project-groups');
        forwardData.groups = (data && data.groups) || [];
    } catch (e) {
        forwardData.groups = [];
    }
    renderForwardList();
}

/** 转派候选列表：按类型 + 关键词过滤，点击勾选 */
function renderForwardList() {
    forwardListEl.innerHTML = '';
    const kw = forwardQ.value.trim().toLowerCase();
    let rows;
    if (forwardType === 'user') {
        rows = forwardData.users.filter(u => {
            if (!kw) return true;
            return String(u.name || '').toLowerCase().includes(kw)
                || String(u.user || '').toLowerCase().includes(kw);
        }).map(u => ({
            type: 'user', value: u.user, name: u.name || u.user,
            sub: u.user === u.name ? '' : u.user
        }));
    } else {
        rows = forwardData.groups.filter(g => {
            if (!kw) return true;
            return String(g.name || '').toLowerCase().includes(kw);
        }).map(g => {
            const members = g.members || [];
            const priority = members.find(m => m && Number(m.isPriority) === 1);
            return {
                type: 'group', value: g.id, name: g.name || ('项目组 #' + g.id),
                sub: members.length === 0 ? '无成员'
                    : ('' + members.length + ' 人 · 优先接收人：' + (priority ? (priority.name || priority.user) : '未设置'))
            };
        });
    }
    if (rows.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'customer-empty';
        tip.textContent = forwardType === 'user'
            ? '暂无可转派的其他账号（同事需先登录过系统）'
            : '暂无项目组，可到「项目组设置」维护';
        forwardListEl.appendChild(tip);
        return;
    }
    rows.forEach(r => {
        const row = document.createElement('div');
        row.className = 'forward-item' + (forwardSelected
            && forwardSelected.type === r.type && forwardSelected.value === r.value ? ' selected' : '');
        const nameEl = document.createElement('span');
        nameEl.className = 'forward-item-name';
        nameEl.textContent = r.name;
        row.appendChild(nameEl);
        if (r.sub) {
            const subEl = document.createElement('span');
            subEl.className = 'forward-item-sub';
            subEl.textContent = r.sub;
            row.appendChild(subEl);
        }
        row.addEventListener('click', () => {
            forwardSelected = r;
            forwardConfirmBtn.disabled = false;
            renderForwardList();
        });
        forwardListEl.appendChild(row);
    });
}

// 类型单选与搜索
document.querySelectorAll('input[name="forward-type"]').forEach(radio => {
    radio.addEventListener('change', () => {
        forwardType = radio.value;
        forwardSelected = null;
        forwardConfirmBtn.disabled = true;
        renderForwardList();
    });
});
forwardQ.addEventListener('input', renderForwardList);

/**
 * 转派/转回成功后的强制重渲染（三期 forward-trace Task 2，修 T1 缺陷：
 * 成功后页面仍按旧归属渲染、可操作）。一次性做三件事：
 * ① 重拉会话列表（status/owner 缓存刷新，触发 30s 轮询快照重建）；
 * ② 立即重渲染头部/按钮可见性/输入区只读态——不等轮询，操作者转回后自己
 *    当场变只读（提示条「当前由 xx 处理中」）；提交者侧下次进入自然为 owner 态；
 * ③ 强制重拉消息：消息区与转派追踪条（forwardLog 随 messages 返回）同步新归属。
 */
async function refreshAfterForward() {
    await loadSessions();
    renderHeader();
    await refreshCurrentMessages(true);
}

/** 确认转派：POST forward {targetUser} 或 {groupId}，成功后头部与列表自动刷新 */
forwardConfirmBtn.addEventListener('click', async () => {
    if (!forwardSelected || !currentId) return;
    forwardConfirmBtn.disabled = true;
    try {
        const body = forwardSelected.type === 'user'
            ? { targetUser: forwardSelected.value }
            : { groupId: forwardSelected.value };
        const data = await api('/api/support/sessions/' + currentId + '/forward', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        forwardMask.style.display = 'none';
        toast('已转派给 ' + (data.ownerName || forwardSelected.name));
        // 强制重渲染（三期 forward-trace Task 2）：操作者立即变只读态，追踪条同步
        await refreshAfterForward();
    } catch (e) {
        // 校验错误（如「不能转派给自己」/组无优先接收人）在弹层内红字内联显示
        forwardErrorEl.textContent = '转派失败：' + e.message;
        forwardErrorEl.style.display = 'block';
        forwardConfirmBtn.disabled = false;
    }
});

// ---------- 左栏宽度（冒烟六轮）：默认恒定 230px + 拖拽调宽，持久化 localStorage ----------
// 只影响本页左栏：flex-basis 锁定宽度（配合 overflow:hidden），任何长内容都不撑变栏宽；
// 右缘手柄 mousedown/mousemove/mouseup 标准拖拽，下限=默认宽度，上限留足对话区。

const SIDE_W_KEY = 'odyssey.support.sideWidth';
const SIDE_W_DEFAULT = 230;   // 默认宽度（与原视觉一致的 px 值），同时是拖拽下限
const SIDE_W_MIN = 230;
function sideWidthMax() {
    // 上限：不超过内容区合理范围（至少给对话区留 360px）
    return Math.max(SIDE_W_MIN, window.innerWidth - 360);
}
function applySideWidth(px) {
    sideEl.style.flexBasis = Math.round(px) + 'px';
}
function initSideWidth() {
    let w = Number(localStorage.getItem(SIDE_W_KEY));
    if (!w || !isFinite(w)) w = SIDE_W_DEFAULT;
    applySideWidth(Math.min(Math.max(w, SIDE_W_MIN), sideWidthMax()));
}
let sideDragging = false;
let sideDragStartX = 0;
let sideDragStartW = 0;
resizerEl.addEventListener('mousedown', e => {
    e.preventDefault();
    sideDragging = true;
    sideDragStartX = e.clientX;
    sideDragStartW = sideEl.getBoundingClientRect().width;
    resizerEl.classList.add('active');
    document.body.style.userSelect = 'none'; // 拖动中禁用文本选中
});
document.addEventListener('mousemove', e => {
    if (!sideDragging) return;
    applySideWidth(Math.min(Math.max(sideDragStartW + (e.clientX - sideDragStartX), SIDE_W_MIN), sideWidthMax()));
});
document.addEventListener('mouseup', () => {
    if (!sideDragging) return;
    sideDragging = false;
    resizerEl.classList.remove('active');
    document.body.style.userSelect = '';
    try {
        localStorage.setItem(SIDE_W_KEY, String(Math.round(sideEl.getBoundingClientRect().width)));
    } catch (err) { /* 存储失败不影响本次会话内生效 */ }
});
resizerEl.addEventListener('dblclick', () => { // 双击手柄恢复默认宽度（手柄 title 有说明）
    applySideWidth(SIDE_W_DEFAULT);
    try { localStorage.setItem(SIDE_W_KEY, String(SIDE_W_DEFAULT)); } catch (err) { /* 忽略 */ }
});
initSideWidth();

// ---------- 会话状态操作：改名 / 标记解决 / 草稿 / 回填 ----------

/** 改名入口（优化单 4）：prompt 输入 → POST rename（≤30 字）→ 刷新列表与头部 */
renameBtn.addEventListener('click', async () => {
    const s = currentSession();
    if (!s) return;
    const title = prompt('修改会话名称（30 字以内）', s.title || '');
    if (title === null) return; // 取消
    const t = title.trim();
    if (!t) { toast('标题不能为空'); return; }
    if (t.length > 30) { toast('标题不能超过 30 字'); return; }
    renameBtn.disabled = true;
    try {
        await api('/api/support/sessions/' + currentId + '/rename', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ title: t })
        });
        s.title = t;
        toast('已改名');
        renderSessions();
        renderHeader();
    } catch (e) {
        toast('改名失败：' + e.message);
    } finally {
        renameBtn.disabled = false;
    }
});

/** 标记解决：同步调 AI 提炼知识（可能数秒），按钮 loading 态防重复点击 */
resolveBtn.addEventListener('click', async () => {
    if (!currentId || resolving) return;
    if (!(await appConfirm('确认标记该会话已解决？标记后将由 AI 自动提炼排查知识（可能需要数秒），且所有人变为只读。'))) return;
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
            // AI 提炼失败不阻断终态：消息流内灰色提示条（持续可见）指引手动编辑
            appendNotice('已标记解决，但 AI 提炼失败：' + data.knowledgeError
                + '。请到「排查知识」页手动编辑沉淀内容。');
            scrollToBottom();
        } else {
            toast('已标记解决');
        }
    } catch (e) {
        appendNotice('标记解决失败：' + e.message);
        scrollToBottom();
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
        toast('生成草稿失败：' + e.message);
    } finally {
        draftBtn.disabled = false;
    }
});

draftCopyBtn.addEventListener('click', () => { if (curDraft) copyText(curDraft); });
draftCloseBtn.addEventListener('click', () => { draftMask.style.display = 'none'; });
draftMask.addEventListener('click', e => { if (e.target === draftMask) draftMask.style.display = 'none'; });

/** 回填关联工单号：后端校验存在（400=无效/不存在），成功后局部刷新头部关联徽标 */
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
        // 关联徽标在头部：本地置最小快照 + renderHeader 局部更新即可。
        // 流式期间不动消息区（直播气泡未落库，重渲染会丢失直播画面）——
        // 流式结束 finishStream → loadMessages 会带回完整 linkedTicket 快照
        curLinkedTicket = { number: raw, name: null, status_name: null, customer_name: null };
        renderHeader();
    } catch (e) {
        toast('回填失败：' + e.message);
    } finally {
        linkTicketBtn.disabled = false;
    }
});
ticketNoEl.addEventListener('keydown', e => {
    if (e.key === 'Enter') { e.preventDefault(); linkTicketBtn.click(); }
});

// ---------- 模型切换（优化单 3） ----------

async function loadModelOptions() {
    try {
        const data = await api('/api/support/model-options');
        modelOptions = (data && data.options) || [];
    } catch (e) {
        modelOptions = [];
    }
    renderModelSelect();
}

/**
 * 单选项（仅全局模型）时隐藏切换器，多选项才显示。
 * options 在 init 时一次拉取缓存（modelOptions），面板 DOM 仅在本函数调用时静态构建——
 * 点击只切换显隐，无逐次重建 DOM / 同步请求。自绘面板替代原生 select：
 * Windows 下原生下拉渲染不可控且没有逐选项描述位（冒烟五轮，参照 MES 弹层模式：
 * 点外部 / Esc 收起，aria-expanded 同步）。
 */
function renderModelSelect() {
    modelPanel.innerHTML = '';
    if (modelOptions.length <= 1) {
        modelWrap.style.display = 'none';
        closeModelPanel();
        return;
    }
    // 默认/兜底选中第一个选项（与后端 allowed 集合口径一致）
    if (!selectedModel || !modelOptions.includes(selectedModel)) {
        // 刷新后恢复：优先取上次 AI 回答所用模型；不在可选列表/历史无记录时回退第一个
        selectedModel = modelOptions.includes(lastAnswerModel) ? lastAnswerModel : modelOptions[0];
    }
    modelOptions.forEach(m => {
        const row = document.createElement('div');
        row.className = 'support-model-option' + (m === selectedModel ? ' selected' : '');
        row.setAttribute('role', 'option');
        row.setAttribute('aria-selected', m === selectedModel ? 'true' : 'false');
        const nameEl = document.createElement('div');
        nameEl.className = 'support-model-name';
        nameEl.textContent = m;
        row.appendChild(nameEl);
        const hint = modelHint(m);
        if (hint) {
            // 特点描述常显两行（不依赖 hover；未知模型只显示模型名一行）
            const hintEl = document.createElement('div');
            hintEl.className = 'support-model-hint';
            hintEl.textContent = hint;
            row.appendChild(hintEl);
        }
        row.addEventListener('click', () => {
            selectedModel = m;
            closeModelPanel();
            renderModelSelect(); // options 未变，纯本地重画高亮（选项个位数，开销可忽略）
        });
        modelPanel.appendChild(row);
    });
    modelWrap.style.display = '';
    modelLabel.textContent = selectedModel;
}

/** 面板显隐（照 MES toggleBranchPop 模式：force 可选，aria-expanded 同步） */
function toggleModelPanel(force) {
    const show = typeof force === 'boolean' ? force : modelPanel.style.display === 'none';
    if (show && modelBtn.disabled) return;
    modelPanel.style.display = show ? 'block' : 'none';
    modelBtn.setAttribute('aria-expanded', show ? 'true' : 'false');
}
function closeModelPanel() { toggleModelPanel(false); }

modelBtn.addEventListener('click', e => {
    e.stopPropagation(); // 防止紧随其后的「点外部收起」监听立即把它关掉
    toggleModelPanel();
});
// 点外部收起：面板/按钮之外的任意点击
document.addEventListener('click', e => {
    if (modelPanel.style.display !== 'none' && !modelWrap.contains(e.target)) {
        closeModelPanel();
    }
});
// Esc 收起
document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && modelPanel.style.display !== 'none') {
        closeModelPanel();
        e.stopPropagation();
    }
});

// ---------- 提问清单：右下角悬浮按钮 + 右侧抽屉 + 匀速滚动定位（三期 forward-trace Task 2） ----------

/**
 * 抽屉清单：从当前消息区 DOM 现取全部 user 气泡（含直播中新发出的），
 * 渲染「序号 + 截断 40 字」条目，完整提问文字挂 title 悬停可见。
 * 文字一律 textContent（提问为用户可控内容，XSS 防线）。
 */
function renderQuestionList() {
    questionsListEl.innerHTML = '';
    const bubbles = Array.from(msgsEl.querySelectorAll('.support-bubble-user'));
    if (bubbles.length === 0) {
        const tip = document.createElement('div');
        tip.className = 'support-q-empty';
        tip.textContent = '本会话暂无提问';
        questionsListEl.appendChild(tip);
        return bubbles;
    }
    bubbles.forEach((bubble, i) => {
        const contentEl = bubble.querySelector('.support-content');
        const plain = (contentEl ? contentEl.textContent : '').replace(/\s+/g, ' ').trim();
        // 提问者姓名 + 提问时间（冒烟调整）：从气泡角色行提取——首文本节点=发送人
        // （「我」或姓名），.support-msg-time=已格式化的北京时间
        const roleEl = bubble.querySelector('.support-role');
        const sender = roleEl && roleEl.firstChild ? roleEl.firstChild.textContent.trim() : '';
        const timeEl = bubble.querySelector('.support-msg-time');
        const timeText = timeEl ? timeEl.textContent : '';
        const item = document.createElement('div');
        item.className = 'support-q-item';
        item.title = (sender ? sender + ' · ' : '') + (timeText ? timeText + ' · ' : '') + plain;
        const meta = document.createElement('div');
        meta.className = 'support-q-meta';
        const idx = document.createElement('span');
        idx.className = 'support-q-idx';
        idx.textContent = (i + 1) + '.';
        meta.appendChild(idx);
        if (sender) {
            const senderEl = document.createElement('span');
            senderEl.className = 'support-q-sender';
            senderEl.textContent = sender;
            meta.appendChild(senderEl);
        }
        if (timeText) {
            const time = document.createElement('span');
            time.className = 'support-q-time';
            time.textContent = timeText;
            meta.appendChild(time);
        }
        item.appendChild(meta);
        const text = document.createElement('span');
        text.textContent = plain.length > 40 ? plain.substring(0, 40) + '…' : (plain || '（空）');
        item.appendChild(text);
        item.addEventListener('click', () => {
            // 轮询等场景消息区已重建（气泡节点游离）：现重渲染清单再等用户点击
            if (!bubble.isConnected) { renderQuestionList(); return; }
            scrollToBubble(bubble);
        });
        questionsListEl.appendChild(item);
    });
    return bubbles;
}

/** 取消进行中的匀速滚动动画（再次点击条目/用户手动滚动/收起抽屉时调用） */
function cancelScrollAnim() {
    if (scrollAnimId) {
        cancelAnimationFrame(scrollAnimId);
        scrollAnimId = null;
    }
}

/**
 * 消息区滚动到指定气泡（冒烟调整）：requestAnimationFrame easeInQuad 缓动
 * （t²线性加速，非 scrollTo 瞬跳），时长 = clamp(距离/速度, 400ms, 1000ms)，
 * 速度 2px/ms（比初版整体更快）；滚动中再次点击其他条目先取消前一段动画防叠加，
 * 用户手动滚动（滚轮/触摸）也让位。仅写 scrollTop，不改消息区 DOM，不破坏直播接回。
 */
function scrollToBubble(bubble) {
    const msgsRect = msgsEl.getBoundingClientRect();
    const r = bubble.getBoundingClientRect();
    const target = msgsEl.scrollTop + (r.top - msgsRect.top);
    cancelScrollAnim();
    const start = msgsEl.scrollTop;
    const dist = target - start;
    if (Math.abs(dist) < 2) return; // 已在目标位
    const duration = Math.min(1000, Math.max(400, Math.abs(dist) / 2));
    const t0 = performance.now();
    const step = now => {
        const t = Math.min(1, (now - t0) / duration);
        msgsEl.scrollTop = start + dist * t * t; // easeInQuad：起步慢、线性加速
        scrollAnimId = t < 1 ? requestAnimationFrame(step) : null;
    };
    scrollAnimId = requestAnimationFrame(step);
}

/** 打开抽屉：现渲染清单（打开瞬间消息区 DOM 即最新），滑入 + 共享遮罩拦截点外部 */
function openQuestionsDrawer() {
    closeTracePanel(); // 连贯切换：已开的转派抽屉平滑滑出，共享遮罩保持不闪
    renderQuestionList();
    questionsDrawer.classList.add('open');
    questionsDrawer.setAttribute('aria-hidden', 'false');
    syncPopoverMask();
}
/** 收起抽屉：滑出 + 共享遮罩同步。不取消进行中的滚动动画（冒烟调整 bug 修复：
 * 关抽屉不应打断定位——动画继续到目标位，只有再次点击条目/手动滚动才取消） */
function closeQuestionsDrawer() {
    if (!questionsDrawer.classList.contains('open')) return;
    questionsDrawer.classList.remove('open');
    questionsDrawer.setAttribute('aria-hidden', 'true');
    syncPopoverMask();
}

questionsFab.addEventListener('click', () => {
    if (questionsDrawer.classList.contains('open')) closeQuestionsDrawer();
    else openQuestionsDrawer();
});
questionsCloseBtn.addEventListener('click', closeQuestionsDrawer);
// 共享遮罩点外部：统一收起全部悬浮层（两抽屉 + 转回确认浮层）
questionsMask.addEventListener('click', closePopovers);
// Esc 统一收起（与点外部同行为；转回请求进行中浮层由 forwardBackBusy 守卫不关）
document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && (questionsDrawer.classList.contains('open')
            || tracePanel.classList.contains('open')
            || forwardBackPop.style.display === 'block')) {
        closePopovers();
        e.stopPropagation();
    }
});
// 用户手动滚动（滚轮/触摸）立即让位：取消动画，避免与用户抢滚动条
msgsEl.addEventListener('wheel', cancelScrollAnim, { passive: true });
msgsEl.addEventListener('touchstart', cancelScrollAnim, { passive: true });

// ---------- 事件绑定与初始化 ----------

// 发送按钮双语义：平时发送，流式期间变「停止」（优化单 12）
sendBtn.addEventListener('click', () => {
    if (streaming) { cancelAsk(); return; }
    send();
});
inputEl.addEventListener('keydown', e => {
    // Enter 发送、Shift+Enter 换行
    if (e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        if (!sendBtn.disabled) send();
    }
});

document.getElementById('support-new').addEventListener('click', () => {
    // 新建会话切走正在流式的旧会话：保留 pending，切回时可接回直播
    if (streaming) cleanupStream(true);
    openCustomerModal();
});

// 弹层关闭与遮罩点击
document.getElementById('customer-close').addEventListener('click', () => { customerMask.style.display = 'none'; });
customerMask.addEventListener('click', e => { if (e.target === customerMask) customerMask.style.display = 'none'; });
document.getElementById('forward-close').addEventListener('click', () => { forwardMask.style.display = 'none'; });
forwardMask.addEventListener('click', e => { if (e.target === forwardMask) forwardMask.style.display = 'none'; });
document.getElementById('preview-close').addEventListener('click', () => { previewMask.style.display = 'none'; });
previewMask.addEventListener('click', e => { if (e.target === previewMask) previewMask.style.display = 'none'; });

forwardBtn.addEventListener('click', openForwardModal);

/**
 * 「转回提交者」确认浮层（三期 forward-trace Task 2）：点击按钮 → 按钮位置弹小型
 * 确认浮层（视觉对齐转派弹层，含取消/确认，不用原生 confirm），确认才
 * POST forward {targetUser: created_by}（后端天然支持，仅挡自转派）。
 * 点外部 / Esc / 取消均可收起；请求进行中暂禁关闭（失败红字还在浮层里，不能丢）。
 */
function openForwardBackPop() {
    const s = currentSession();
    if (!s || !s.created_by || s.created_by === currentUser) return;
    forwardBackPopText.textContent = '确认把该会话转回给提交者 ' + displayName(s.created_by)
        + '？转回后你将变为只读，由其继续处理。';
    forwardBackPopErrorEl.style.display = 'none';
    forwardBackConfirmBtn.disabled = false;
    forwardBackPop.style.display = 'block';
    // 定位：按钮正下方右对齐；放不下时翻到按钮上方，左右防溢出视口
    const r = forwardBackBtn.getBoundingClientRect();
    const pw = forwardBackPop.offsetWidth;
    const ph = forwardBackPop.offsetHeight;
    forwardBackPop.style.left = Math.max(8, Math.min(r.right - pw, window.innerWidth - pw - 8)) + 'px';
    let top = r.bottom + 6;
    if (top + ph > window.innerHeight - 8) top = Math.max(8, r.top - ph - 6);
    forwardBackPop.style.top = top + 'px';
    document.addEventListener('mousedown', forwardBackOutside);
    document.addEventListener('keydown', forwardBackEsc);
}
function closeForwardBackPop() {
    if (forwardBackBusy) return; // 转回请求进行中不关浮层：失败提示仍在里面
    forwardBackPop.style.display = 'none';
    document.removeEventListener('mousedown', forwardBackOutside);
    document.removeEventListener('keydown', forwardBackEsc);
}
function forwardBackOutside(e) {
    if (!forwardBackPop.contains(e.target) && !forwardBackBtn.contains(e.target)) {
        closeForwardBackPop();
    }
}
function forwardBackEsc(e) {
    if (e.key === 'Escape') {
        closeForwardBackPop();
        e.stopPropagation();
    }
}

forwardBackBtn.addEventListener('click', openForwardBackPop);
forwardBackCancelBtn.addEventListener('click', closeForwardBackPop);

forwardBackConfirmBtn.addEventListener('click', async () => {
    const s = currentSession();
    if (!s || !s.created_by || s.created_by === currentUser) { closeForwardBackPop(); return; }
    forwardBackConfirmBtn.disabled = true;
    forwardBackPopErrorEl.style.display = 'none';
    forwardBackBusy = true;
    try {
        const data = await api('/api/support/sessions/' + currentId + '/forward', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ targetUser: s.created_by })
        });
        forwardBackBusy = false;
        closeForwardBackPop();
        toast('已转回给 ' + (data.ownerName || displayName(s.created_by)));
        // 强制重渲染（三期 forward-trace Task 2）：操作者当场变只读态，追踪条同步
        await refreshAfterForward();
    } catch (e) {
        forwardBackBusy = false;
        // 失败在浮层内红字内联显示（同转派弹层口径），浮层保持打开供重试/取消
        forwardBackPopErrorEl.textContent = '转回失败：' + e.message;
        forwardBackPopErrorEl.style.display = 'block';
        forwardBackConfirmBtn.disabled = false;
    }
});

(async function init() {
    // 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
    if (!(await guardPage())) return;
    // 当前登录账号（消息所属人/只读态/转派候选排除自己都要用；失败不阻塞主流程）
    try {
        const me = await api('/api/auth/me');
        currentUser = me ? me.user : null;
    } catch (e) { /* 未登录：api() 已统一跳登录页 */ }
    // 姓名映射与模型选项：异步加载，不阻塞会话列表渲染；
    // 映射可能晚于首屏消息/头部渲染到达，到达后补刷一次，避免消息发送人与
    // 转派提示先显示账号兜底（冒烟反馈 4）
    api('/api/support/users/names').then(map => {
        userNames = map || {};
        renderHeader();
        if (currentId && !streaming && lastMsgCount > 0) refreshCurrentMessages(true);
    }).catch(() => { /* 失败按账号回显 */ });
    loadModelOptions();
    try {
        await loadSessions();
    } catch (e) {
        appendNotice('加载会话失败：' + e.message);
        return;
    }
    renderHeader();
    // 30s 轮询会话列表（优化单 7）：状态 diff 自动刷新列表/头部/提示条 + 红点校正
    setInterval(() => { loadSessions().catch(() => { /* 瞬时失败保留下次重试 */ }); }, 30000);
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
