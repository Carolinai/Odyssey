// 客户列表页：搜索过滤 + 查询条件区 + 列头排序 + 视图切换（默认表格列表 / 卡片）+ 前端分页

const searchInput = document.getElementById('search');
const envList = document.getElementById('env-list');
const envTable = document.getElementById('env-table');
const pagerBar = document.getElementById('pager');
const emptyHint = document.getElementById('empty-hint');
const filterBar = document.getElementById('filter-bar');

let debounceTimer = null;

searchInput.addEventListener('input', () => {
    clearTimeout(debounceTimer);
    debounceTimer = setTimeout(loadList, 250);
});

// 页面全局状态：全量客户数据 + 当前视图 + 分页 + 列头排序
const state = {
    data: [],        // 全量客户数组（kw 过滤由后端完成，detail=true 带新字段）
    view: 'table',   // 每次进页面默认表格列表视图
    cols: 1,         // 卡片视图列数（仅当次会话生效，不再持久化）
    page: 1,
    pageSize: 20,    // 每页条数：10/20/50，默认 20
    sort: { key: 'updated_at', dir: 'desc' }, // 默认按更新时间倒序（后端已排好，前端保持原序）
    loaded: false,   // 列表数据是否已就绪：未就绪前不显示「没有匹配的客户」空态，避免进页面闪现
    loadError: false // 列表加载失败标记：显示错误文案而非误导性的空态
};

// account -> 显示名映射（/api/users），人员列展示用；无映射回退显示账号本身
let userMap = {};

/** account -> 显示名；空值返回空字符串（调用方以「—」兜底） */
function accountName(account) {
    if (!account) return '';
    return userMap[account] || account;
}

// ===== 查询条件区（搜索框下方）：8 个可查字段，任一条件变化 150ms debounce 触发 applyFilters =====
const fCustomerType = document.getElementById('f-customer-type');
const fDeployVersion = document.getElementById('f-deploy-version');
const fProjectManager = document.getElementById('f-project-manager');
const fDevOwner = document.getElementById('f-dev-owner');
const fProjectBranch = document.getElementById('f-project-branch');
const filterResetBtn = document.getElementById('filter-reset');

// 多选下拉可选项（与设计文档字段定义一致）
const PRODUCT_TYPE_OPTIONS = ['QMS', 'DMS', 'TMS'];
const PROJECT_STATUS_OPTIONS = ['未启动', '执行中', '售后', '已作废'];

// 环境块展示顺序：生产 → 验证 → 测试（项目分支列与卡片 branch-box 一致）
const BRANCH_ENV_KEYS = [
    { key: 'prod', label: '生产' },
    { key: 'validation', label: '验证' },
    { key: 'test', label: '测试' }
];

// 「项目分支」列派生值（控制者裁定：该列 = 环境块代码分支的直展，与客户级 project_branch 字段无关）：
// 汇总全部环境块 code[] 的 project @ branch 文本，与卡片 branch-text 现有格式一致
function envBranchLines(env) {
    const out = [];
    BRANCH_ENV_KEYS.forEach(({ key }) => {
        const code = env.environments && env.environments[key] && env.environments[key].code;
        if (!Array.isArray(code)) return;
        code.forEach(entry => {
            if (!entry || (!entry.project && !entry.branch)) return;
            out.push(entry.project ? entry.project + ' @ ' + entry.branch : entry.branch);
        });
    });
    return out;
}

// 各多选面板的按钮文案刷新函数（重置时统一恢复占位文案）
const multiRefreshers = [];

// 自制多选下拉：按钮 + checkbox 展开面板，选值含任一即命中；返回读取已选值的函数
function initMultiFilter(id, options, placeholder) {    const wrap = document.getElementById(id);
    const btn = document.createElement('button');
    btn.type = 'button';
    // 铺满 dash-field 复合字段内部（样式见 style.css .filter-multi-btn），不再用独立边框控件
    btn.className = 'filter-multi-btn';
    const panel = document.createElement('div');
    panel.className = 'filter-multi-panel hidden';
    options.forEach(opt => {
        const label = document.createElement('label');
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.value = opt;
        label.appendChild(cb);
        label.appendChild(document.createTextNode(opt));
        panel.appendChild(label);
    });
    wrap.appendChild(btn);
    wrap.appendChild(panel);

    // 按钮文案：未选显示占位，已选显示选中值（选中态高亮）
    const refreshBtn = () => {
        const picked = Array.from(panel.querySelectorAll('input:checked')).map(i => i.value);
        btn.textContent = picked.length > 0 ? picked.join('、') : placeholder;
        btn.classList.toggle('picked', picked.length > 0);
    };
    multiRefreshers.push(refreshBtn);

    btn.addEventListener('click', e => {
        e.stopPropagation(); // 不冒泡给 document，避免刚展开就被收起
        // 同时只展开一个多选面板
        document.querySelectorAll('.filter-multi-panel').forEach(p => { if (p !== panel) p.classList.add('hidden'); });
        panel.classList.toggle('hidden');
    });
    // 点击面板外任意处收起
    document.addEventListener('click', e => {
        if (!wrap.contains(e.target)) panel.classList.add('hidden');
    });
    panel.addEventListener('change', () => {
        refreshBtn();
        scheduleApplyFilters();
    });
    refreshBtn();
    return () => Array.from(panel.querySelectorAll('input:checked')).map(i => i.value);
}

