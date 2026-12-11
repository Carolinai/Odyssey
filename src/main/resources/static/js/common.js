// 公共工具：请求封装、复制、toast 提示（列表页、表单页、RSA 工具页共用）

/** 请求 JSON 接口，非 2xx 时抛出含 message 的 Error；401 统一跳登录页（带来源地址） */
async function api(url, options) {
    const resp = await fetch(url, options);
    if (resp.status === 401 && !location.pathname.startsWith('/login.html')) {
        location.href = '/login.html?next=' + encodeURIComponent(location.pathname + location.search);
        const err = new Error('未登录');
        err.status = 401;
        throw err;
    }
    if (resp.status === 403) {
        // 已登录但无权限（用户体系 Task 6）：全局统一提示，不跳登录页（401 才是未登录）
        toast('无权限访问');
        const err = new Error('无权限访问');
        err.status = 403;
        throw err;
    }
    if (!resp.ok) {
        let message = '请求失败（HTTP ' + resp.status + '）';
        try {
            const body = await resp.json();
            if (body && body.message) message = body.message;
        } catch (e) { /* 忽略解析失败 */ }
        const err = new Error(message);
        err.status = resp.status;
        throw err;
    }
    const text = await resp.text();
    return text ? JSON.parse(text) : null;
}

/** 复制文本到剪贴板，成功后弹 toast */
async function copyText(text) {
    try {
        await navigator.clipboard.writeText(text);
        toast('已复制');
    } catch (e) {
        // 兼容非 HTTPS / 旧浏览器
        const input = document.createElement('textarea');
        input.value = text;
        document.body.appendChild(input);
        input.select();
        document.execCommand('copy');
        document.body.removeChild(input);
        toast('已复制');
    }
}

let toastTimer = null;
function toast(message) {
    let el = document.getElementById('odyssey-toast');
    if (!el) {
        el = document.createElement('div');
        el.id = 'odyssey-toast';
        el.className = 'toast';
        document.body.appendChild(el);
    }
    el.textContent = message;
    el.style.display = 'block';
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { el.style.display = 'none'; }, 1500);
}

// ---------- 全站左侧菜单 ----------
// 全局默认菜单（内置）；个人自定义存 localStorage，存在即整体覆盖默认。
// 支持两级：组节点带 children（key 以 group- 开头，供图标与展开状态识别），
// 子项结构与旧版平铺项一致（内置项带 key，自定义项只有 label/url）
const DEFAULT_MENUS = [
    // 「AI能力」一级组（菜单重排 v10）：置顶，汇聚 AI 相关页面；经验库从工单组移入
    { key: 'group-ai', label: 'AI能力', children: [
        { key: 'support', label: '智能支持', url: '/support.html' },
        { key: 'support-dashboard', label: '支持看板', url: '/support-dashboard.html' },
        { key: 'knowledge', label: '排查知识', url: '/knowledge.html' },
        { key: 'ticket-insights', label: '经验库', url: '/ticket-insights.html' }
    ] },
    { key: 'envs', label: '客户列表', url: '/' },
    { key: 'build-info', label: '构建信息', url: '/build-info.html' },
    { key: 'jenkins', label: 'Jenkins 视图', url: '/jenkins.html' },
    { key: 'group-ticket', label: '工单', children: [
        { key: 'ticket-dashboard', label: '工单看板', url: '/ticket-dashboard.html' },
        { key: 'ticket-reports', label: 'AI 报告', url: '/ticket-reports.html' },
        { key: 'ticket-prepair', label: '预修复单', url: '/ticket-prepair.html' },
        { key: 'ticket-qa', label: '工单问答', url: '/ticket-qa.html' },
        { key: 'ticket-sync', label: '工单同步', url: '/ticket-sync.html' }
    ] },
    { key: 'decrypt', label: 'RSA 工具', url: '/decrypt.html' },
    { key: 'feedback', label: '建议反馈', url: '/feedback.html' },
    { key: 'group-system', label: '系统', children: [
        { key: 'config', label: '全局配置', url: '/config.html' },
        // 项目组设置（菜单重排 v10）：管理类页面归入系统组，置于全局配置之后
        { key: 'project-groups', label: '项目组设置', url: '/group-management.html' },
        { key: 'menus', label: '菜单管理', url: '/menus.html' },
        { key: 'audit', label: '审计日志', url: '/audit.html' },
        // 用户管理（用户体系 Task 4）：仅 super_admin 权限集含 users 权限点，
        // 页面入口按 /users/me/permissions 下发（Task 6），其他角色看不到
        { key: 'users', label: '用户管理', url: '/users.html' },
        // 角色管理（用户体系 Task 5）：仅 super_admin 权限集含 roles 权限点，
        // 位置在用户管理之后（用户体系计划口径）
        { key: 'roles', label: '角色管理', url: '/roles.html' }
    ] }
];

const MENU_STORE_KEY = 'odyssey.menus.custom';
/** 内置菜单版本：结构调整或新增内置菜单项时 +1，落后的个人存档会自动迁移/补入。
 * v10 已被 M3 的「支持看板」平铺项占用（存量存档可能是 v10），故本次菜单重排取 v11。
 * v12：新增「用户管理」进系统组（用户体系 Task 4）——纯新增无重排，
 * 存档迁移走统一的「宁全勿缺」补新逻辑（addMissingBuiltins 会把缺项补进系统组末尾）
 * v13：新增「角色管理」进系统组、置于用户管理之后（用户体系 Task 5）——同为纯新增 */
const MENU_VERSION = 13;

// 把 DEFAULT_MENUS 中个人存档缺失的内置项补入：平铺项追加到末尾，组子项补到对应组 children 末尾。
// 按 key/url 判重（v10 起内置项都在组内，平铺与组子项都要查，防组内已有项被重复补成平铺），
// 尊重用户已有的排序与改名；组节点在存档中不存在时不凭空生成（尊重用户已删除整组）
function addMissingBuiltins(items) {
    const has = (key, url) => items.some(m => {
        if (!m) return false;
        if (m.key === key || (url && m.url === url)) return true;
        return (m.children || []).some(c => c && (c.key === key || (url && c.url === url)));
    });
    DEFAULT_MENUS.forEach(d => {
        if (!d.children) {
            if (!has(d.key, d.url)) {
                items.push(JSON.parse(JSON.stringify(d)));
            }
            return;
        }
        const group = items.find(m => m && m.key === d.key && Array.isArray(m.children));
        if (!group) return;
        d.children.forEach(c => {
            if (!group.children.some(x => x && (x.key === c.key || x.url === c.url))) {
                group.children.push(JSON.parse(JSON.stringify(c)));
            }
        });
    });
}

