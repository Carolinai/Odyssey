// 支持看板：智能支持问答统计（M3 Task 6）。五组区块：流量 / 效果 / 转化 / 分布 / 消耗，
// 外加热门问题主题（AI 聚类，手动重聚类后按 taskId 轮询进度，照 ticket-reports.js 模式）。
// 照 ticket-dashboard.js 既有模式：fetch 封装用 common.js 的 api()、echarts init/resize、
// 日期参数拼成毫秒时间戳（UTC+8 语义）。色板与工单看板一致：蓝 #2a78d6 / 橙 #eb6834。
// 口径约定：后端比率分母为 0 时返回 null，前端一律显示「—」。

const C = {
    s1: '#2a78d6',      // 系列1：提问 / 输入 token / 单系列条形
    s2: '#eb6834',      // 系列2：有结论 / 输出 token
    grid: '#e1e0d9',    // 网格细线（实线）
    axis: '#898781',    // 轴标签（弱化）
    ink: '#0b0b0b',     // 主文字
    ink2: '#52514e'     // 次文字（数值标签用文字色，不用系列色）
};

// 会话状态（M2.1 状态机）→ 中文标签；未知取值回显原始值
const STATUS_LABEL = { open: '开放中', forwarded: '已转派', resolved: '已解决' };

const charts = {};        // 图表实例按容器 id 存放
let granularity = 'day';  // 趋势粒度：day / week
let pollTimer = null;     // 重聚类任务轮询定时器
let userNames = {};       // 账号 → 中文姓名（提问人下拉展示用，缺失回显账号）

const el = id => document.getElementById(id);

// ---------- 筛选参数（四个维度传给全部统计端点） ----------

function filterParams() {
    const p = {};
    const from = el('f-from').value;
    const to = el('f-to').value;
    // 日期 → 毫秒时间戳（与工单看板同口径：起止按 UTC+8 的 00:00:00 / 23:59:59）
    if (from) p.from = new Date(from + 'T00:00:00+08:00').getTime();
    if (to) p.to = new Date(to + 'T23:59:59+08:00').getTime();
    const user = el('f-user').value;
    const customer = el('f-customer').value;
    const product = el('f-product').value;
    // 提问人筛选值为账号（options 端点口径），下拉显示中文姓名
    if (user) p.user = user;
    if (customer) p.customer = customer;
    if (product) p.product = product;
    return p;
}

function qs(params) {
    return Object.keys(params).map(k => k + '=' + encodeURIComponent(params[k])).join('&');
}

// 快捷时间按钮：mode = 7d / 30d / 90d（本地 UTC+8 语义，起点为 N 天前的 0 点）
function presetRange(mode) {
    const fmt = d => {
        const p = n => String(n).padStart(2, '0');
        return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
    };
    const days = { '7d': 7, '30d': 30, '90d': 90 }[mode];
    const today = new Date();
    const from = new Date(Date.now() - (days - 1) * 86400000);
    el('f-from').value = fmt(from);
    el('f-to').value = fmt(today);
    loadAll();
}

// ---------- 筛选下拉选项 ----------

async function loadOptions() {
    try {
        const opts = await api('/api/support/stats/options');
        // customers / products 为字符串数组，直接铺 option
        [['f-customer', opts.customers], ['f-product', opts.products]].forEach(([id, items]) => {
            (items || []).forEach(v => {
                const opt = document.createElement('option');
                opt.value = v;
                opt.textContent = v;
                el(id).appendChild(opt);
            });
        });
        // 提问人下拉：值为账号（筛选口径），显示中文姓名（映射缺失回显账号）
        try {
            userNames = (await api('/api/support/users/names')) || {};
        } catch (e) { userNames = {}; /* 姓名映射失败不阻塞，回显账号 */ }
        (opts.users || []).forEach(u => {
            const opt = document.createElement('option');
            opt.value = u;
            opt.textContent = userNames[u] || u;
            el('f-user').appendChild(opt);
        });
    } catch (e) { /* 选项加载失败不阻塞页面，筛选留空即可 */ }
}

// ---------- 数据加载（四个统计端点各自容错，互不拖垮） ----------