// 字段名已由筛选条 label 展示，多选按钮占位只显示「全部」
const getProductTypeFilter = initMultiFilter('f-product-type', PRODUCT_TYPE_OPTIONS, '全部');
const getProjectStatusFilter = initMultiFilter('f-project-status', PROJECT_STATUS_OPTIONS, '全部');

// 条件变化 150ms debounce，避免连续输入时反复重渲染
let filterTimer = null;
function scheduleApplyFilters() {
    clearTimeout(filterTimer);
    filterTimer = setTimeout(applyFilters, 150);
}

// 从控件读取当前查询条件（全空 = 不过滤）
function readFilterControls() {
    return {
        customer_type: fCustomerType.value,
        deploy_version: fDeployVersion.value.trim().toLowerCase(),
        product_type: getProductTypeFilter(),
        project_status: getProjectStatusFilter(),
        project_manager: fProjectManager.value,
        dev_owner: fDevOwner.value,
        project_branch: fProjectBranch.value.trim().toLowerCase(),
    };
}

// 空条件模板
const EMPTY_FILTERS = () => ({
    customer_type: '', deploy_version: '', product_type: [], project_status: [],
    project_manager: '', dev_owner: '', project_branch: '',
});

// 当前生效的过滤条件：applyFilters() 每次写入，filteredData() 据此过滤
let activeFilters = EMPTY_FILTERS();

// 单条客户是否命中当前条件
function matchFilters(env, f) {
    if (f.customer_type && env.customer_type !== f.customer_type) return false;
    if (f.deploy_version && String(env.deploy_version || '').toLowerCase().indexOf(f.deploy_version) === -1) return false;
    if (f.product_type.length > 0) {
        // 产品类型为数组：选中值含任一即命中
        const pts = Array.isArray(env.product_type) ? env.product_type : [];
        if (!f.product_type.some(v => pts.includes(v))) return false;
    }
    if (f.project_status.length > 0 && !f.project_status.includes(env.project_status)) return false;
    if (f.project_manager && env.project_manager !== f.project_manager) return false;
    if (f.dev_owner && env.dev_owner !== f.dev_owner) return false;
    if (f.project_branch && envBranchLines(env).join('\n').toLowerCase().indexOf(f.project_branch) === -1) return false;
    return true;
}

// 排序：默认 updated_at desc 保持后端返回顺序；人员列按 account 排，数组列按首值排，其余按文本中文序
function sortRows(rows) {
    const { key, dir } = state.sort;
    if (key === 'updated_at') return rows; // 未点列头：保持后端已排序的原序
    const col = TABLE_COLUMNS.find(c => c.field === key);
    if (!col) return rows;
    const sign = dir === 'asc' ? 1 : -1;
    const cmp = (a, b) => String(a == null ? '' : a).localeCompare(String(b == null ? '' : b), 'zh');
    return rows.slice().sort((x, y) => {
        let av, bv;
        if (col.person) {
            av = x[key] || ''; // 人员列按 account 排
            bv = y[key] || '';
        } else if (col.field === 'project_branch') {
            // 项目分支列是环境块分支的派生值：按首条分支文本排
            av = envBranchLines(x)[0] || '';
            bv = envBranchLines(y)[0] || '';
        } else if (col.array) {
            av = Array.isArray(x[key]) && x[key].length > 0 ? x[key][0] : ''; // 数组列按首值排
            bv = Array.isArray(y[key]) && y[key].length > 0 ? y[key][0] : '';
        } else {
            av = x[key];
            bv = y[key];
        }
        return sign * cmp(av, bv);
    });
}

// 筛选 + 排序后的数据源：列表数据唯一入口，渲染前由 applyFilters() 统一收敛页码
function filteredData() {
    return sortRows(state.data.filter(env => matchFilters(env, activeFilters)));
}

// 查询条件区唯一入口：读条件 → 收敛页码 → 统一重渲染（渲染前先收敛，避免越界页先画出空表格）
function applyFilters() {
    activeFilters = readFilterControls();
    const pages = Math.max(1, Math.ceil(filteredData().length / state.pageSize));
    if (state.page > pages) state.page = pages;
    render();
}

// 重置：清空全部条件（含多选面板与按钮文案），同步 dash-combo 回显，立即按空条件过滤
filterResetBtn.addEventListener('click', () => {
    fCustomerType.value = '';
    fDeployVersion.value = '';
    fProjectManager.value = '';
    fDevOwner.value = '';
    fProjectBranch.value = '';
    // combo 回显同步（select 组合框刷新输入框文本，分支组合框刷新 × 显隐）
    [fCustomerType, fProjectManager, fDevOwner, fProjectBranch].forEach(el => {
        if (el._comboSync) el._comboSync();
    });
    document.querySelectorAll('.filter-multi-panel input[type="checkbox"]').forEach(cb => { cb.checked = false; });
    multiRefreshers.forEach(fn => fn());
    applyFilters();
});