// v2→v3 迁移：把平铺的个人存档按内置组归拢成两级结构。
// 保留用户对子项的改名/排序/显隐（原对象引用直接搬入）；
// 组插在第一个被收集子项原来的位置；未匹配任何组的项保持原位；
// 组内一个子项都没匹配到时不生成该组（用户已全部删除则尊重其选择）
function migrateToGroups(items) {
    const inserts = [];       // {at: 插入下标, node: 组节点}
    const consumed = new Set();
    DEFAULT_MENUS.forEach(g => {
        if (!g.children) return;
        const keys = new Set(), urls = new Set();
        g.children.forEach(c => { keys.add(c.key); urls.add(c.url); });
        const first = items.findIndex(m => m && (keys.has(m.key) || urls.has(m.url)));
        if (first === -1) return;
        const children = [];
        items.forEach((m, i) => {
            if (m && (keys.has(m.key) || urls.has(m.url))) { children.push(m); consumed.add(i); }
        });
        inserts.push({ at: first, node: { key: g.key, label: g.label, children: children, visible: true } });
    });
    const out = [];
    items.forEach((m, i) => {
        const ins = inserts.find(x => x.at === i);
        if (ins) out.push(ins.node);
        if (!consumed.has(i)) out.push(m);
    });
    return out;
}

/** 读取个人菜单覆盖；未自定义或数据不合法时返回 null */
function loadMenuOverride() {
    try {
        const raw = JSON.parse(localStorage.getItem(MENU_STORE_KEY));
        // 兼容两种存档格式：旧版为纯数组（视为 v1），新版为 {version, items}
        let items, version;
        if (Array.isArray(raw)) {
            items = raw;
            version = 1;
        } else if (raw && Array.isArray(raw.items)) {
            items = raw.items;
            version = raw.version || 1;
        }
        if (!items || items.length === 0) return null;
        // 过滤 null/非对象项（手工编辑或历史脏数据），避免后续渲染抛错致侧栏整体失效
        const seenMenuSig = new Set();
        let dedupChanged = false;
        items = items.filter(m => {
            if (!m || typeof m !== 'object') return false;
            // 按 key/url 去重：历史版本迁移曾把「构建信息」重复插入平铺层，就地修复已污染存档
            const sig = (m.key || m.url) ? (m.key || '') + '|' + (m.url || '') : null;
            if (!sig) return true;
            if (seenMenuSig.has(sig)) { dedupChanged = true; return false; }
            seenMenuSig.add(sig);
            return true;
        });
        // 内置菜单地址变更时同步旧的个人覆盖（仅纠正未被用户改过的默认地址）
        items.forEach(m => {
            if (m && m.key === 'jenkins' && m.url === '/index.html?view=jenkins') {
                m.url = '/jenkins.html';
            }
        });
        // 存档落后于内置版本时（v5 起统一「宁全勿缺」口径）：先按需归拢组结构，再补入缺失的内置项。
        // 注意：补新会把用户此前主动删除的内置项翻回来——这是 v5 的有意取舍：
        // 旧迁移只对 version>=3 补新，v2 存档归拢后直接存成最新版本号，导致
        // 预修复单/工单问答/构建信息等后加项永久缺失（2026-11-21 服务器端实测）
        if (version < MENU_VERSION) {
            if (version < 3) {
                items = migrateToGroups(items);
            }
            // v5→v6：构建信息从工单组子项提升为一级菜单，置于 Jenkins 视图上方；
            // 组内已有则整项搬出（保留用户改名/显隐），仅当组内外都没有时由补新逻辑追加
            const ticketGroup = items.find(m => m && m.key === 'group-ticket' && Array.isArray(m.children));
            let flatInfo = items.find(m => m && (m.key === 'build-info' || m.url === '/build-info.html'));
            if (ticketGroup) {
                const idx = ticketGroup.children.findIndex(c =>
                        c && (c.key === 'build-info' || c.url === '/build-info.html'));
                if (idx >= 0) {
                    const moved = ticketGroup.children.splice(idx, 1)[0];
                    if (!flatInfo) flatInfo = moved;
                }
            }
            // 仅当构建信息是从工单组搬出（原存档没有平铺项）时才插到 Jenkins 上方；
            // 已是平铺项则保持原位，避免再次插入致菜单出现两个「构建信息」
            if (flatInfo && !items.includes(flatInfo)) {
                const at = items.findIndex(m => m && m.key === 'jenkins');
                items.splice(at >= 0 ? at : items.length, 0, flatInfo);
            }
            addMissingBuiltins(items);
            // 补新追加的构建信息在末尾，统一归位到 Jenkins 视图上方
            const info = items.find(m => m && (m.key === 'build-info' || m.url === '/build-info.html'));
            if (info) {
                const cur = items.indexOf(info);
                const jenkins = items.findIndex(m => m && m.key === 'jenkins');
                if (jenkins >= 0 && cur > jenkins) {
                    items.splice(cur, 1);
                    items.splice(items.findIndex(m => m && m.key === 'jenkins'), 0, info);
                }
            }
            // v6→v7：智能支持为新增一级菜单，补入（在末尾）后归位到菜单顶部，与 DEFAULT_MENUS 顺序一致
            const support = items.find(m => m && (m.key === 'support' || m.url === '/support.html'));
            if (support) {
                const cur = items.indexOf(support);
                if (cur > 0) {
                    items.splice(cur, 1);
                    items.unshift(support);
                }
            }
            // v7→v8：「排查知识」为新增一级菜单，addMissingBuiltins 补入在末尾后，归位到「智能支持」下方
            const knowledgeItem = items.find(m => m && (m.key === 'knowledge' || m.url === '/knowledge.html'));
            if (knowledgeItem) {
                const cur = items.indexOf(knowledgeItem);
                const supportIdx = items.findIndex(m => m && (m.key === 'support' || m.url === '/support.html'));
                if (supportIdx >= 0 && cur !== supportIdx + 1) {
                    items.splice(cur, 1);
                    items.splice(items.findIndex(m => m && (m.key === 'support' || m.url === '/support.html')) + 1, 0, knowledgeItem);
                }
            }
            // v8→v9：「项目组设置」为新增一级菜单，addMissingBuiltins 补入在末尾后，归位到「排查知识」下方
            const pgItem = items.find(m => m && (m.key === 'project-groups' || m.url === '/group-management.html'));
            if (pgItem) {
                const cur = items.indexOf(pgItem);
                const knowledgeIdx = items.findIndex(m => m && (m.key === 'knowledge' || m.url === '/knowledge.html'));
                if (knowledgeIdx >= 0 && cur !== knowledgeIdx + 1) {
                    items.splice(cur, 1);
                    items.splice(knowledgeIdx + 1, 0, pgItem);
                }
            }
            // v10→v11（菜单重排）：新增一级组「AI能力」置顶（智能支持/支持看板/排查知识/经验库），
            // 经验库移出工单组，项目组设置移入系统组（全局配置之后）。
            // 子项原对象搬入，保留用户改名/显隐；幂等——已在目标组内的项不重复搬。
            // 兼容两类存量：v9 平铺档案与 M3 v10 档案（支持看板为平铺项），统一归入新结构
            const collectItem = key => {
                // 收集该 key 的全部出现（工单组子项 + 平铺层），保留文档序首个，多余副本丢弃
                // ——历史迁移/补新可能产生双份（如系统组被补入 project-groups 的同时平铺层还有一份）
                const found = [];
                const ticketGroup = items.find(m => m && m.key === 'group-ticket' && Array.isArray(m.children));
                if (ticketGroup) {
                    for (let i = ticketGroup.children.length - 1; i >= 0; i--) {
                        const c = ticketGroup.children[i];
                        if (c && c.key === key) found.push(ticketGroup.children.splice(i, 1)[0]);
                    }
                }
                for (let i = items.length - 1; i >= 0; i--) {
                    if (items[i] && items[i].key === key) found.push(items.splice(i, 1)[0]);
                }
                return found.length ? found[found.length - 1] : null;
            };
            // 1) AI能力组：按内置顺序归位四个子项（存档已有的搬入，缺失的用内置定义补）
            const aiGroup = items.find(m => m && m.key === 'group-ai' && Array.isArray(m.children))
                || { key: 'group-ai', label: 'AI能力', children: [], visible: true };
            const aiDefault = DEFAULT_MENUS.find(m => m.key === 'group-ai');
            aiDefault.children.forEach(def => {
                if (aiGroup.children.some(c => c && (c.key === def.key || c.url === def.url))) return;
                aiGroup.children.push(collectItem(def.key) || JSON.parse(JSON.stringify(def)));
            });
            const aiIdx = items.indexOf(aiGroup);
            if (aiIdx > 0) items.splice(aiIdx, 1); // 摘出旧位置
            if (aiIdx !== 0) items.unshift(aiGroup); // 置顶（已在其位则不动）
            // 2) 项目组设置归入系统组：先清平铺层/工单组冗余（前一步 addMissingBuiltins
            // 可能已按默认把一份补进系统组，同时平铺层还有一份——以系统组内为准）
            const sysGroup = items.find(m => m && m.key === 'group-system' && Array.isArray(m.children));
            const pgFlat = collectItem('project-groups');
            if (sysGroup && !sysGroup.children.some(c => c && c.key === 'project-groups')) {
                const pg = pgFlat || JSON.parse(JSON.stringify(
                    DEFAULT_MENUS.find(m => m.key === 'group-system').children.find(c => c.key === 'project-groups')));
                const cfgIdx = sysGroup.children.findIndex(c => c && c.key === 'config');
                sysGroup.children.splice(cfgIdx >= 0 ? cfgIdx + 1 : 0, 0, pg);
            }
            saveMenuOverride(items); // 以当前版本重新存档
        } else if (dedupChanged) {
            saveMenuOverride(items); // 版本已最新但清除了历史重复项：就地重存
        }
        return items;
    } catch (e) {
        return null;
    }
}

