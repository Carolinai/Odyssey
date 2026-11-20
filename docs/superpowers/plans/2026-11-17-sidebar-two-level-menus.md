# 侧栏两级菜单改造实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 侧栏菜单支持两级分组（工单/系统两组内置），菜单管理页支持分组编辑，旧个人存档自动迁移。

**Architecture:** 纯前端改造。`common.js` 的 `DEFAULT_MENUS` 改为嵌套 children 结构，`loadMenuOverride` 内做 v2→v3 平铺→分组迁移，`renderSidebar` 重写为支持组节点渲染（展开/收起 + 当前页自动展开）；`menus.js` 编辑器改为层级渲染。存储仍为 localStorage `{version, items}`。

**Tech Stack:** 原生 JS/CSS/HTML，无构建步骤，无前端测试框架（验证用 node 临时脚本 + 静态服务器截图）。

**Spec:** `docs/superpowers/specs/2026-11-17-sidebar-two-level-menus-design.md`

## Global Constraints

- 项目规则：AI 不得自行执行 git/mvn 命令；计划中所有「提交」步骤改为提示用户手动执行
- 注释用中文；UI 文案中文
- 菜单存储不迁服务端；不做拖拽；不做三级层级
- 图标沿用 Feather 线性风格（stroke=currentColor, viewBox 0 0 24 24）

## Review Focus

- 旧存档迁移丢失自定义（改名/排序/删除/显隐）→ Task 1 的迁移测试用例覆盖
- 当前页在组内但用户曾手动收起该组 → 应强制展开；Task 2 截图验证
- 组内子项全部 visible=false → 组头不渲染；Task 2 验证
- 收起态侧栏（`sidebar-collapsed`）下组头只显示图标、子项随侧栏收起自然隐藏 → Task 3 截图验证
- 展开状态记忆 key 用组 key，删除组后残留记录无副作用 → Task 2 代码保证（读取时按现存组过滤）

---

### Task 1: common.js 数据结构与迁移

**Files:**
- Modify: `src/main/resources/static/js/common.js`（`DEFAULT_MENUS` 定义 ~53-76 行、`MENU_VERSION` ~79 行、`loadMenuOverride` ~81-119 行）

**Interfaces:**
- Produces: 嵌套 `DEFAULT_MENUS`（组节点 `{key, label, children, visible?}`，组 key 为 `group-ticket`/`group-system`）；`loadMenuOverride()` 返回兼容新旧的一级数组（组为节点）；`currentMenus()` 行为不变（顶层过滤 visible）

- [ ] **Step 1: 改 `DEFAULT_MENUS` 为两级嵌套**

按设计文档顺序：envs、jenkins、group-ticket(6 子项: ticket-dashboard/ticket-reports/ticket-prepair/ticket-qa/ticket-insights/ticket-sync)、decrypt、feedback、group-system(3 子项: config/menus/audit)。子项对象原样搬入 children，保留 key/label/url。

- [ ] **Step 2: `MENU_VERSION` 改为 3**

- [ ] **Step 3: 实现迁移函数 `migrateToGroups(items)`**

放在 `loadMenuOverride` 上方。算法：
1. 对每个内置组（`DEFAULT_MENUS` 中带 children 的项）：建组内子项 key/url 集合；用 `findIndex` 找平铺 items 中第一个匹配项的位置 `at`；无匹配则跳过该组
2. 收集所有匹配项（保持原顺序、原对象引用——改名/显隐天然保留）加入 `children`，标记下标为已消费
3. 输出：按原下标遍历 items，遇到组插入点时先插入组节点（label 用内置组名），跳过已消费项；未被消费的项（客户列表、自定义项等）保持原位

```js
// v2→v3 迁移：把平铺的个人存档按内置组归拢；保留用户改名/排序/显隐；
// 未匹配任何组的项保持原位；组内无子项时不生成该组
function migrateToGroups(items) { /* 按上述算法实现 */ }
```

- [ ] **Step 4: `loadMenuOverride` 接入迁移**