// 人员下拉选项来自 /api/users：显示 name（account）、值 = account，头部加「全部」。
// 用 DocumentFragment 一次性构建，仅在用户数据就绪时调用一次；后续渲染/过滤绝不重建，
// 保证点击打开下拉时没有 DOM 重建开销（修复点击卡顿）
function fillPersonSelect(sel) {
    sel.innerHTML = '';
    const frag = document.createDocumentFragment();
    const allOpt = document.createElement('option');
    allOpt.value = '';
    allOpt.textContent = '全部';
    frag.appendChild(allOpt);
    Object.keys(userMap).forEach(account => {
        const opt = document.createElement('option');
        opt.value = account;
        opt.textContent = userMap[account] + '（' + account + '）';
        frag.appendChild(opt);
    });
    sel.appendChild(frag);
}

// 项目分支候选：全部客户环境块代码分支（project @ branch 文本）去重，供 dash-combo 候选列表（仍允许自由模糊输入）。
// 数据未变化时跳过重建（缓存上次数据引用），避免重复清空/插入造成卡顿
let branchCandidates = [];
let lastBranchData = null;
function rebuildBranchCandidates() {
    if (state.data === lastBranchData) return; // 同一数据集（applyFilters 重渲染等）不重建
    lastBranchData = state.data;
    const seen = new Set();
    branchCandidates = [];
    state.data.forEach(env => {
        envBranchLines(env).forEach(v => {
            if (seen.has(v)) return;
            seen.add(v);
            branchCandidates.push(v);
        });
    });
}

// ===== 下拉增强：dash-combo（与工单看板同款「输入框 + 自绘列表」组件） =====
// 原生 select/datalist 弹层在选项多时点击卡顿严重，改为自绘列表彻底绕开原生弹层；
// CSS 复用共享 style.css 的 .dash-combo/.dash-combo-input/.dash-combo-clear/.dash-combo-list，
// 配合筛选条 .dash-field 复合字段（label 内嵌 + 聚焦变蓝）呈现与看板一致的观感

// 把原生 select 增强为可输入模糊筛选的下拉框（选项仍存在 select 里，value 语义不变，select 隐藏保底）
function makeCombo(sel) {
    const wrap = document.createElement('span');
    wrap.className = 'dash-combo';
    sel.parentNode.insertBefore(wrap, sel);
    wrap.appendChild(sel);
    sel.style.display = 'none';
    const input = document.createElement('input');
    input.type = 'text';
    input.className = 'dash-combo-input';
    input.placeholder = '全部（输入可筛选）';
    const list = document.createElement('div');
    list.className = 'dash-combo-list';
    // 一键清空：点 × 回到「全部」并触发联动刷新
    const clearBtn = document.createElement('button');
    clearBtn.type = 'button';
    clearBtn.className = 'dash-combo-clear';
    clearBtn.textContent = '×';
    clearBtn.title = '清空筛选';
    wrap.appendChild(input);
    wrap.appendChild(clearBtn);
    wrap.appendChild(list);

    // 输入框回显当前选中项文本；「全部」显示为空（占位符即「全部」）
    function syncInput() {
        const opt = sel.options[sel.selectedIndex];
        input.value = opt && opt.value ? opt.textContent : '';
        wrap.classList.toggle('has-value', !!(opt && opt.value));
    }
    sel._comboSync = syncInput; // 重置等场景外部同步回显

    function openList() {
        const q = input.value.trim().toLowerCase();
        list.innerHTML = '';
        let shown = 0;
        Array.from(sel.options).forEach(opt => {
            // 有筛选词时跳过「全部」与不匹配项（人员选项「姓名（账号）」文本长，靠输入筛选快速定位）
            if (q && (!opt.value || !opt.textContent.toLowerCase().includes(q))) return;
            const item = document.createElement('div');
            item.className = 'dash-combo-item';
            item.textContent = opt.value ? opt.textContent : '全部';
            item.dataset.value = opt.value;
            list.appendChild(item);
            shown++;
        });
        if (!shown) {
            // 有筛选词但无匹配项时给出占位提示，避免出现带边框的空白浮层
            const empty = document.createElement('div');
            empty.className = 'dash-combo-item dash-combo-empty';
            empty.textContent = '无匹配项';
            list.appendChild(empty);
        }
        list.style.display = 'block';
    }
    // mousedown 先于 input 的 blur，保证点选在收起前生效；
    // 守卫判 dataset.value === undefined（属性缺失）而非空串：「全部」项的值就是空串，
    // 不能被拦；而「无匹配项」占位没有该属性，命中会导致 sel.value = undefined 误清筛选
    list.addEventListener('mousedown', e => {
        const item = e.target.closest('.dash-combo-item');
        if (!item || item.dataset.value === undefined) return;
        // 值未变（重复点同一项）不触发 change，避免无意义的 debounce 重渲染
        if (sel.value === item.dataset.value) {
            syncInput();
            list.style.display = 'none';
            return;
        }
        sel.value = item.dataset.value;
        syncInput();
        list.style.display = 'none';
        sel.dispatchEvent(new Event('change'));
    });
    input.addEventListener('focus', openList);
    input.addEventListener('input', openList);
    input.addEventListener('blur', () => {
        // 延迟收起，避免抢在 mousedown 之前；失焦时回显真实选中项
        setTimeout(() => { list.style.display = 'none'; syncInput(); }, 120);
    });
    // mousedown 阻止默认行为，保持输入框焦点不被抢走
    clearBtn.addEventListener('mousedown', e => e.preventDefault());
    clearBtn.addEventListener('click', () => {
        sel.value = '';
        syncInput();
        sel.dispatchEvent(new Event('change'));
        input.focus();
        openList();
    });
    syncInput();
}