function saveMenuOverride(items) {
    localStorage.setItem(MENU_STORE_KEY, JSON.stringify({ version: MENU_VERSION, items: items }));
}

function clearMenuOverride() {
    localStorage.removeItem(MENU_STORE_KEY);
}

// ---------- 权限快照与菜单过滤（用户体系 Task 6） ----------
// 每次页面加载实拉 GET /api/users/me/permissions（{permissions:[权限点key], hasJenkins, role, name}）：
// 不做跨页面缓存（冒烟缺陷终版口径）——管理员改角色权限后，用户下一次刷新立刻生效；
// 代价是每页多一次毫秒级 GET（本地 SQLite，可接受）。页内 _permPromise 去重：
// 同一次页面生命周期（renderSidebar/guardPage 并发调用）只拉一次。
// clearPermissionCache 在登录成功/注销时调用（清 _permPromise，登录/注销时序双保险）。

let _permPromise = null;   // 本页权限快照请求的去重句柄
let _mePromise = null;     // 本页 /api/auth/me 请求的去重句柄（侧栏用户卡片用）
let _permData = null;      // 本页已拉取的权限快照（currentMenus 过滤用）

/** 当前登录用户（本页去重缓存）：侧栏用户卡片用 */
function loadMe() {
    if (_mePromise) return _mePromise;
    _mePromise = api('/api/auth/me').then(me => {
        if (!me || !me.user) { _mePromise = null; return null; } // 未登录不缓存空结果
        return me;
    }).catch(() => { _mePromise = null; return null; });
    return _mePromise;
}

/**
 * 当前用户权限快照（每次页面加载实拉，不读任何缓存）。
 * hasJenkins 随响应实时（本地/Jenkins 通道会话差异天然最新）。
 * 失败语义：resolve null 且不缓存失败态（同页后续调用可重试）；调用方对 null 放行、
 * 由各页 API 403 兜底（纵深不变）。
 */
function loadMyPermissions() {
    if (_permPromise) return _permPromise;
    _permPromise = api('/api/users/me/permissions').then(data => {
        if (data && Array.isArray(data.permissions)) _permData = data;
        return data;
    }).catch(() => {
        _permPromise = null; // 拉取失败不缓存：后续重渲染（菜单页保存等）可重试
        return null;
    });
    return _permPromise;
}

/** 清除权限快照请求句柄（登录成功、注销时调用；跨页面已无缓存，此处为时序双保险） */
function clearPermissionCache() {
    _permPromise = null;
}

// 全部页面权限点（与后端 PermissionRegistry.ALL_PAGE_KEYS 同源，20 个）：
// 仅这份清单内的菜单/页面 key 参与权限过滤，自定义菜单项与分组 key 一律不做权限过滤
const PAGE_PERMISSION_KEYS = [
    'support', 'support-dashboard', 'knowledge', 'ticket-insights',
    'ticket-dashboard', 'ticket-reports', 'ticket-prepair', 'ticket-qa', 'ticket-sync',
    'env', 'build-info', 'jenkins', 'rsa', 'feedback',
    'audit', 'config', 'group-management', 'menus', 'users', 'roles'
];

// 菜单/页面 key → 权限点 key 映射：两者命名不一致的项在此登记，其余内置项同源同名
const MENU_PERMISSION_KEYS = {
    envs: 'env',                          // 客户列表（权限点：环境管理 env）
    decrypt: 'rsa',                       // RSA 工具（权限点：rsa）
    'project-groups': 'group-management'  // 项目组设置（权限点：group-management）
};

