// 临时测试脚本：验证 common.js 菜单 v2→v3 迁移逻辑（一次性，不提交）
const fs = require('fs');
const src = fs.readFileSync('D:/projects/vp_controller/Odyssey/src/main/resources/static/js/common.js', 'utf8');

// 最小 stub：localStorage（内存 map）+ document（仅 addEventListener 被顶层调用）
const store = new Map();
global.localStorage = {
    getItem: k => store.has(k) ? store.get(k) : null,
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: k => store.delete(k)
};
global.document = { addEventListener: () => {}, createElement: () => ({}) };
global.window = global;

(0, eval)(src); // 间接 eval：顶层 const/function 进入全局作用域

let fail = 0;
function assert(cond, msg) {
    if (cond) { console.log('PASS ' + msg); }
    else { fail++; console.log('FAIL ' + msg); }
}

// ---- 用例 1：v2 平铺存档（含改名、删除经验库、插入自定义项）----
store.clear();
const v2 = { version: 2, items: [
    { key: 'envs', label: '客户列表', url: '/' },
    { key: 'ticket-dashboard', label: '看板', url: '/ticket-dashboard.html' }, // 用户改名
    { label: '我的链接', url: 'https://example.com' },                          // 自定义项（无 key）
    { key: 'ticket-reports', label: 'AI 报告', url: '/ticket-reports.html' },
    { key: 'ticket-prepair', label: '预修复单', url: '/ticket-prepair.html' },
    { key: 'ticket-qa', label: '工单问答', url: '/ticket-qa.html' },
    // 故意删除 ticket-insights（经验库）与 ticket-sync
    { key: 'config', label: '全局配置', url: '/config.html' }
] };
store.set('odyssey.menus.custom', JSON.stringify(v2));
const r1 = loadMenuOverride();
const g1 = r1.find(m => m && m.key === 'group-ticket');
assert(!!g1, '迁移后生成工单组节点');
assert(g1.label === '工单', '组名用内置默认');
assert(g1.children.length === 4, '用户已删除的子项不回填（4 项而非 6 项）');
assert(g1.children[0].label === '看板', '用户改名保留');
assert(g1.children[0].key === 'ticket-dashboard', '子项 key 保留');
assert(g1.children[1].url === '/ticket-reports.html', '组内顺序保持原相对顺序');
const idxCustom = r1.findIndex(m => m && m.key === undefined && m.url === 'https://example.com');
assert(idxCustom === 2, '自定义项保持原相对顺序（工单组之后、config 之前）');
assert(r1[0].key === 'envs', '首位仍是客户列表');
assert(!r1.some(m => m && m.url === '/ticket-insights.html'), '被删除的内置项不被翻回');
const sys = r1.find(m => m && m.key === 'group-system');
assert(!!sys && sys.children.length === 1 && sys.children[0].key === 'config',
    '系统组仅含未删除的 config（menus/audit 在存档中不存在且为内置默认会被补入？——不应：存档 v2 含全部默认项的 key 集不完整）');
// 说明：v2 存档缺 menus/audit 两项（用户删除），按"删项不翻回"原则系统组只有 config
const saved1 = JSON.parse(store.get('odyssey.menus.custom'));
assert(saved1.version === 3, '迁移后按 v3 重新存档');

// ---- 用例 2：全新浏览器（无存档）----
store.clear();
const r2 = loadMenuOverride();
assert(r2 === null, '无存档时 loadMenuOverride 返回 null');
const cm = currentMenus();
assert(Array.isArray(cm) && cm[2].key === 'group-ticket' && cm[2].children.length === 6,
    '无存档时 currentMenus 回落嵌套默认菜单，工单组 6 项');
assert(cm.length === 6, '默认侧栏 6 个顶层项');
assert(cm.find(m => m.key === 'group-system').children.length === 3, '系统组 3 项');

// ---- 用例 3：v3 存档不再重复迁移 ----
store.clear();
const v3 = { version: 3, items: [
    { key: 'envs', label: '客户列表', url: '/' },
    { key: 'group-ticket', label: '我的工单', visible: true, children: [
        { key: 'ticket-dashboard', label: '工单看板', url: '/ticket-dashboard.html' }
    ] }
] };
store.set('odyssey.menus.custom', JSON.stringify(v3));
const r3 = loadMenuOverride();
assert(r3.length === 2 && r3[1].label === '我的工单' && r3[1].children.length === 1,
    'v3 存档原样返回，不重复迁移');

// ---- 用例 4：v1 纯数组格式（更老存档）----
store.clear();
store.set('odyssey.menus.custom', JSON.stringify([
    { key: 'ticket-dashboard', label: '工单看板', url: '/ticket-dashboard.html' },
    { key: 'envs', label: '客户列表', url: '/' }
]));
const r4 = loadMenuOverride();
const g4 = r4.find(m => m && m.key === 'group-ticket');
assert(!!g4 && g4.children.length === 1, 'v1 数组格式也走迁移');

// ---- 用例 5：存档混入 null/非对象项，读档时被过滤不致崩 ----
store.clear();
store.set('odyssey.menus.custom', JSON.stringify({ version: 3, items: [
    null,
    { key: 'envs', label: '客户列表', url: '/' },
    'garbage-string'
] }));
const r5 = loadMenuOverride();
assert(r5.length === 1 && r5[0].key === 'envs', 'null/脏项被过滤，合法项保留');

console.log(fail === 0 ? 'ALL PASS' : fail + ' FAILURES');
process.exit(fail === 0 ? 0 : 1);