// 项目分支筛选：input+datalist 原生联想弹层点击卡顿，改为 dash-combo 形态。
// 输入框本身就是值载体（模糊子串匹配语义不变），候选列表来自环境块分支去重、按输入实时过滤
function makeBranchCombo(input) {
    const wrap = document.createElement('span');
    wrap.className = 'dash-combo';
    input.parentNode.insertBefore(wrap, input);
    wrap.appendChild(input);
    const list = document.createElement('div');
    list.className = 'dash-combo-list';
    const clearBtn = document.createElement('button');
    clearBtn.type = 'button';
    clearBtn.className = 'dash-combo-clear';
    clearBtn.textContent = '×';
    clearBtn.title = '清空筛选';
    wrap.appendChild(clearBtn);
    wrap.appendChild(list);

    // 回显：有值时显示 × 清空钮（与看板 combo 的 has-value 行为一致）
    function syncInput() {
        wrap.classList.toggle('has-value', !!input.value.trim());
    }
    input._comboSync = syncInput; // 重置等场景外部同步回显

    function openList() {
        const q = input.value.trim().toLowerCase();
        list.innerHTML = '';
        let shown = 0;
        branchCandidates.forEach(v => {
            if (q && v.toLowerCase().indexOf(q) === -1) return;
            const item = document.createElement('div');
            item.className = 'dash-combo-item';
            item.textContent = v;
            item.dataset.value = v;
            list.appendChild(item);
            shown++;
        });
        if (!shown) {
            const empty = document.createElement('div');
            empty.className = 'dash-combo-item dash-combo-empty';
            empty.textContent = '无匹配分支（可直接输入模糊筛选）';
            list.appendChild(empty);
        }
        list.style.display = 'block';
    }
    // mousedown 先于 input 的 blur，保证点选在收起前生效；选中即按该候选过滤
    list.addEventListener('mousedown', e => {
        const item = e.target.closest('.dash-combo-item');
        if (!item || !item.dataset.value) return;
        input.value = item.dataset.value;
        syncInput();
        list.style.display = 'none';
        input.dispatchEvent(new Event('input'));
    });
    input.addEventListener('focus', openList);
    input.addEventListener('input', () => { syncInput(); openList(); });
    input.addEventListener('blur', () => {
        // 延迟收起，避免抢在 mousedown 之前；自由输入的文本保留（模糊匹配语义）
        setTimeout(() => { list.style.display = 'none'; }, 120);
    });
    clearBtn.addEventListener('mousedown', e => e.preventDefault());
    clearBtn.addEventListener('click', () => {
        input.value = '';
        syncInput();
        input.dispatchEvent(new Event('input'));
        input.focus();
        openList();
    });
    syncInput();
}

// 三个原生 select 下拉增强为 dash-combo（客户类型 / 项目经理 / 开发负责人）；
// 项目经理、开发负责人的选项在用户数据就绪后由 fillPersonSelect 填充，组件无需感知
makeCombo(fCustomerType);
makeCombo(fProjectManager);
makeCombo(fDevOwner);
// 项目分支改为 dash-combo 形态（候选在 loadList 后由 rebuildBranchCandidates 刷新）
makeBranchCombo(fProjectBranch);

// 条件变化监听：下拉 change、文本 input，统一走 150ms debounce
[fCustomerType, fProjectManager, fDevOwner].forEach(sel => sel.addEventListener('change', scheduleApplyFilters));
[fDeployVersion, fProjectBranch].forEach(inp => inp.addEventListener('input', scheduleApplyFilters));

// 视图切换：「列表」图标按钮（表格视图）+ 卡片列数图标按钮（图标按钮仅当次会话生效）
const viewTableBtn = document.querySelector('#list-cols button[data-view="table"]');
const colBtns = document.querySelectorAll('#list-cols button[data-cols]');

// 卡片列数：一行一个 / 一行两个 / 一行三个（仅调整网格类，不持久化）
function applyListCols(n) {
    state.cols = n;
    envList.classList.remove('cols-2', 'cols-3');
    if (n === 2 || n === 3) envList.classList.add('cols-' + n);
}