/**
 * 菜单权限过滤（用户体系 Task 6 口径：可见集 = 自定义存档 ∩ 权限集）：
 * - 页面权限点对应的菜单项不在权限集内则隐藏；自定义菜单项/分组不做权限过滤；
 * - hasJenkins=false 时隐藏「Jenkins 视图」（即使权限集含——Jenkins 页面需要个人凭据）；
 * - 组内子项全部被隐藏时整组隐藏。
 * perm 为 null（快照拉取失败）时仅按 visible 显隐开关过滤：宁可显示、
 * 交给后端 403 兜底，不白屏侧栏。
 */
function filterMenusByPermission(menus, perm) {
    const allow = perm && Array.isArray(perm.permissions) ? new Set(perm.permissions) : null;
    const hasJenkins = !perm || perm.hasJenkins !== false;
    const allowed = item => {
        if (!allow) return true; // 快照不可得：不做权限过滤（页面 403 兜底）
        if (!item || !item.key) return true; // 自定义菜单项无内置 key：仅受显隐开关控制
        const pk = MENU_PERMISSION_KEYS[item.key] || item.key;
        if (PAGE_PERMISSION_KEYS.indexOf(pk) < 0) return true; // 分组/自定义 key：不做权限过滤
        if (item.key === 'jenkins') return hasJenkins && allow.has('jenkins');
        return allow.has(pk);
    };
    const out = [];
    menus.forEach(m => {
        if (!m) return;
        if (Array.isArray(m.children)) {
            if (m.visible === false) return;
            const children = m.children.filter(c => c && c.visible !== false && allowed(c));
            if (children.length === 0) return; // 组内全部隐藏：整组隐藏
            out.push(Object.assign({}, m, { children: children }));
        } else if (m.visible !== false && allowed(m)) {
            out.push(m);
        }
    });
    return out;
}

/**
 * 页面级权限门卫（用户体系 Task 6 补强，与菜单过滤同口径双保险）：
 * 各页面 init 最开头 await guardPage()——页面 key 取 body 的 data-page（可显式传参覆盖）。
 * - key 不映射到页面权限点（personal 等登录即可页面）→ 放行；
 * - jenkins：hasJenkins 且权限集含 jenkins；其余页面：权限集含对应权限点；
 * - 快照拉取失败（null）→ 放行：菜单入口已隐藏，直连 URL 由页面 API 403 兜底（纵深不变）。
 * 无权限 → 主内容区替换为居中底图（锁图标 + 提示文案 + 返回按钮）并返回 false，
 * 调用方据此跳过后续 init（数据请求不再发出）。403 API 兜底保留（纵深）。
 */
async function guardPage(pageKey) {
    const key = pageKey || document.body.dataset.page || '';
    const perm = await loadMyPermissions();
    if (!perm || !Array.isArray(perm.permissions)) return true;
    const allow = new Set(perm.permissions);
    const hasJenkins = perm.hasJenkins !== false;
    const pk = MENU_PERMISSION_KEYS[key] || key;
    if (PAGE_PERMISSION_KEYS.indexOf(pk) < 0) return true; // 非页面权限点：登录即可
    const ok = key === 'jenkins' ? (hasJenkins && allow.has('jenkins')) : allow.has(pk);
    if (ok) return true;

    // 整页替换为「无权限」底图；锁图标与全站菜单 SVG 同风格（细线 stroke，蓝灰着色走 CSS）
    const main = document.querySelector('main.container') || document.body;
    main.innerHTML = '';
    const box = document.createElement('div');
    box.className = 'no-perm-box';
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '1.6');
    svg.setAttribute('stroke-linecap', 'round');
    svg.setAttribute('stroke-linejoin', 'round');
    svg.classList.add('no-perm-icon');
    svg.innerHTML = '<rect x="4" y="11" width="16" height="9" rx="2" ry="2"/>' // 常量字符串，无注入面
        + '<path d="M8 11V7a4 4 0 0 1 8 0v4"/>';
    box.appendChild(svg);
    const text = document.createElement('p');
    text.className = 'no-perm-text';
    text.textContent = '无权限，请联系管理员开通权限';
    box.appendChild(text);
    const back = document.createElement('button');
    back.type = 'button';
    back.className = 'btn btn-plain';
    back.textContent = '返回首页';
    back.addEventListener('click', () => { location.href = '/'; });
    box.appendChild(back);
    main.appendChild(box);
    return false;
}

/** 当前生效的菜单：个人自定义 > 全局默认；visible === false 的项不显示。
 * 权限过滤收敛在此（Task 6 修复）：_permData 就绪后自动叠加权限集过滤，
 * 任何调用方（renderSidebar / 红点轮询 / 未来新增）拿到的都是过滤后的视图；
 * 菜单管理页编辑用 loadMenuOverride()/DEFAULT_MENUS 直取，不受影响。 */
function currentMenus() {
    return filterMenusByPermission(loadMenuOverride() || DEFAULT_MENUS, _permData);
}

