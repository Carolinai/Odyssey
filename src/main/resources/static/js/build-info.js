// 构建信息页：并发扫描内网 /actuator/info，即时展示部署的分支/版本/commit；扫描自动入库可回看
// 移植自 WorkOrderNeed/fetch-build-info.sh，字段与汇总口径与源脚本一致

const el = id => document.getElementById(id);

function escapeHtml(s) {
    return String(s == null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/** 属性值转义（title 等双引号包裹的属性，需额外转义引号） */
function escapeAttr(s) {
    return escapeHtml(s).replace(/"/g, '&quot;');
}

let lastResult = null;

// ---------- IP 记忆（localStorage，仅本机） ----------

const IP_MEMORY_KEY = 'odyssey.buildinfo.ips';
const IP_MEMORY_MAX = 20;

function loadIpMemory() {
    try {
        const arr = JSON.parse(localStorage.getItem(IP_MEMORY_KEY));
        return Array.isArray(arr) ? arr.filter(s => typeof s === 'string' && s.trim()) : [];
    } catch (e) {
        return [];
    }
}

/** 扫描发起后把本次 IP 逐个记入记忆（去重、最新在前、限量） */
function rememberIps(ips) {
    const cur = loadIpMemory();
    ips.forEach(ip => {
        const i = cur.indexOf(ip);
        if (i >= 0) cur.splice(i, 1);
        cur.unshift(ip);
    });
    try {
        localStorage.setItem(IP_MEMORY_KEY, JSON.stringify(cur.slice(0, IP_MEMORY_MAX)));
    } catch (e) { /* 存储满等异常忽略 */ }
    renderIpMemory();
}

function renderIpMemory() {
    el('bi-ip-list').innerHTML = loadIpMemory()
        .map(ip => '<option value="' + escapeAttr(ip) + '"></option>').join('');
}

function forgetIps() {
    localStorage.removeItem(IP_MEMORY_KEY);
    renderIpMemory();
    toast('已清空 IP 记忆');
}

// ---------- 扫描 ----------

/** 逗号拆分 + trim + 去空项（IP 与端口共用） */
function splitList(v) {
    return (v || '').split(',').map(s => s.trim()).filter(s => s.length > 0);
}

function fullScanOn() {
    return el('bi-full').checked;
}

// 勾选全端口：禁用端口输入，并发自动调至 200（用户仍可在高级选项改）
function onFullScanToggle() {
    const full = fullScanOn();
    el('bi-ports').disabled = full;
    if (full) el('bi-concurrency').value = 200;
}

async function runScan() {
    const ips = splitList(el('bi-ips').value);
    if (ips.length === 0) { toast('请填写至少一个 IP'); return; }
    const full = fullScanOn();
    const ports = full ? [] : splitList(el('bi-ports').value);
    if (!full && ports.length === 0) { toast('请填写至少一个端口（或勾选「扫描全部端口」）'); return; }
    const btn = el('bi-run');
    btn.disabled = true;
    btn.textContent = full ? '扫描中（全端口耗时较长）…' : '扫描中…';
    try {
        lastResult = await api('/api/build-info/scan', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                ips: ips,
                ports: ports,
                fullScan: full,
                timeout: Number(el('bi-timeout').value) || 2,
                concurrency: Number(el('bi-concurrency').value) || 20
            })
        });
        rememberIps(ips);
        lastResult.fullScan = full;
        render(lastResult);
        loadHistory(); // 新记录已入库，刷新历史列表
    } catch (e) {
        alert('扫描失败：' + e.message);
    } finally {
        btn.disabled = false;
        btn.textContent = '开始扫描';
    }
}

// 状态配色：OK 绿 / 未响应红 / 其余（HTTP x、非Actuator、无构建信息）蓝
const STATUS_CLASS = { 'OK': 'st-done', '未响应': 'st-failed' };

/** 渲染结果表；r 需要 rows + okCount/noInfoCount/noRespCount（实时扫描与历史明细共用），fullScan 可选 */
function render(r) {
    el('bi-result-section').style.display = '';
    const title = r.scanTime ? '历史记录 #' + r.scanId + '（' + r.scanTime + '）' : null;
    let summary = (title ? title + '　' : '')
        + '发现应用 ' + r.okCount + ' 个 · 有响应未取到 ' + r.noInfoCount
        + ' · 未响应 ' + r.noRespCount + '（表内共 ' + r.rows.length + ' 行）';
    // 全端口扫描未响应占比极高：大概率触发了网络防护（防火墙/IPS 扫描检测），结果不可信
    const total = r.okCount + r.noInfoCount + r.noRespCount;
    if (r.fullScan && total > 0 && r.noRespCount / total > 0.99) {
        summary += '　⚠ 未响应占比极高，大概率触发了网络防护拦截，结果不可信，建议改用指定端口范围扫描';
    }
    el('bi-summary').textContent = summary;
    // 默认隐藏「未响应」行，勾选「查看全部状态」后全展示（全端口模式服务端本就不返回未响应行）
    const showAll = el('bi-show-noresp').checked;
    const trs = r.rows
        .filter(row => showAll || row.status !== '未响应')
        .map(row => {
        // 全部完整展示不省略（2026-11-21 调整）：commit 显示完整哈希，无需 title 悬停
        return '<tr>'
            + '<td>' + escapeHtml(row.ip) + '</td>'
            + '<td>' + row.port + '</td>'
            + '<td>' + escapeHtml(row.app || '-') + '</td>'
            + '<td>' + escapeHtml(row.branch || '-') + '</td>'
            + '<td>' + escapeHtml(row.version || '-') + '</td>'
            + '<td>' + escapeHtml(row.commit || '-') + '</td>'
            + '<td>' + escapeHtml(row.buildTime || '-') + '</td>'
            + '<td>' + escapeHtml(row.commitTime || '-') + '</td>'
            + '<td>' + escapeHtml(row.dirty || '-') + '</td>'
            + '<td><span class="' + (STATUS_CLASS[row.status] || 'st-running') + '">' + escapeHtml(row.status) + '</span></td>'
            + '</tr>';
    }).join('');
    el('bi-table').innerHTML = '<table class="data-table build-info-table"><thead><tr>'
        + '<th>IP</th><th>端口</th><th>应用</th><th>分支</th><th>版本</th><th>提交</th>'
        + '<th>构建时间</th><th>提交时间</th>'
        + '<th>dirty<span class="th-info" title="构建时该应用源码的 git 工作区是否有未提交的本地修改：'
        + 'true = 产物里带着未提交改动（未必对应任何一次提交）；false = 工作区干净，构建自已提交的代码">ⓘ</span></th>'
        + '<th>状态</th>'
        + '</tr></thead><tbody>' + trs + '</tbody></table>';
}