// 切换表格/卡片视图：两容器互斥显示，并按当前视图重渲染。
// 卡片视图隐藏条件区（与原版一致：只有搜索框）；已填条件保留，切回列表视图原样恢复
function applyView(view) {
    state.view = view;
    viewTableBtn.classList.toggle('active', view === 'table');
    colBtns.forEach(b => b.classList.toggle('active', view === 'card' && Number(b.dataset.cols) === state.cols));
    envTable.classList.toggle('hidden', view !== 'table');
    pagerBar.classList.toggle('hidden', view !== 'table');
    envList.classList.toggle('hidden', view === 'table');
    filterBar.classList.toggle('hidden', view !== 'table');
    render();
}

colBtns.forEach(b => b.addEventListener('click', () => {
    applyListCols(Number(b.dataset.cols));
    applyView('card');
}));

viewTableBtn.addEventListener('click', () => applyView('table'));

async function loadList() {
    const kw = searchInput.value.trim();
    try {
        const items = await api('/api/environments?kw=' + encodeURIComponent(kw) + '&detail=true');

        // 数据集变化（含搜索过滤）后回到第 1 页
        state.data = items;
        state.loadError = false;
        state.loaded = true;
        state.page = 1;
        rebuildBranchCandidates(); // 分支候选随全量数据刷新
        applyFilters();            // 按当前查询条件过滤排序，收敛页码后再渲染
    } catch (e) {
        // 加载失败：显示明确错误文案，避免数据为空时「没有匹配的客户」空态误导
        state.loadError = true;
        render();
    }
}

// 按当前视图重渲染：表格 + 分页条，或卡片流。
// 卡片视图只用 state.data（kw 过滤由后端完成），不叠加查询条件过滤；
// 表格视图走 filteredData()（条件过滤 + 排序）
function render() {
    const rows = state.view === 'table' ? filteredData() : state.data;
    // 数据未就绪或加载失败时不显示「没有匹配的客户」空态：前者避免进页面闪现，后者换成错误文案
    emptyHint.textContent = state.loadError ? '客户列表加载失败，请稍后重试' : '没有匹配的客户';
    emptyHint.classList.toggle('hidden', rows.length > 0 || (!state.loaded && !state.loadError));
    if (state.view === 'table') {
        // 筛选结果为 0 条时只留空态提示，表格与分页条都隐藏（避免出现 NaN 页码）
        envTable.classList.toggle('hidden', rows.length === 0);
        pagerBar.classList.toggle('hidden', rows.length === 0);
        renderTable();
        renderPager();
    } else {
        envList.innerHTML = '';
        rows.forEach(renderEnvCard);
    }
}

// 表格列定义：列序与设计文档字段表一致；person 列走 accountName，数组列用顿号连接
const TABLE_COLUMNS = [
    { label: '客户名称', field: 'name' },
    { label: '客户类型', field: 'customer_type' },
    { label: '部署版本', field: 'deploy_version' },
    { label: '产品类型', field: 'product_type', array: true },
    { label: '项目状态', field: 'project_status' },
    { label: '项目经理', field: 'project_manager', person: true },
    { label: '项目分支', field: 'project_branch' },
    { label: '开发负责人', field: 'dev_owner', person: true },
    { label: '发布计划负责人', field: 'release_plan_owner', person: true }
];

// 空值统一显示
const EMPTY_TEXT = '—';

// 单元格文本：数组列顿号连接、人员列 account→显示名，空值兜底「—」
function cellValue(env, col) {
    const raw = env[col.field];
    if (col.array) return Array.isArray(raw) && raw.length > 0 ? raw.join('、') : EMPTY_TEXT;
    if (col.person) return raw ? accountName(raw) : EMPTY_TEXT;
    // 显式判空，避免数字 0 等假值被误判为空
    return raw != null && raw !== '' ? raw : EMPTY_TEXT;
}