// 内置菜单图标（细线 SVG，颜色随菜单文字）；自定义菜单项统一用链环图标
const MENU_ICONS = {
    'group-ai': '<rect x="4" y="4" width="16" height="16" rx="2" ry="2"/><rect x="9" y="9" width="6" height="6"/><line x1="9" y1="1" x2="9" y2="4"/><line x1="15" y1="1" x2="15" y2="4"/><line x1="9" y1="20" x2="9" y2="23"/><line x1="15" y1="20" x2="15" y2="23"/><line x1="20" y1="9" x2="23" y2="9"/><line x1="20" y1="14" x2="23" y2="14"/><line x1="1" y1="9" x2="4" y2="9"/><line x1="1" y1="14" x2="4" y2="14"/>',
    support: '<path d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z"/>',
    'support-dashboard': '<path d="M21.21 15.89A10 10 0 1 1 8 2.83"/><path d="M22 12A10 10 0 0 0 12 2v10z"/>',
    knowledge: '<path d="M9 18h6"/><path d="M10 21h4"/><path d="M12 3a6 6 0 0 0-3.9 10.6c.6.6.9 1.3.9 2.1v.3h6v-.3c0-.8.3-1.5.9-2.1A6 6 0 0 0 12 3z"/>',
    'project-groups': '<path d="M16 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/><circle cx="8.5" cy="7" r="4"/><line x1="20" y1="8" x2="20" y2="14"/><line x1="23" y1="11" x2="17" y2="11"/>',
    envs: '<path d="M17 21v-2a4 4 0 0 0-4-4H7a4 4 0 0 0-4 4v2"/><circle cx="10" cy="7" r="4"/><path d="M23 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
    jenkins: '<rect x="2" y="3" width="20" height="14" rx="2" ry="2"/><line x1="8" y1="21" x2="16" y2="21"/><line x1="12" y1="17" x2="12" y2="21"/>',
    decrypt: '<path d="M21 2l-2 2m-7.61 7.61a5.5 5.5 0 1 1-7.778 7.778 5.5 5.5 0 0 1 7.777-7.777zm0 0L15.5 7.5m0 0l3 3L22 7l-3-3m-3.5 3.5L19 4"/>',
    config: '<line x1="4" y1="21" x2="4" y2="14"/><line x1="4" y1="10" x2="4" y2="3"/><line x1="12" y1="21" x2="12" y2="12"/><line x1="12" y1="8" x2="12" y2="3"/><line x1="20" y1="21" x2="20" y2="16"/><line x1="20" y1="12" x2="20" y2="3"/><line x1="1" y1="14" x2="7" y2="14"/><line x1="9" y1="8" x2="15" y2="8"/><line x1="17" y1="16" x2="23" y2="16"/>',
    menus: '<line x1="3" y1="6" x2="21" y2="6"/><line x1="3" y1="12" x2="21" y2="12"/><line x1="3" y1="18" x2="21" y2="18"/>',
    'ticket-sync': '<path d="M23 4v6h-6"/><path d="M1 20v-6h6"/><path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"/>',
    'build-info': '<rect x="2" y="2" width="20" height="8" rx="2" ry="2"/><rect x="2" y="14" width="20" height="8" rx="2" ry="2"/><line x1="6" y1="6" x2="6.01" y2="6"/><line x1="6" y1="18" x2="6.01" y2="18"/>',
    'ticket-dashboard': '<line x1="6" y1="20" x2="6" y2="14"/><line x1="12" y1="20" x2="12" y2="8"/><line x1="18" y1="20" x2="18" y2="4"/>',
    'ticket-reports': '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/><line x1="16" y1="13" x2="8" y2="13"/><line x1="16" y1="17" x2="8" y2="17"/><polyline points="10 9 9 10 8 9"/>',
    'ticket-prepair': '<path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z"/>',
    'ticket-qa': '<circle cx="12" cy="12" r="10"/><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"/><line x1="12" y1="17" x2="12.01" y2="17"/>',
    'group-ticket': '<path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"/><rect x="8" y="2" width="8" height="4" rx="1" ry="1"/>',
    'group-system': '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z"/>',
    'ticket-insights': '<path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"/><path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z"/>',
    feedback: '<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/><line x1="8" y1="8" x2="16" y2="8"/><line x1="8" y1="12" x2="13" y2="12"/>',
    users: '<path d="M17 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M23 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
    custom: '<path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/>'
};

function menuIconSvg(iconKey) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '2');
    svg.setAttribute('stroke-linecap', 'round');
    svg.setAttribute('stroke-linejoin', 'round');
    svg.classList.add('menu-svg');
    svg.innerHTML = MENU_ICONS[iconKey] || MENU_ICONS.custom;
    return svg;
}

// ---------- 菜单红点（badge）----------
// 各页面可给菜单项挂待办数角标（当前仅「智能支持」挂待认领数）：
// 数值存 localStorage（跨页面保持），DOM 上由 buildMenuLink 渲染 / setMenuBadge 就地更新。

const MENU_BADGE_KEY = 'odyssey.menu.badges';

/** 读取全部角标数值 {key: count}；存储缺失/损坏按空处理 */
function menuBadgeMap() {
    try {
        const map = JSON.parse(localStorage.getItem(MENU_BADGE_KEY));
        return (map && typeof map === 'object' && !Array.isArray(map)) ? map : {};
    } catch (e) { return {}; }
}

/** 某菜单项当前角标数值（无角标为 0） */
function menuBadgeCount(key) {
    return menuBadgeMap()[key] || 0;
}

/** 构造角标元素（数量在 setMenuBadge / buildMenuLink 里填） */
function buildMenuBadge() {
    const b = document.createElement('span');
    b.className = 'menu-badge';
    return b;
}

/**
 * 设置某菜单项的角标数值并同步侧栏 DOM。
 * count ≤ 0 时移除角标；超过 99 显示 99+。存储失败不影响 DOM 更新。
 */
function setMenuBadge(key, count) {
    count = Math.max(0, Number(count) || 0);
    const map = menuBadgeMap();
    map[key] = count;
    try { localStorage.setItem(MENU_BADGE_KEY, JSON.stringify(map)); } catch (e) { /* 忽略存储失败 */ }
    document.querySelectorAll('#sidebar [data-menu-key="' + key + '"]').forEach(link => {
        let b = link.querySelector('.menu-badge');
        if (count > 0) {
            if (!b) { b = buildMenuBadge(); link.appendChild(b); }
            b.textContent = count > 99 ? '99+' : String(count);
        } else if (b) {
            b.remove();
        }
    });
    refreshGroupBadges(); // 子项角标变化后同步上浮到组头的汇总角标
}

/**
 * 分组头汇总角标：组收起时子项不可见，把组内子项角标之和显示在组头上（展开后由 CSS 隐藏）。
 * 子项角标变化（setMenuBadge）与侧栏重渲染（renderSidebar）后调用。
 */
function refreshGroupBadges() {
    document.querySelectorAll('#sidebar .menu-group').forEach(group => {
        const head = group.querySelector('.menu-group-head');
        if (!head) return;
        let total = 0;
        group.querySelectorAll('[data-menu-key]').forEach(el => { total += menuBadgeCount(el.dataset.menuKey); });
        let b = head.querySelector('.menu-badge');
        if (total > 0) {
            if (!b) { b = buildMenuBadge(); head.insertBefore(b, head.querySelector('.menu-chev')); }
            b.textContent = total > 99 ? '99+' : String(total);
        } else if (b) {
            b.remove();
        }
    });
}

// 红点样式就地注入一次（角标属通用菜单能力，避免为此改动全站样式表）
(function ensureMenuBadgeStyle() {
    if (document.getElementById('odyssey-menu-badge-style')) return;
    const st = document.createElement('style');
    st.id = 'odyssey-menu-badge-style';
    st.textContent = [
        'a.menu-link { position: relative; }',
        '.menu-badge {',
        '    margin-left: auto; flex-shrink: 0;',
        '    background: #e74c3c; color: #fff; font-size: 11px; line-height: 1;',
        '    border-radius: 9px; padding: 3px 7px; font-weight: 600;',
        '}',
        '.menu-sub-link .menu-badge { margin-left: 6px; }',
        '/* 分组头角标：汇总组内子项待办数；组展开时子项各自显示，组头角标隐藏 */',
        '.menu-group-head { position: relative; }',
        '.menu-group-head .menu-badge { margin-left: 6px; }',
        '.menu-group.open .menu-group-head .menu-badge { display: none; }',
        '/* 收起态：角标缩为图标右上角小圆点数字 */',
        'body.sidebar-collapsed .menu-badge {',
        '    position: absolute; top: 1px; right: 3px; margin-left: 0;',
        '    padding: 1px 4px; font-size: 10px;',
        '}'
    ].join('\n');
    document.head.appendChild(st);
})();