function loadAll() {
    loadOverview();
    loadTransform();
    loadDistribution();
    loadConsumption();
    // 热门主题为 AI 聚类结果（30 天窗口，与筛选条件无关），仅页面加载/重聚类后刷新
}

/** 流量 + 效果 + 趋势（overview 端点；会话数 tile 由 transform 端点填） */
async function loadOverview() {
    try {
        const params = filterParams();
        params.granularity = granularity;
        const d = await api('/api/support/stats/overview?' + qs(params));
        renderOverview(d);
    } catch (e) {
        toast('流量/效果数据加载失败：' + e.message);
    }
}

/** 转化（transform 端点）：会话数 tile + 转化 tiles + 状态分布图 */
async function loadTransform() {
    try {
        const d = await api('/api/support/stats/transform?' + qs(filterParams()));
        el('st-sessions').textContent = fmtNum(d.totalSessions);
        el('st-escalate').textContent = pct(d.escalateRate);
        el('st-ticket').textContent = pct(d.ticketRate);
        renderStatusDist(d.statusDist || []);
    } catch (e) {
        toast('转化数据加载失败：' + e.message);
    }
}

/** 分布（distribution 端点）：提问人 / 客户 / 产品线三张条形图 */
async function loadDistribution() {
    try {
        const d = await api('/api/support/stats/distribution?' + qs(filterParams()));
        renderRankBars('chart-by-user', d.byUser || []);
        renderRankBars('chart-by-customer', d.byCustomer || []);
        renderRankBars('chart-by-product', d.byProduct || []);
    } catch (e) {
        toast('分布数据加载失败：' + e.message);
    }
}

/** 消耗（consumption 端点）：按人 / 按模型两张 token 堆叠条形图 */
async function loadConsumption() {
    try {
        const d = await api('/api/support/stats/consumption?' + qs(filterParams()));
        renderTokenBars('chart-token-user', d.byUserToken || [], 'name');
        renderTokenBars('chart-token-model', d.byModel || [], 'model');
    } catch (e) {
        toast('消耗数据加载失败：' + e.message);
    }
}

// ---------- 渲染：tiles 与图表 ----------

function fmtNum(v) { return v == null ? '—' : String(v); }

/** 比率（0–1 小数）→ 百分比文案；null（分母 0）显示「—」 */
function pct(v) { return v == null ? '—' : (v * 100).toFixed(1) + '%'; }

/** 毫秒时长 → 人话（<1h 分钟 / <1d 小时 / 其余天，1 位小数），照工单看板 fmtDur */
function fmtDur(ms) {
    if (ms == null || ms < 0) return '—';
    if (ms < 3600000) return Math.max(1, Math.round(ms / 60000)) + ' 分钟';
    if (ms < 86400000) return (ms / 3600000).toFixed(1) + ' 小时';
    return (ms / 86400000).toFixed(1) + ' 天';
}

/** token 大数 → 万单位文案（标签/轴用），数值本身仍是原值 */
function fmtToken(v) { return v >= 10000 ? (v / 10000).toFixed(1) + '万' : String(v); }

function renderOverview(d) {
    // 流量 tiles（会话数在 loadTransform 里填）
    el('st-asks').textContent = fmtNum(d.totalAsks);
    el('st-ask-users').textContent = fmtNum(d.askUsers);
    el('st-active-users').textContent = fmtNum(d.activeUsers);
    // 效果 tiles：比率 null 显示「—」；平均耗时转秒/分可读格式
    el('st-conclusion').textContent = pct(d.conclusionRate);
    el('st-resolve').textContent = pct(d.resolveRate);
    el('st-rounds').textContent = d.avgRounds == null ? '—' : d.avgRounds.toFixed(1);
    el('st-elapsed').textContent = fmtDur(d.avgElapsedMs);
    el('st-ai-rate').textContent = pct(d.aiCallSuccessRate);
    renderTrend(d.trend || []);
}