// 表格视图：当前页切片渲染 9 列；客户名称列链接进详情页
function renderTable() {
    const rows = filteredData();
    const start = (state.page - 1) * state.pageSize;
    const pageRows = rows.slice(start, start + state.pageSize);

    const table = document.createElement('table');
    table.className = 'env-table';

    const thead = document.createElement('thead');
    const headRow = document.createElement('tr');
    TABLE_COLUMNS.forEach(col => {
        const th = document.createElement('th');
        th.classList.add('th-sortable');
        th.title = '点击排序';
        // 当前排序列加 ▲/▼ 指示与高亮；默认 updated_at 排序无对应列头，不显示高亮
        if (state.sort.key === col.field) {
            th.classList.add('th-sorted');
            th.textContent = col.label + (state.sort.dir === 'asc' ? ' ▲' : ' ▼');
        } else {
            th.textContent = col.label;
        }
        th.addEventListener('click', () => {
            if (state.sort.key === col.field) {
                // 同列再点：反向
                state.sort.dir = state.sort.dir === 'asc' ? 'desc' : 'asc';
            } else {
                // 换列：默认升序起
                state.sort = { key: col.field, dir: 'asc' };
            }
            render(); // 排序不改变命中条数，页码无需收敛
        });
        headRow.appendChild(th);
    });
    thead.appendChild(headRow);
    table.appendChild(thead);

    const tbody = document.createElement('tbody');
    pageRows.forEach(env => {
        const tr = document.createElement('tr');
        TABLE_COLUMNS.forEach((col, idx) => {
            const td = document.createElement('td');
            if (idx === 0) {
                if (env.name) {
                    const a = document.createElement('a');
                    a.href = '/env.html?name=' + encodeURIComponent(env.name);
                    a.textContent = env.name;
                    td.appendChild(a);
                    td.title = env.name; // 截断时悬停可读全文
                } else {
                    td.textContent = EMPTY_TEXT;
                    td.classList.add('cell-empty');
                }
            } else if (col.field === 'project_branch') {
                // 项目分支列：环境块代码分支直展（环境标签 + project @ branch，多值多行），
                // 每行各自省略号截断，td.title 悬浮可看全部行
                const lines = envBranchLines(env);
                if (lines.length === 0) {
                    td.textContent = EMPTY_TEXT;
                    td.classList.add('cell-empty');
                } else {
                    td.classList.add('cell-branch');
                    BRANCH_ENV_KEYS.forEach(({ key, label }) => {
                        const code = env.environments && env.environments[key] && env.environments[key].code;
                        if (!Array.isArray(code)) return;
                        code.forEach(entry => {
                            if (!entry || (!entry.project && !entry.branch)) return;
                            const line = document.createElement('div');
                            line.className = 'branch-line';
                            const envLabel = document.createElement('span');
                            envLabel.className = 'branch-env branch-env-' + key;
                            envLabel.textContent = label;
                            line.appendChild(envLabel);
                            const text = document.createElement('span');
                            text.className = 'branch-text';
                            text.textContent = entry.project ? entry.project + ' @ ' + entry.branch : entry.branch;
                            line.appendChild(text);
                            td.appendChild(line);
                        });
                    });
                    td.title = lines.join('\n');
                }
            } else {
                const text = cellValue(env, col);
                td.textContent = text;
                // 有值时写入 title：单元格被截断时悬停可读全文；空值「—」无信息不设
                if (text === EMPTY_TEXT) {
                    td.classList.add('cell-empty');
                } else {
                    td.title = text;
                }
            }
            tr.appendChild(td);
        });
        tbody.appendChild(tr);
    });
    table.appendChild(tbody);

    envTable.innerHTML = '';
    envTable.appendChild(table);
}

// 分页条：共 N 条 + 每页条数下拉（10/20/50）+ 上一页/页码/下一页
function renderPager() {
    const total = filteredData().length;
    const pages = Math.max(1, Math.ceil(total / state.pageSize));
    // 页码越界收敛已统一挪到 applyFilters()（渲染之前），此处只负责按当前页绘制

    pagerBar.innerHTML = '';

    // 共 N 条
    const info = document.createElement('span');
    info.className = 'pager-info';
    info.textContent = '共 ' + total + ' 条';
    pagerBar.appendChild(info);

    // 每页条数下拉
    const sizeWrap = document.createElement('label');
    sizeWrap.className = 'pager-size';
    sizeWrap.appendChild(document.createTextNode('每页'));
    const sizeSel = document.createElement('select');
    [10, 20, 50].forEach(n => {
        const opt = document.createElement('option');
        opt.value = n;
        opt.textContent = n;
        if (n === state.pageSize) opt.selected = true;
        sizeSel.appendChild(opt);
    });
    sizeSel.addEventListener('change', () => {
        state.pageSize = Number(sizeSel.value);
        state.page = 1; // 换每页条数后回第 1 页
        render();
    });
    sizeWrap.appendChild(sizeSel);
    sizeWrap.appendChild(document.createTextNode('条'));
    pagerBar.appendChild(sizeWrap);

    // 上一页
    const prevBtn = document.createElement('button');
    prevBtn.type = 'button';
    prevBtn.className = 'pager-btn';
    prevBtn.textContent = '上一页';
    prevBtn.disabled = state.page <= 1;
    prevBtn.addEventListener('click', () => { state.page--; render(); });
    pagerBar.appendChild(prevBtn);

    // 页码（当前客户量级下最多 10 页，直接全量展示）
    for (let p = 1; p <= pages; p++) {
        const pageBtn = document.createElement('button');
        pageBtn.type = 'button';
        pageBtn.className = 'pager-btn' + (p === state.page ? ' current' : '');
        pageBtn.textContent = p;
        pageBtn.addEventListener('click', () => { state.page = p; render(); });
        pagerBar.appendChild(pageBtn);
    }

    // 下一页
    const nextBtn = document.createElement('button');
    nextBtn.type = 'button';
    nextBtn.className = 'pager-btn';
    nextBtn.textContent = '下一页';
    nextBtn.disabled = state.page >= pages;
    nextBtn.addEventListener('click', () => { state.page++; render(); });
    pagerBar.appendChild(nextBtn);
}

// 卡片分支展示复用 BRANCH_ENV_KEYS 的环境块顺序与中文标签