// 「转派给我」红点轮询：任何页面每 30s 拉一次 forwarded-count（owner=me 且 forwarded），
// 把待处理数挂到「智能支持」菜单项上（优化轮：红点语义由「待认领」改为「转派给我」）
let badgePollStarted = false;
function startBadgePoll(menus) {
    if (badgePollStarted) return;
    // 菜单被用户隐藏（或角色无权限被过滤）时不轮询
    const list = menus || currentMenus();
    const hasSupport = list.some(m => m.key === 'support'
        || (m.children || []).some(c => c && c.key === 'support'));
    if (!hasSupport) return;
    badgePollStarted = true;
    const poll = async () => {
        try {
            const data = await api('/api/support/forwarded-count');
            setMenuBadge('support', data && typeof data.count === 'number' ? data.count : 0);
        } catch (e) { /* 瞬时失败保留上次数值 */ }
    };
    poll();
    setInterval(poll, 30000);
}

// Odyssey 品牌 logo：罗盘造型（呼应「奥德赛」的航程主题），蓝渐变圆环 + 导航指针
function brandLogoSvg() {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.classList.add('brand-logo');
    svg.innerHTML = '<defs><linearGradient id="odyssey-logo-g" x1="0" y1="0" x2="1" y2="1">'
        + '<stop offset="0" stop-color="#5dade2"/><stop offset="1" stop-color="#2e86c1"/></linearGradient></defs>'
        + '<circle cx="12" cy="12" r="9.5" fill="none" stroke="url(#odyssey-logo-g)" stroke-width="2"/>'
        + '<path d="M16.2 7.8 L13.2 13.2 L7.8 16.2 L10.8 10.8 Z" fill="url(#odyssey-logo-g)" '
        + 'stroke="#fff" stroke-width="0.8" stroke-linejoin="round"/>'
        + '<circle cx="12" cy="12" r="1" fill="#fff"/>';
    return svg;
}

// 组展开状态：按组 key 记忆，默认收起；存 localStorage
const MENU_GROUP_STATE_KEY = 'odyssey.sidebar.groups';
function loadMenuGroupState() {
    try {
        const raw = JSON.parse(localStorage.getItem(MENU_GROUP_STATE_KEY));
        return (raw && typeof raw === 'object' && !Array.isArray(raw)) ? raw : {};
    } catch (e) { return {}; }
}
function saveMenuGroupState(state) {
    try { localStorage.setItem(MENU_GROUP_STATE_KEY, JSON.stringify(state)); } catch (e) { /* 忽略存储失败 */ }
}

// 平铺菜单链接（组子项与顶层项共用）；item 为菜单项，parent 为所属组（有值时加子项缩进样式）
function buildMenuLink(item, parent) {
    const page = document.body.dataset.page || '';
    const link = document.createElement('a');
    link.className = 'menu-link';
    if (parent) link.classList.add('menu-sub-link');
    link.href = item.url;
    link.title = item.label || item.url; // 收起状态下悬停可看全名
    if (item.key) link.dataset.menuKey = item.key; // 红点更新按 key 定位菜单项
    link.appendChild(menuIconSvg(item.key));
    const text = document.createElement('span');
    text.className = 'menu-text';
    text.textContent = item.label;
    link.appendChild(text);
    // 有待办角标时挂上（数量为 0 不渲染）
    if (item.key && menuBadgeCount(item.key) > 0) {
        const badge = buildMenuBadge();
        badge.textContent = menuBadgeCount(item.key) > 99 ? '99+' : String(menuBadgeCount(item.key));
        link.appendChild(badge);
    }
    // 当前页高亮：内置项按 key，自定义项按地址（带查询串与不带都试）
    const hit = item.key ? item.key === page
        : (item.url === location.pathname + location.search || item.url === location.pathname);
    if (hit) link.classList.add('active');
    return link;
}

// 分组节点：组头按钮（图标+名称+子项数+箭头）+ 子项容器；默认收起，当前页在组内时强制展开
function buildMenuGroup(menu, page) {
    const children = (menu.children || []).filter(c => c.visible !== false);
    const wrap = document.createElement('div');
    wrap.className = 'menu-group';
    if (children.length === 0) return wrap; // 子项全部隐藏/为空：整组不渲染

    const state = loadMenuGroupState();
    // 当前页是否属于本组：内置子项按 key，自定义子项按地址
    const pageInGroup = children.some(c => c.key ? c.key === page
        : (c.url === location.pathname + location.search || c.url === location.pathname));
    const open = pageInGroup || state[menu.key] === true;

    const head = document.createElement('button');
    head.type = 'button';
    head.className = 'menu-link menu-group-head';
    if (pageInGroup) head.classList.add('group-active');
    head.title = menu.label;
    head.appendChild(menuIconSvg(menu.key));
    const text = document.createElement('span');
    text.className = 'menu-text';
    text.textContent = menu.label;
    head.appendChild(text);
    const count = document.createElement('span');
    count.className = 'menu-count menu-text';
    count.textContent = children.length;
    head.appendChild(count);
    const chev = document.createElement('span');
    chev.className = 'menu-chev';
    chev.textContent = '▸';
    head.appendChild(chev);
    head.addEventListener('click', () => {
        const next = !wrap.classList.contains('open');
        const s = loadMenuGroupState();
        s[menu.key] = next;
        saveMenuGroupState(s);
        wrap.classList.toggle('open', next);
    });

    const itemsBox = document.createElement('div');
    itemsBox.className = 'menu-group-items';
    children.forEach(c => {
        const link = buildMenuLink(c, menu);
        itemsBox.appendChild(link);
    });

    wrap.appendChild(head);
    wrap.appendChild(itemsBox);
    if (open) wrap.classList.add('open');
    return wrap;
}

// 自定义滚动滑块：原生滚动条已隐藏（占宽为 0），滑块为覆盖层，悬停菜单区时显示。
// 滑块在滚动容器内部，absolute 定位随内容滚动，因此 top 需叠加 scrollTop 同步
function initSideNavThumb(nav) {
    if (!nav || nav.dataset.thumbInit) return;
    nav.dataset.thumbInit = '1';
    const thumb = document.createElement('div');
    thumb.className = 'side-nav-thumb';
    nav.appendChild(thumb);
    function sync() {
        const total = nav.scrollHeight, visible = nav.clientHeight;
        if (total <= visible + 1) { thumb.style.display = 'none'; return; }
        thumb.style.display = 'block';
        const h = Math.max(24, visible * visible / total); // 滑块长度按可见比例，最短 24px
        const maxTop = visible - h;
        const ratio = nav.scrollTop / (total - visible);
        thumb.style.height = h + 'px';
        thumb.style.top = (nav.scrollTop + ratio * maxTop) + 'px';
    }
    nav.addEventListener('scroll', sync, { passive: true });
    // 分组展开/收起会改变内容高度，点击后下一帧重新测量
    nav.addEventListener('click', () => requestAnimationFrame(sync));
    nav.addEventListener('mouseenter', sync);
    sync();
}