/** 提问趋势双线（提问 / 有结论，同一单位同一轴，不做双轴），粒度随日/周切换 */
function renderTrend(trend) {
    const chart = getChart('chart-trend');
    const buckets = trend.map(t => t.bucket);
    chart.setOption({
        color: [C.s1, C.s2],
        legend: { top: 0, left: 'center', icon: 'roundRect', itemWidth: 14, itemHeight: 4,
                  textStyle: { color: C.ink2 } },
        grid: { left: 8, right: 16, top: 32, bottom: 8, containLabel: true },
        tooltip: { trigger: 'axis', axisPointer: { type: 'line', lineStyle: { color: C.axis } } },
        xAxis: Object.assign({ type: 'category', data: buckets, boundaryGap: false,
            axisLabel: { color: C.axis, rotate: buckets.length > 18 ? 45 : 0 } }, axisCommon()),
        yAxis: Object.assign({ type: 'value' }, axisCommon()),
        series: [
            { name: '提问', type: 'line', data: trend.map(t => t.asks),
              lineStyle: { width: 2 }, symbol: 'circle', symbolSize: 6,
              emphasis: { focus: 'series' } },
            { name: '有结论', type: 'line', data: trend.map(t => t.okAsks),
              lineStyle: { width: 2 }, symbol: 'circle', symbolSize: 6,
              emphasis: { focus: 'series' } }
        ]
    }, true);
    chart.resize();
}

/** 会话状态分布（open/forwarded/resolved）横向条形，单系列统一蓝色 */
function renderStatusDist(rows) {
    const chart = getChart('chart-status');
    // y 轴自下而上，反转让「开放中」排最上
    const sorted = rows.slice().reverse();
    chart.setOption({
        grid: baseGrid(),
        tooltip: { trigger: 'item',
            formatter: p => p.name + '<br>' + p.value + ' 个会话（'
                + pct(p.value / Math.max(1, rows.reduce((s, r) => s + r.n, 0))) + '）' },
        xAxis: Object.assign({ type: 'value' }, axisCommon()),
        yAxis: Object.assign({ type: 'category',
            data: sorted.map(r => STATUS_LABEL[r.status] || r.status) }, axisCommon()),
        series: [{
            type: 'bar', barWidth: 18,
            data: sorted.map(r => r.n),
            itemStyle: { color: C.s1, borderRadius: [0, 4, 4, 0] },
            label: { show: true, position: 'right', color: C.ink2 }
        }]
    }, true);
    chart.resize();
}

/** ECharts 公共项：细网格实线、弱化轴（照工单看板） */
function baseGrid() {
    return { left: 8, right: 44, top: 12, bottom: 8, containLabel: true };
}

function axisCommon() {
    return {
        axisLine: { lineStyle: { color: C.grid } },
        axisTick: { show: false },
        axisLabel: { color: C.axis },
        splitLine: { lineStyle: { color: C.grid, width: 1, type: 'solid' } }
    };
}

function getChart(id) {
    if (!charts[id]) charts[id] = echarts.init(el(id));
    return charts[id];
}

/** 横向条形图按行数撑高容器，保证每行标签都有位置（照工单看板） */
function fitChartHeight(id, rows) {
    const box = el(id);
    const h = Math.max(300, rows.length * 24 + 60);
    if (box.style.height !== h + 'px') {
        box.style.height = h + 'px';
    }
}

/** 单系列排名条形图（提问人 / 客户 / 产品线分布）：统一蓝色，条端标数值 */
function renderRankBars(id, rows) {
    const chart = getChart(id);
    fitChartHeight(id, rows);
    // 后端按 n 倒序返回，横向条形图 y 轴自下而上，需再反转让最大值在最上
    const sorted = rows.slice().reverse();
    chart.setOption({
        grid: baseGrid(),
        tooltip: { trigger: 'item' },
        xAxis: Object.assign({ type: 'value' }, axisCommon()),
        yAxis: Object.assign({ type: 'category', data: sorted.map(r => r.name),
            axisLabel: { color: C.axis, interval: 0, width: 110, overflow: 'truncate' } }, axisCommon()),
        series: [{
            type: 'bar', barWidth: 14,
            data: sorted.map(r => r.n),
            itemStyle: { color: C.s1, borderRadius: [0, 4, 4, 0] },
            label: { show: true, position: 'right', color: C.ink2 }
        }]
    }, true);
    chart.resize();
}