在现有 `version < MENU_VERSION` 补新项逻辑之后（或合并处）：当 `version < 3` 时 `items = migrateToGroups(items)`，再走 `saveMenuOverride(items)` 重新存档。保留既有 jenkins url 纠正逻辑。

- [ ] **Step 5: 迁移逻辑验证（node 临时脚本）**

写 `D:\projects\vp_controller\Odyssey\.taste-skill\test-migration.js`：stub `localStorage`（内存 map）、`document`/`window`（仅属性访问不崩溃的最小 stub），`eval` 读入 common.js 源码后断言：
- v2 平铺存档（含自定义改名 `label:'看板'`、删除「经验库」、插入自定义项）迁移后：工单组含 5 项且首项 label 为「看板」、自定义项位置正确
- 全新浏览器（无存档）`currentMenus()` 返回嵌套默认且组内 6 项
- v3 存档不再重复迁移

Run: `node D:\projects\vp_controller\Odyssey\.taste-skill\test-migration.js`
Expected: 全部断言通过

- [ ] **Step 6: 提示用户手动提交**

告知用户改动文件，由用户执行 `git add/commit`（建议 `feat: 菜单数据结构支持两级分组与迁移`）。

---

### Task 2: 侧栏分组渲染与交互

**Files:**
- Modify: `src/main/resources/static/js/common.js`（`MENU_ICONS` ~135 行、`renderSidebar` ~178-233 行）

**Interfaces:**
- Consumes: Task 1 的嵌套 `currentMenus()`
- Produces: 组头 DOM 结构 `.menu-group > button.menu-link.menu-group-head + .menu-group-items`；展开状态存 `localStorage['odyssey.sidebar.groups']`（`{[groupKey]: true|false}`）

- [ ] **Step 1: `MENU_ICONS` 增加组图标**

```js
'group-ticket': '<path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"/><rect x="8" y="2" width="8" height="4" rx="1" ry="1"/>',
'group-system': '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z"/>',
```

- [ ] **Step 2: 重写 `renderSidebar` 支持组节点**

1. `currentMenus()` 顶层过滤 visible 不变；新增：组节点在渲染时过滤 `visible !== false` 的子项，子项全隐藏则整组不渲染
2. 组渲染：`div.menu-group`（展开态加 `.open`）内含组头 `button.menu-link.menu-group-head`（`menuIconSvg(m.key)` + `.menu-text` 名称 + `.menu-count` 子项数 + `.menu-chev` 箭头 `▸`）与子项容器 `.menu-group-items`（子项为普通 `a.menu-link.menu-sub-link`，按子项 key/url 匹配 `body.dataset.page` 加 `.active`）
3. 展开逻辑：读 `loadGroupState()`；**当前页命中组内子项时强制展开**（优先于记忆）；否则用记忆值，默认收起
4. 组头点击：切换 `.open` 并 `saveGroupState`
5. 当前页命中组时组头加 `.group-active`（样式见 Task 3）
6. 平铺项渲染逻辑不变；组头的 title/收起态行为与普通菜单一致（`menu-text` 随 `.sidebar-collapsed` 隐藏）

- [ ] **Step 3: 截图验证**

起临时静态服务器（`python -m http.server 8899` 于 static 目录），inspect.mjs 截 `ticket-prepair.html`（工单组应自动展开且「预修复单」高亮、系统组收起）与 `index.html`（两组均收起，侧栏 7 行）。确认后停掉服务器。

Run: 见 Step 命令
Expected: 截图符合 Review Focus 前两条；无 JS 报错（侧栏正常渲染即证明）

- [ ] **Step 4: 提示用户手动提交**

---

### Task 3: 分组样式

**Files:**
- Modify: `src/main/resources/static/css/style.css`（侧栏样式区，紧跟现有 `.menu-link` 相关规则之后）

- [ ] **Step 1: 追加组样式**