// 渲染左侧菜单栏。各页面布局为 <div class="layout"><aside id="sidebar"> + <main class="container">；
// body 的 data-page 标注当前页（内置菜单 key），用于高亮；自定义项按地址匹配。
// 支持收起：品牌只留 logo、菜单只留图标，状态记忆在本浏览器
async function renderSidebar() {
    const side = document.getElementById('sidebar');
    if (!side) return;
    const page = document.body.dataset.page || '';
    let collapsed = false;
    try {
        collapsed = localStorage.getItem('odyssey.sidebar.collapsed') === '1';
    } catch (e) { /* 忽略存储失败 */ }
    document.body.classList.toggle('sidebar-collapsed', collapsed);
    side.innerHTML = '';

    const brand = document.createElement('div');
    brand.className = 'side-brand';
    const brandLink = document.createElement('a');
    brandLink.href = '/';
    brandLink.title = 'Odyssey';
    brandLink.appendChild(brandLogoSvg());
    const brandText = document.createElement('span');
    brandText.className = 'menu-text';
    brandText.textContent = 'Odyssey';
    brandLink.appendChild(brandText);
    brand.appendChild(brandLink);
    side.appendChild(brand);

    // 菜单项统一收进独立滚动区：菜单再长也只在中间区域滚动，底部按钮和用户卡片固定不动
    await loadMyPermissions();
    const menus = currentMenus();
    const nav = document.createElement('nav');
    nav.className = 'side-nav';
    menus.forEach(menu => {
        if (menu.children) { nav.appendChild(buildMenuGroup(menu, page)); return; }
        // 顶层平铺项：parent 传 null，不加子项缩进样式；高亮逻辑在 buildMenuLink 内
        nav.appendChild(buildMenuLink(menu, null));
    });
    side.appendChild(nav);
    initSideNavThumb(nav); // 挂自定义滚动滑块（悬停显示）
    refreshGroupBadges(); // 菜单刚渲染，把已有角标汇总到组头上

    // 底部收起/展开切换
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'side-toggle';
    toggle.textContent = collapsed ? '»' : '«';
    toggle.title = collapsed ? '展开菜单' : '收起菜单';
    toggle.addEventListener('click', () => {
        const next = !document.body.classList.contains('sidebar-collapsed');
        document.body.classList.toggle('sidebar-collapsed', next);
        try {
            localStorage.setItem('odyssey.sidebar.collapsed', next ? '1' : '0');
        } catch (e) { /* 忽略存储失败 */ }
        renderSidebar();
    });
    side.appendChild(toggle);

    // 最底部用户卡片：展示当前登录用户（中文显示名 + 账号），点卡片/「个人中心」进个人信息页
    loadMe().then(me => {
        if (me && me.user) side.appendChild(buildUserCard(me.name || me.user, me.user));
    }).catch(() => { /* 未登录：api() 已统一跳登录页 */ });

    // 待认领红点轮询（有「智能支持」菜单才启动）——传过滤后的菜单，无权限不轮询
    startBadgePoll(menus);
}

/** 系统风格确认弹窗：页面居中，确定/取消，Esc 或点击遮罩等同取消；返回 Promise<boolean> */
function appConfirm(message) {
    return new Promise(resolve => {
        const mask = document.createElement('div');
        mask.className = 'app-confirm-mask';
        mask.innerHTML =
            '<div class="app-confirm-box">' +
            '  <p></p>' +
            '  <div class="app-confirm-actions">' +
            '    <button type="button" class="btn btn-plain">取消</button>' +
            '    <button type="button" class="btn btn-primary">确定</button>' +
            '  </div>' +
            '</div>';
        mask.querySelector('p').textContent = message; // textContent 防注入
        function done(value) {
            document.removeEventListener('keydown', onKey);
            mask.remove();
            resolve(value);
        }
        function onKey(e) {
            if (e.key === 'Escape') done(false);
        }
        mask.querySelector('.btn-plain').addEventListener('click', () => done(false));
        mask.querySelector('.btn-primary').addEventListener('click', () => done(true));
        mask.addEventListener('click', e => { if (e.target === mask) done(false); });
        document.addEventListener('keydown', onKey);
        document.body.appendChild(mask);
    });
}

/** 侧栏底部用户卡片：头像 + 显示名/账号，下方「个人中心」「注销」按钮 */
function buildUserCard(displayName, account) {
    const card = document.createElement('div');
    card.className = 'user-card';

    const main = document.createElement('div');
    main.className = 'user-card-main';
    main.title = '个人中心';
    main.addEventListener('click', () => { location.href = '/personal.html'; });

    const avatar = document.createElement('div');
    avatar.className = 'user-card-avatar';
    avatar.textContent = displayName.charAt(0);
    main.appendChild(avatar);

    const info = document.createElement('div');
    info.className = 'user-card-info';
    const name = document.createElement('div');
    name.className = 'user-card-name';
    name.textContent = displayName;
    const sub = document.createElement('div');
    sub.className = 'user-card-sub';
    sub.textContent = account;
    info.appendChild(name);
    info.appendChild(sub);
    main.appendChild(info);
    card.appendChild(main);

    const actions = document.createElement('div');
    actions.className = 'user-card-actions';
    const centerBtn = document.createElement('button');
    centerBtn.type = 'button';
    centerBtn.textContent = '个人中心';
    centerBtn.addEventListener('click', () => { location.href = '/personal.html'; });
    const logoutBtn = document.createElement('button');
    logoutBtn.type = 'button';
    logoutBtn.textContent = '注销';
    logoutBtn.addEventListener('click', async () => {
        if (!(await appConfirm('确认注销当前登录？'))) return;
        try {
            await api('/api/auth/logout', { method: 'POST' });
        } catch (e) { /* 会话已失效也继续跳转 */ }
        clearPermissionCache(); // 清权限快照缓存，下次登录重新拉取
        location.href = '/login.html';
    });
    actions.appendChild(centerBtn);
    actions.appendChild(logoutBtn);
    card.appendChild(actions);

    return card;
}

document.addEventListener('DOMContentLoaded', renderSidebar);