/** token 消耗堆叠条形图（输入蓝 / 输出橙，照工单看板堆叠段 2px 白色分隔） */
function renderTokenBars(id, rows, nameKey) {
    const chart = getChart(id);
    fitChartHeight(id, rows);
    const sorted = rows.slice().reverse();
    const names = sorted.map(r => r[nameKey]);
    const common = {
        type: 'bar', stack: 'token', barWidth: 14,
        itemStyle: { borderColor: '#fff', borderWidth: 1 }
    };
    const total = r => r.inputTokens + r.outputTokens;
    chart.setOption({
        color: [C.s1, C.s2],
        legend: { top: 0, left: 'center', icon: 'roundRect', itemWidth: 14, itemHeight: 4,
                  textStyle: { color: C.ink2 } },
        grid: baseGrid(),
        tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' },
            formatter: p => {
                const row = rows.find(r => r[nameKey] === p.name) || {};
                return p.name + '<br>输入 ' + fmtToken(row.inputTokens || 0)
                    + ' · 输出 ' + fmtToken(row.outputTokens || 0)
                    + '<br>合计 ' + fmtToken(total(row) || 0)
                    + ' · AI 轮次 ' + (row.aiRounds || 0);
            } },
        xAxis: Object.assign({ type: 'value',
            axisLabel: { color: C.axis, formatter: v => fmtToken(v) } }, axisCommon()),
        yAxis: Object.assign({ type: 'category', data: names,
            axisLabel: { color: C.axis, interval: 0, width: 110, overflow: 'truncate' } }, axisCommon()),
        series: [
            Object.assign({ name: '输入 token', data: sorted.map(r => r.inputTokens) }, common),
            Object.assign({ name: '输出 token', data: sorted.map(r => r.outputTokens) }, common)
        ]
    }, true);
    chart.resize();
}

// ---------- 热门问题主题（AI 聚类，独立于筛选条件） ----------

let lastTopicRow = null; // 最近一次成功拉到的聚类行（触发失败时回显，避免丢失「上次聚类时间」）

async function loadTopics() {
    const box = el('topic-list');
    try {
        const row = await api('/api/support/stats/topics/latest');
        lastTopicRow = row || {};
        renderTopics(lastTopicRow);
    } catch (e) {
        box.textContent = '主题加载失败：' + e.message;
    }
}

/** 渲染最新聚类行：clusters_json 是 JSON 字符串需再 parse；显示上次聚类时间 */
function renderTopics(row) {
    el('topic-updated').textContent = row.updated_at
        ? '上次聚类：' + fmtDateTime(row.updated_at) + '（近 ' + (row.days || 30) + ' 天）' : '尚未聚类';
    const box = el('topic-list');
    box.innerHTML = '';
    let clusters = [];
    if (row.clusters_json) {
        try { clusters = JSON.parse(row.clusters_json) || []; } catch (e) { clusters = []; }
    }
    if (!clusters.length) {
        box.innerHTML = '<div class="empty-hint">暂无聚类结果，点「重新聚类」生成近 30 天热门主题</div>';
        return;
    }
    const max = Math.max.apply(null, clusters.map(c => c.count || 0).concat([1]));
    clusters.forEach(c => {
        const item = document.createElement('div');
        item.className = 'sd-topic-item';
        const name = document.createElement('span');
        name.className = 'sd-topic-name';
        name.textContent = c.topic; // textContent 防注入
        const bar = document.createElement('span');
        bar.className = 'sd-topic-bar';
        // 次数比例条：蓝色填充按 count / 最大 count 归一化
        const fill = document.createElement('span');
        fill.className = 'sd-topic-fill';
        fill.style.width = Math.round((c.count || 0) / max * 100) + '%';
        bar.appendChild(fill);
        const count = document.createElement('span');
        count.className = 'sd-topic-count';
        count.textContent = c.count;
        item.appendChild(name);
        item.appendChild(bar);
        item.appendChild(count);
        box.appendChild(item);
    });
}