```css
/* 侧栏两级菜单：分组头与子项 */
.menu-group-head { width: 100%; background: none; border: none; text-align: left; cursor: pointer; }
.menu-chev { margin-left: auto; font-size: 10px; transition: transform .15s; color: #8fa3b8; }
.menu-group.open .menu-chev { transform: rotate(90deg); }
.menu-count { font-size: 11px; color: #8fa3b8; margin-left: auto; }
.menu-group.open .menu-count { display: none; }
.menu-group-items { display: none; }
.menu-group.open .menu-group-items { display: block; }
.menu-sub-link { padding-left: 36px; font-size: 13px; }
.menu-group-head.group-active { /* 与 .menu-link.active 同族的弱高亮，具体值对齐现有 active 配色 */ }
```

具体数值以现有 `.menu-link`/`.menu-link.active`/`.sidebar-collapsed` 规则为基准对齐（padding、行高、active 底色），收起态下 `.menu-count`/`.menu-chev` 随 `.menu-text` 一起隐藏。

- [ ] **Step 2: 截图验证（含收起态）**

复用 Task 2 的静态服务器：截默认侧栏、点开组后的侧栏、点侧栏底部「«」收起后的窄栏（组头只剩图标）。确认后停服务器。

- [ ] **Step 3: 提示用户手动提交**

---

### Task 4: 菜单管理页层级编辑

**Files:**
- Modify: `src/main/resources/static/js/menus.js`（整个文件重写渲染逻辑）
- Modify: `src/main/resources/static/menus.html`（按钮区加「+ 添加分组」；页首提示文案补一句分组说明）

**Interfaces:**
- Consumes: Task 1 的嵌套存档结构
- Produces: 保存格式仍为 `{version, items}` 一级数组（组为节点）；`menuRow(list, index)` 改为接收所属数组引用

- [ ] **Step 1: 重构 `menuRow(list, index)`**

行控件不变（显隐勾选/名称/链接/上移/下移/删除），数组操作从全局 `items` 改为参数 `list`。渲染后仍整体 `renderList()` 刷新。

- [ ] **Step 2: 分组渲染**

1. 顶层遍历 items：组节点渲染为 `div.menu-group-block`，含组头编辑行（显隐勾选、组名输入框、上移/下移、「删除组」按钮）+ 「+ 添加子菜单」按钮 + 缩进的子项 `menuRow(group.children, i)`
2. 「删除组」：`confirm` 确认后把 children 提升回顶层原位置（splice 组节点后 `splice(index, 0, ...children)`）
3. 组内上移/下移只在 children 内交换；组间上移/下移在顶层 items 交换
4. 「+ 添加分组」：顶层 push `{ key: 'group-custom-' + Date.now(), label: '新分组', children: [] }`
5. 组内「+ 添加子菜单」：push `{ label: '', url: '', visible: true }`
6. 顶层「+ 添加自定义菜单」保持现状（push 到 items 末尾）
7. 保存时过滤规则：未填名称或链接的**子项/平铺项**丢弃；组保留（即使 children 为空，允许先建组后加项）；组必须有 label

- [ ] **Step 3: 验证（种子存档截图）**

写临时页 `.taste-skill/test-menus.html`：复制 menus.html 骨架，在引入 common.js 前内联 `localStorage.setItem('odyssey.menus.custom', JSON.stringify({version:2, items:[/* 旧平铺样例，含改名与自定义项 */]}))`；经静态服务器截图确认：迁移生效、分组块渲染、组内编辑行完整。确认后删除临时页并停服务器。

- [ ] **Step 4: 提示用户手动提交**

---

### Task 5: 端到端验证

- [ ] **Step 1: 全页面回归截图**

带登录 Cookie 对 `http://localhost:8787` 全部页面跑 inspect.mjs（侧栏在每个页面都会渲染，任何 JS 错误都会表现为侧栏空白）。确认分组渲染、高亮、页面内容无回归。

- [ ] **Step 2: 汇报**

列出改动文件、验证结果、遗留项；提醒用户重启服务 + Ctrl+F5 并手动提交。