async function copyTsv() {
    if (!lastResult || !lastResult.rows.length) { toast('还没有扫描结果'); return; }
    // 与源脚本 --tsv 输出同构，可直接粘贴进 Excel
    const header = 'ip\tport\tstatus\tapp\tbranch\tversion\tcommit\tbuild_time\tcommit_time\tdirty';
    const lines = lastResult.rows.map(r => [
        r.ip, r.port, r.status, r.app || '-', r.branch || '-',
        r.version || '-', r.commit || '-', r.buildTime || '-', r.commitTime || '-', r.dirty || '-'
    ].join('\t'));
    try {
        await navigator.clipboard.writeText(header + '\n' + lines.join('\n'));
        toast('已复制 TSV');
    } catch (e) {
        toast('复制失败：' + e.message);
    }
}

// ---------- 扫描历史 ----------

function fmtTime(ms) {
    const d = new Date(Number(ms));
    const p = n => String(n).padStart(2, '0');
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate())
        + ' ' + p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
}

async function loadHistory() {
    let scans;
    try {
        scans = (await api('/api/build-info/history')).scans || [];
    } catch (e) {
        el('bi-history').textContent = '历史加载失败：' + e.message;
        return;
    }
    if (scans.length === 0) {
        el('bi-history').textContent = '还没有扫描记录';
        return;
    }
    const trs = scans.map(s => '<tr>'
        + '<td>' + fmtTime(s.scanTime) + '</td>'
        + '<td title="' + escapeAttr(s.ips) + '">' + escapeHtml(s.ips) + '</td>'
        + '<td title="' + escapeAttr(s.portsDesc) + '">' + escapeHtml(s.portsDesc) + '</td>'
        + '<td>' + (s.fullScan ? '全端口' : '指定端口') + '</td>'
        + '<td>' + s.okCount + '</td>'
        + '<td>' + s.noInfoCount + '</td>'
        + '<td>' + s.noRespCount + '</td>'
        + '<td>'
        + '<button class="btn" type="button" style="padding: 3px 10px; font-size: 12px;" onclick="viewHistory(' + s.id + ')">查看</button> '
        + '<button class="btn" type="button" style="padding: 3px 10px; font-size: 12px;" onclick="deleteHistory(' + s.id + ')">删除</button>'
        + '</td>'
        + '</tr>').join('');
    el('bi-history').innerHTML = '<table class="data-table bi-history-table"><thead><tr>'
        + '<th>扫描时间</th><th>目标 IP</th><th>端口</th><th>模式</th>'
        + '<th>发现应用</th><th>有响应未取到</th><th>未响应</th><th></th>'
        + '</tr></thead><tbody>' + trs + '</tbody></table>';
}

/** 查看历史明细：明细行复用结果表渲染，滚动到结果区 */
async function viewHistory(id) {
    let resp;
    try {
        resp = await api('/api/build-info/history/' + id);
    } catch (e) {
        toast('明细加载失败：' + e.message);
        return;
    }
    lastResult = {
        scanId: resp.scan.id,
        scanTime: fmtTime(resp.scan.scanTime),
        rows: resp.rows,
        okCount: resp.scan.okCount,
        noInfoCount: resp.scan.noInfoCount,
        noRespCount: resp.scan.noRespCount,
        fullScan: resp.scan.fullScan
    };
    render(lastResult);
    el('bi-result-section').scrollIntoView({ behavior: 'smooth' });
}

async function deleteHistory(id) {
    if (!confirm('确定删除这条扫描记录？（明细一并删除，不可恢复）')) return;
    try {
        await api('/api/build-info/history/' + id, { method: 'DELETE' });
        toast('已删除');
        loadHistory();
        // 正在查看的就是这条记录时，清掉结果区避免误以为仍在查看
        if (lastResult && lastResult.scanId === id) {
            lastResult = null;
            el('bi-result-section').style.display = 'none';
        }
    } catch (e) {
        toast('删除失败：' + e.message);
    }
}

document.getElementById('bi-run').addEventListener('click', runScan);
document.getElementById('bi-copy').addEventListener('click', copyTsv);
document.getElementById('bi-full').addEventListener('change', onFullScanToggle);
document.getElementById('bi-forget-ips').addEventListener('click', forgetIps);
// 切换「查看全部状态」时，用当前结果重渲染列表
document.getElementById('bi-show-noresp').addEventListener('change', () => {
    if (lastResult) render(lastResult);
});

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;
    renderIpMemory();
    loadHistory();
})();