/** 手动重聚类：POST 后按 taskId 轮询既有任务状态端点，完成后刷新主题区 */
async function recluster() {
    const btn = el('btn-recluster');
    btn.disabled = true;
    el('topic-updated').textContent = '聚类任务提交中…';
    try {
        const resp = await api('/api/support/stats/topics/recluster?days=30', { method: 'POST' });
        // 任务号防御：缺失/非正数不进轮询（否则会无限轮询 /api/tasks/undefined）
        const tid = resp == null ? NaN : Number(resp.taskId);
        if (!isFinite(tid) || tid <= 0) {
            btn.disabled = false;
            el('topic-updated').textContent = '聚类任务提交失败：任务号缺失';
            toast('触发失败：服务未返回有效任务号，请稍后重试');
            return;
        }
        // onDone(ok, timeout)：timeout=true 为轮询超限（pollTask 已提示，不再重复报失败）
        pollTask(tid, (ok, timeout) => {
            btn.disabled = false;
            if (ok) toast('主题聚类完成');
            else if (!timeout) toast('主题聚类失败，详情见任务列表');
            loadTopics(); // 成功刷新结果；失败也刷新「上次聚类时间」口径
        });
    } catch (e) {
        btn.disabled = false;
        // 触发失败回显最近一次聚类结果（保留「上次聚类时间」），并提示原因
        if (lastTopicRow) renderTopics(lastTopicRow);
        else el('topic-updated').textContent = '';
        toast('触发失败：' + e.message);
    }
}

/** 轮询上限：150 次 × 2s ≈ 5 分钟，超限停轮询提示手动刷新（防任务异常时无限重试） */
const POLL_MAX_ATTEMPTS = 150;

/** 轮询后台任务至终态后回调 onDone(ok, timeout)（照 ticket-reports.js pollTask，补轮询上限防护） */
function pollTask(taskId, onDone, attempts) {
    attempts = attempts || 0;
    // 轮询上限防护：超过上限（约 5 分钟）停止轮询，恢复按钮并提示手动刷新
    if (attempts >= POLL_MAX_ATTEMPTS) {
        toast('任务查询超时，请稍后手动刷新查看');
        onDone(false, true);
        return;
    }
    api('/api/tasks/' + taskId).then(t => {
        if (t.status === 'running' || t.status === 'pending') {
            el('topic-updated').textContent = '聚类进行中：'
                + (t.stage || (t.status === 'pending' ? '排队等待中…' : '执行中…'));
            pollTimer = setTimeout(() => pollTask(taskId, onDone, attempts + 1), 2000);
        } else if (t.status === 'done') {
            onDone(true);
        } else {
            onDone(false);
        }
    }).catch(() => {
        // 瞬时网络错误不中断轮询（计入上限），连续失败由上限/用户刷新兜底
        pollTimer = setTimeout(() => pollTask(taskId, onDone, attempts + 1), 5000);
    });
}

function fmtDateTime(ms) {
    if (!ms) return '—';
    const d = new Date(Number(ms));
    const p = n => String(n).padStart(2, '0');
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate())
        + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
}

// ---------- 事件绑定与初始化 ----------

// 快捷时间：点亮预设并立即查询
document.querySelectorAll('.dash-preset[data-mode]').forEach(btn => {
    btn.addEventListener('click', () => {
        document.querySelectorAll('.dash-preset[data-mode].active').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
        presetRange(btn.dataset.mode);
    });
});
// 手改日期 / 切换下拉后不再对应任何预设，取消高亮（等待「查询」按钮触发）
['f-from', 'f-to', 'f-user', 'f-customer', 'f-product'].forEach(id => {
    el(id).addEventListener('change', () => {
        document.querySelectorAll('.dash-preset[data-mode].active').forEach(b => b.classList.remove('active'));
    });
});
// 查询按钮：四个筛选维度发给全部统计端点
el('f-query').addEventListener('click', loadAll);
// 趋势粒度切换（日 / 周）：只重拉 overview
document.querySelectorAll('.sd-gran-seg .dash-preset').forEach(btn => {
    btn.addEventListener('click', () => {
        if (granularity === btn.dataset.gran) return;
        granularity = btn.dataset.gran;
        document.querySelectorAll('.sd-gran-seg .dash-preset').forEach(b =>
            b.classList.toggle('active', b === btn));
        loadOverview();
    });
});
// 重新聚类
el('btn-recluster').addEventListener('click', recluster);
window.addEventListener('resize', () => Object.values(charts).forEach(c => c.resize()));

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    loadOptions().then(loadAll);
    loadTopics();
})();