function renderEnvCard(env) {
    const card = document.createElement('div');
    card.className = 'form-section env-card compact';
    card.title = '点击进入详情';

    // 头部：客户名 + 别名
    const head = document.createElement('div');
    head.className = 'env-head';

    const nameEl = document.createElement('span');
    nameEl.className = 'env-name';
    nameEl.textContent = env.name;
    head.appendChild(nameEl);

    (env.alias || []).forEach(alias => {
        const tag = document.createElement('span');
        tag.className = 'alias-tag';
        tag.textContent = alias;
        head.appendChild(tag);
    });
    card.appendChild(head);

    // 标签（颜色可自选）
    if (env.tags && env.tags.length > 0) {
        const tagRow = document.createElement('div');
        tagRow.className = 'card-tag-row';
        env.tags.forEach(tag => {
            if (!tag.name) return;
            const chip = document.createElement('span');
            chip.className = 'tag-chip';
            chip.textContent = tag.name;
            chip.style.backgroundColor = tag.color || '#95a5a6';
            tagRow.appendChild(chip);
        });
        card.appendChild(tagRow);
    }

    // 代码分支：各环境块的项目/分支一览
    const branchRows = [];
    BRANCH_ENV_KEYS.forEach(({ key, label }) => {
        const code = env.environments && env.environments[key] && env.environments[key].code;
        if (!code || code.length === 0) return;
        code.forEach(entry => {
            if (!entry || (!entry.project && !entry.branch)) return;
            const row = document.createElement('div');
            row.className = 'branch-row';

            const envLabel = document.createElement('span');
            envLabel.className = 'branch-env branch-env-' + key;
            envLabel.textContent = label;
            row.appendChild(envLabel);

            const text = document.createElement('span');
            text.className = 'branch-text';
            text.textContent = entry.project ? entry.project + ' @ ' + entry.branch : entry.branch;
            row.appendChild(text);

            const copyBtn = document.createElement('button');
            copyBtn.type = 'button';
            copyBtn.className = 'icon-btn';
            copyBtn.textContent = '复制';
            copyBtn.addEventListener('click', e => {
                e.stopPropagation(); // 不触发卡片跳转
                copyText(text.textContent);
            });
            row.appendChild(copyBtn);

            branchRows.push(row);
        });
    });
    if (branchRows.length > 0) {
        const box = document.createElement('div');
        box.className = 'card-branch-box';
        branchRows.forEach(r => box.appendChild(r));
        card.appendChild(box);
    }

    // 整卡点击进详情
    card.addEventListener('click', () => {
        location.href = '/env.html?name=' + encodeURIComponent(env.name);
    });
    envList.appendChild(card);
}

// 页面权限门卫（用户体系 Task 6）：无权限不加载本页数据，整页换为无权限底图
(async () => {
    if (!(await guardPage())) return;

    // 人员映射：account -> 显示名（失败不阻塞列表加载，人员列回退显示账号本身）
    try {
        const usersResp = await api('/api/users');
        userMap = {};
        (usersResp && usersResp.users ? usersResp.users : []).forEach(u => {
            if (u && u.account) userMap[u.account] = u.name || u.account;
        });
    } catch (e) { /* 用户列表拉取失败：忽略，accountName 直接回退账号 */ }

    // 人员筛选下拉：项目经理 / 开发负责人（选项与用户管理页同源）
    fillPersonSelect(fProjectManager);
    fillPersonSelect(fDevOwner);

    applyView('table');
    loadList();
})();

// ===== 数据导入弹窗（客户列表页专属）：下载模板 + 选择文件导入 + 结果回显 =====
// 弹窗骨架复用全站共享的 people-picker-mask/people-picker/people-picker-head/people-picker-close
// （样式见 style.css），正文/结果区用导入专属类 import-*；DOM 懒构建，首次点击「导入」时创建

const importBtn = document.getElementById('import-btn');
let importMask = null; // 弹窗根节点（首次构建后复用）