/** 构造一条审计日志行：时间 | 用户名称(中文) | 账号 | 事件徽标 | 信息类型 | 字段与值 */
function buildAuditRow(entry) {
    const row = document.createElement('div');
    row.className = 'audit-row';

    const time = document.createElement('span');
    time.className = 'audit-time';
    time.textContent = entry.time || '';
    row.appendChild(time);

    const userName = document.createElement('span');
    userName.className = 'audit-user';
    userName.textContent = entry.user_name || '';
    row.appendChild(userName);

    const user = document.createElement('span');
    user.className = 'audit-account';
    user.textContent = entry.user || '';
    row.appendChild(user);

    const evt = entry.event || '';
    const event = document.createElement('span');
    event.className = 'audit-event audit-event-'
        + (evt === '新增' ? 'create' : (evt === '删除' ? 'delete' : 'update'));
    event.textContent = evt;
    row.appendChild(event);

    const module = document.createElement('span');
    module.className = 'audit-module';
    module.textContent = entry.module || '';
    row.appendChild(module);

    const desc = document.createElement('span');
    desc.className = 'audit-desc';
    desc.textContent = entry.description || '';
    row.appendChild(desc);

    return row;
}

// ---------- 全局配置（懒加载缓存；详情页唤起按钮等处使用） ----------
let _globalConfigPromise = null;
function loadGlobalConfig() {
    if (!_globalConfigPromise) {
        _globalConfigPromise = api('/api/config').catch(() => ({}));
    }
    return _globalConfigPromise;
}

/**
 * 轻量 Markdown 渲染（AI 报告/经验为受控生成内容，结构固定：标题/列表/引用/分隔线/粗体/行内代码/表格）。
 * 先整体转义 HTML 再做替换，防注入。报告页与经验库页共用。
 * 表格语法（优化单 6）：| 起止的行 + 下一行 ---|--- 分隔行 → <table>；空单元格容错，列数按表头对齐。
 */
function renderMd(md) {
    const esc = s => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    const inline = s => esc(s)
        .replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>')
        .replace(/`([^`]+)`/g, '<code>$1</code>');
    // 表格行拆单元格：去首 | 与尾 |（尾 | 允许缺省）后按 | 切分，单元格内已由 inline 转义
    const splitRow = row => row.trim().replace(/^\|/, '').replace(/\|\s*$/, '').split('|');
    // 表格行：以 | 开头且至少还有一个 |（单格行 "| a |" 也满足）；避免把普通文本误判
    const isTableRow = line => {
        const t = line.trim();
        return t.charAt(0) === '|' && t.length >= 2 && t.indexOf('|', 1) >= 0;
    };
    // 分隔行：每个单元格均为 :?---?:? 形态（容错空单元格）
    const isSepRow = line => isTableRow(line)
        && splitRow(line).every(c => /^\s*:?-+:?\s*$/.test(c) || c.trim() === '');
    let html = '', listOpen = false, inFence = false, fenceLang = '', fenceBuf = [];
    const closeList = () => { if (listOpen) { html += '</ul>'; listOpen = false; } };
    // 围栏代码块整体输出：标题栏（语言 + 一键复制）+ pre/code；内容仅转义，不走其余 Markdown 规则
    const codeBlockHtml = (lang, code) =>
        '<div class="md-code">'
        + '<div class="md-code-bar"><span class="md-code-lang">' + esc(lang) + '</span>'
        + '<button type="button" class="code-copy-btn">复制</button></div>'
        + '<pre><code>' + esc(code) + '</code></pre></div>';
    const lines = md.split('\n');
    for (let i = 0; i < lines.length; i++) {
        const line = lines[i].trimEnd();
        // ``` 围栏：开/闭切换，块内逐行原样收集（SQL/脚本/代码不再按普通文本渲染）
        if (inFence) {
            if (/^\s*```/.test(line)) {
                html += codeBlockHtml(fenceLang, fenceBuf.join('\n'));
                inFence = false; fenceBuf = [];
            } else { fenceBuf.push(line); }
            continue;
        }
        if (/^\s*```/.test(line)) {
            closeList();
            inFence = true;
            fenceLang = line.replace(/^\s*```/, '').trim();
            fenceBuf = [];
            continue;
        }
        // Markdown 表格：当前行是表格行且下一行是分隔行时整块渲染为 <table>，
        // 连续表格行并入表体；列数不齐时按表头列数补空单元格
        if (isTableRow(line) && i + 1 < lines.length && isSepRow(lines[i + 1])) {
            closeList();
            const headerCells = splitRow(line);
            const rows = [];
            let j = i + 2;
            while (j < lines.length && isTableRow(lines[j]) && !isSepRow(lines[j])) {
                rows.push(splitRow(lines[j]));
                j++;
            }
            html += '<table class="md-table"><thead><tr>';
            headerCells.forEach(cell => { html += '<th>' + inline(cell.trim()) + '</th>'; });
            html += '</tr></thead><tbody>';
            rows.forEach(cells => {
                html += '<tr>';
                for (let k = 0; k < headerCells.length; k++) {
                    html += '<td>' + inline((cells[k] || '').trim()) + '</td>';
                }
                html += '</tr>';
            });
            html += '</tbody></table>';
            i = j - 1;
            continue;
        }
        const heading = line.match(/^(#{1,4})\s+(.*)$/);
        if (heading) {
            closeList();
            const lv = heading[1].length + 1; // # → h2（弹层内不用 h1）
            html += '<h' + lv + '>' + inline(heading[2]) + '</h' + lv + '>';
        } else if (/^[-*]\s+/.test(line)) {
            if (!listOpen) { html += '<ul>'; listOpen = true; }
            html += '<li>' + inline(line.replace(/^[-*]\s+/, '')) + '</li>';
        } else if (/^>\s?/.test(line)) {
            closeList();
            html += '<blockquote>' + inline(line.replace(/^>\s?/, '')) + '</blockquote>';
        } else if (/^(---+|\*\*\*+)\s*$/.test(line)) {
            closeList();
            html += '<hr>';
        } else if (line.trim() === '') {
            closeList();
        } else {
            closeList();
            html += '<p>' + inline(line) + '</p>';
        }
    }
    closeList();
    if (inFence) { html += codeBlockHtml(fenceLang, fenceBuf.join('\n')); } // 未闭合围栏兜底
    return html;
}

// 代码块一键复制（事件委托，全站 renderMd 输出处通用；http 环境降级 execCommand）
(function () {
    const copyText = t => {
        if (navigator.clipboard && window.isSecureContext) return navigator.clipboard.writeText(t);
        const ta = document.createElement('textarea');
        ta.value = t;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        try { document.execCommand('copy'); } catch (e) { /* 忽略 */ }
        document.body.removeChild(ta);
        return Promise.resolve();
    };
    document.addEventListener('click', ev => {
        const btn = ev.target.closest('.code-copy-btn');
        if (!btn) return;
        const box = btn.closest('.md-code');
        const code = box && box.querySelector('pre code');
        if (!code) return;
        copyText(code.textContent).then(() => {
            btn.textContent = '已复制';
            setTimeout(() => { btn.textContent = '复制'; }, 1500);
        }).catch(() => { btn.textContent = '复制失败'; });
    });
})();