// 构建导入弹窗 DOM 并挂到 body；返回遮罩节点。全用 textContent 填文案，无 innerHTML 注入面
function buildImportModal() {
    const mask = document.createElement('div');
    mask.className = 'people-picker-mask';
    // 显隐用内联 style 控制：.people-picker-mask 的 display:flex 在样式表中定义于 .hidden 之后，
    // 同优先级下会覆盖 display:none，导致靠 .hidden 类无法关闭弹窗（× 失灵的根因）
    mask.style.display = 'none';

    const picker = document.createElement('div');
    picker.className = 'people-picker import-picker';

    // 头部：标题 + 关闭钮
    const head = document.createElement('div');
    head.className = 'people-picker-head';
    const title = document.createElement('span');
    title.textContent = '导入客户数据';
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'people-picker-close';
    closeBtn.textContent = '×';
    closeBtn.title = '关闭';
    head.appendChild(title);
    head.appendChild(closeBtn);
    picker.appendChild(head);

    // 正文：导入说明 + 操作按钮 + 结果区
    const body = document.createElement('div');
    body.className = 'import-modal-body';

    const desc = document.createElement('div');
    desc.className = 'import-desc';
    desc.textContent = '导入说明：\n'
        + '1. 按行导入，第 1 行为表头，数据从第 2 行开始；客户名称已存在则更新该客户的对应字段，不存在则新建客户；\n'
        + '2. 必填项：客户名称、客户类型（SaaS/OP）、部署版本、产品类型（QMS/DMS/TMS，可多值）、项目状态、项目经理，缺失或取值不合法的行整行跳过；\n'
        + '3. 更新已有客户时，空白单元格不覆盖已有值。\n'
        + '建议先「下载导入模板」，第一列已预填未填写过四期字段的客户名称。';
    body.appendChild(desc);

    const actions = document.createElement('div');
    actions.className = 'import-actions';
    const templateBtn = document.createElement('button');
    templateBtn.type = 'button';
    templateBtn.className = 'btn';
    templateBtn.textContent = '下载导入模板';
    const fileBtn = document.createElement('button');
    fileBtn.type = 'button';
    fileBtn.className = 'btn btn-primary';
    fileBtn.textContent = '选择文件导入';
    const fileInput = document.createElement('input');
    fileInput.type = 'file';
    fileInput.accept = '.xlsx';
    fileInput.className = 'hidden';
    actions.appendChild(templateBtn);
    actions.appendChild(fileBtn);
    actions.appendChild(fileInput);
    body.appendChild(actions);

    const resultArea = document.createElement('div');
    resultArea.className = 'import-result hidden';
    body.appendChild(resultArea);

    picker.appendChild(body);
    mask.appendChild(picker);
    document.body.appendChild(mask);

    // 关闭：隐藏遮罩并清空上次结果与已选文件（× 与遮罩空白处点击共用）
    function closeModal() {
        mask.style.display = 'none';
        resultArea.className = 'import-result hidden';
        resultArea.innerHTML = '';
        fileInput.value = '';
    }
    closeBtn.addEventListener('click', closeModal);
    // 点击遮罩空白处（面板外）关闭；面板内点击因 target 不是 mask 不触发
    mask.addEventListener('click', e => {
        if (e.target === mask) closeModal();
    });

    // 下载模板：GET 带 Cookie 直接触发浏览器下载（后端 Content-Disposition attachment）
    templateBtn.addEventListener('click', () => {
        window.location.href = '/api/environments/import-template';
    });

    // 选择文件导入：file input 触发选文件，change 后上传
    fileBtn.addEventListener('click', () => fileInput.click());
    fileInput.addEventListener('change', () => {
        const file = fileInput.files && fileInput.files[0];
        if (file) doImportFile(file);
    });

    // 上传：multipart FormData（fetch 自动带 boundary），走共享 api() 封装（401/403/错误文案统一处理）
    async function doImportFile(file) {
        resultArea.className = 'import-result import-result-busy';
        resultArea.textContent = '正在导入「' + file.name + '」，请稍候…';
        const fd = new FormData();
        fd.append('file', file, file.name);
        try {
            const res = await api('/api/environments/import', { method: 'POST', body: fd });
            renderImportResult(res);
            loadList(); // 导入结果可能新增/修改客户，刷新列表数据
        } catch (e) {
            resultArea.className = 'import-result import-result-fail';
            resultArea.textContent = '导入失败：' + (e.message || '请稍后重试');
        } finally {
            fileInput.value = ''; // 同一文件可重复选择
        }
    }

    // 结果回显：成功/失败条数 + 失败明细「第 X 行：字段 — 原因」；
    // 整文件级错误（如表头不匹配）只显示该错误，不显示条数汇总
    function renderImportResult(res) {
        resultArea.className = 'import-result';
        resultArea.innerHTML = '';

        if (res && res.fileError) {
            const fileErr = document.createElement('div');
            fileErr.className = 'import-result-fail';
            fileErr.textContent = res.fileError;
            resultArea.appendChild(fileErr);
            return;
        }

        const summary = document.createElement('div');
        const ok = document.createElement('span');
        ok.className = 'import-result-ok';
        ok.textContent = '成功 ' + (res && res.success != null ? res.success : 0) + ' 条';
        summary.appendChild(ok);
        const fail = document.createElement('span');
        fail.className = 'import-result-fail';
        fail.textContent = '　失败 ' + (res && res.fail != null ? res.fail : 0) + ' 条';
        summary.appendChild(fail);
        resultArea.appendChild(summary);

        const errors = (res && res.errors) || [];
        if (errors.length > 0) {
            const label = document.createElement('div');
            label.textContent = '失败明细：';
            resultArea.appendChild(label);
            const list = document.createElement('ul');
            list.className = 'import-error-list';
            errors.forEach(err => {
                const li = document.createElement('li');
                li.textContent = '第 ' + err.row + ' 行：' + err.field + ' — ' + err.reason;
                list.appendChild(li);
            });
            resultArea.appendChild(list);
        }
    }

    return mask;
}

importBtn.addEventListener('click', () => {
    if (!importMask) importMask = buildImportModal();
    importMask.style.display = 'flex';
});
