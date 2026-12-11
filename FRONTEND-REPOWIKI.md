# mdzy-qdt-frontend（QDT 前端 monorepo）

> QDT（质量/培训/文档一体化平台）的前端 monorepo：以 platform 为微前端主壳，挂载 tms（培训）/ qms（质量）/ dms（文档）等子应用，共享 md-ui 设计系统与统一权限/请求层。

## 目的与范围

本仓库承载明德 QDT 平台全部前端代码，由历史上多个独立前端仓库（mdzy-frontend-platform、mdzy-qdt-frontend-tms、mdzy-qdt-frontend-qms、bpmn、commonmodule 等）合并而成。合并动机是统一构建/依赖治理与跨应用共享设计系统（md-ui）。

三个核心价值：
1. **一套壳，多个子应用**：platform 提供登录、菜单、工作台，通过 micro-app 微前端把业务子应用按 `/xx/index.html` 平级挂载；
2. **统一横切关注点**：权限（sysAuthMenu.QDT）、请求层（axios 拦截器族）、国际化（@mdzy/i18n）、组件库（@mdzy/md-ui）各只有一份实现；
3. **机器可验证的仓库治理**：source-policy 脚本把「合并成果 + 工程契约」写成 17 个测试用例锁死，防止多仓时代的问题（隐式依赖、子仓库残留、密钥泄漏）回归。

目标用户：QDT 平台的最终用户（制药/医疗器械行业质量与培训部门）与本仓库的前端开发者、AI 代码定位（本文档的重要读者——智能支持 AI 通过 GitLab API 按本文档导航定位）。

## 技术栈

| 类别 | 技术 | 说明 |
|----------|-----------|---------|
| 框架（主体） | Vue 3.3~3.5 + Element Plus 2.4~2.9 | platform/portal/tms/qms/dms/bpmn/md-ui-docs |
| 框架（移动端） | Vue 2.6.14 + Vant 2.12 | 仅 apps/mobile，vue-i18n@8、vuex@3 |
| 状态管理 | Pinia（platform）/ Vuex 4（tms/qms/dms/portal）/ Vuex 3（mobile） | portal 存在 vuex+pinia 双库过渡态 |
| 构建 | Vite 4.5（mobile 用 vite 2.9 + vite-plugin-vue2） | 各 app 独立 vite.config |
| workspace | pnpm 7.18.2（Node 16.8.0） | `apps/*` + `packages/*`，共享 lockfile |
| 微前端 | micro-app（@micro-zoe 本地 fork） | platform 壳 ↔ 子应用双形态运行 |
| 图表 | ECharts 5/6 + @mdzy/chart-theme | 主题五色循环 |
| 流程 | bpmn-js 7.x + 属性面板 | 封装为 @portal/bpmn 组件包 |
| 富文本 | wangeditor / tinymce 6.8 | qms/dms/tms/mobile |
| 表格增强 | vxe-table 4.x（qms 独有） | md-vxe-table 插件封装 |
| 测试 | vitest + happy-dom（qms/md-ui）、@playwright（tms smoke）、node 内联 runner（策略测试） | |
| CI/CD | GitLab CI（node:16.8.0 镜像） + nginx:alpine 容器 | 构建在 CI 完成，容器只装静态产物 |

## 仓库结构

```mermaid
graph TD
    Root["mdzy-qdt-frontend/"]
    Root --> Apps["apps/ - 8 个应用"]
    Root --> Packages["packages/ - 11 个共享包"]
    Root --> Scripts["scripts/ - 编排与治理"]
    Root --> Docs["docs/ - 合并与同步档案"]

    Apps --> Platform["platform - 平台主壳/工作台"]
    Apps --> Portal["portal - 旧门户 hcc"]
    Apps --> Tms["tms - 培训管理"]
    Apps --> Qms["qms - 质量管理"]
    Apps --> Dms["dms/qdms - 文档管理"]
    Apps --> Mobile["mobile - 移动端 H5（Vue2）"]
    Apps --> Bpmn["bpmn - 流程设计器组件包"]
    Apps --> MdUiDocs["md-ui-docs - 组件文档站"]

    Packages --> MdUi["@mdzy/md-ui - 设计系统 46 组件"]
    Packages --> Icons["@mdzy/icons - 1079 个 SVG"]
    Packages --> I18n["@mdzy/i18n - 公共语言包"]
    Packages --> MdComponents["@mdzy/md-components - 业务组件"]
    Packages --> BizAdapter["@mdzy/biz-adapter - 字段适配"]
    Packages --> ChartTheme["@mdzy/chart-theme"]
    Packages --> EngConf["eslint-config / prettier-config / tsconfig / version-tool"]
    Packages --> Commonmodule["commonmodule - 孤儿快照（无消费者）"]

    Scripts --> RunApp["run-app.mjs - 构建编排"]
    Scripts --> Policy["repository/ - source-policy 治理"]
```

## 核心系统总览

```mermaid
graph LR
    User["浏览器"] --> Nginx["nginx 反代 /api/"]
    Nginx --> Shell["platform 主壳"]
    Shell -->|micro-app 挂载| TmsApp["tms 子应用"]
    Shell -->|micro-app 挂载| QmsApp["qms 子应用"]
    Shell -->|micro-app 挂载| DmsApp["dms 子应用"]
    Shell --> PortalApp["portal 旧门户 hcc"]
    TmsApp --> MdUiLib["@mdzy/md-ui / icons / i18n"]
    QmsApp --> MdUiLib
    DmsApp --> MdUiLib
    Shell --> UserCenter["后端网关 userCenter getUserInfo"]
    UserCenter --> AuthMenu["sysAuthMenu.QDT 菜单权限"]
    AuthMenu --> Shell
    AuthMenu --> TmsApp
    AuthMenu --> QmsApp
    AuthMenu --> DmsApp
```

## 设计哲学与关键决策

### 核心概念

本仓库的本质是一次「多仓库 → monorepo」的持续迁移，而不是一次性的合并重构。旧仓库（tms/qms/platform/bpmn/commonmodule 的独立仓库）在合并后仍在开发，通过 `docs/*-sync/` 记录的「逐提交审计式同步」追赶上游：对每个上游提交用 `git apply` 正/反向判定是否已落地，真缺口做 Vue2→Vue3 语义移植。因此本仓库的很多「怪异之处」（packages/commonmodule 成为孤儿、portal 里 vuex+pinia 双库、Vue2/Vue3 双阵营并存）都是迁移中间态，不是设计意图。

第二个核心理念是**契约脚本化**：合并成果不靠文档承诺，而靠 `scripts/repository/source-policy.test.mjs` 的 17 个用例锁死——「子仓库已消亡」「commonmodule 无 submodule 残留」「lockfile 必须含全部 workspace importer」「CI 文件必须包含七个 job」都被断言成测试，任何回归在 CI 的 validate 阶段即失败。

### 关键技术决策

| 决策 | 选择 | 替代方案 | 理由 |
|----------|-------|------|-----------|
| 共享包消费方式 | vite alias 直引 `packages/*/src` 源码 | 引用构建产物 dist | 改组件库即时生效，不依赖包构建流程；dist 仅为未来独立发布保留 |
| 包与 app 解耦 | 依赖注入：biz-adapter 的 `defineFieldSource`、md-ui 的 `useMdI18n` 跟随宿主 vue-i18n | 包反向 import app 代码 | 包永远不依赖 app，杜绝循环依赖 |
| 环境配置 | 每 app 一份 `env.yaml` 矩阵（禁止 `.env` 文件） | dotenv/.env.* | source-policy 明令禁止跟踪 `.env`（防密钥入库）；yaml 块天然表达 30+ 环境矩阵 |
| 微前端 | micro-app（本地 fork 进 platform/src/plugins） | qiankun / module federation | 已本地 fork 可控；子应用按 `/xx/index.html` 平级部署，双形态（独立/嵌入）运行 |
| 旧门户处置 | portal 保留为新旧并存（代号 hcc），BPMN 抽成组件包 | 一次性重写 | 渐进抽干：commonmodule 已搬进 portal（commit 934a1551），bpmn 已组件化为 @portal/bpmn |
| 构建执行链 | run-app.mjs：pnpm 过滤安装 + **npm 转发执行** | 全程 pnpm | Jenkins 节点常没有 pnpm/corepack；版本唯一来源是根 package.json 的 packageManager 字段 |
| 状态管理 | platform 用 Pinia，业务 app 用 Vuex 4 | 全仓库统一 | 迁移期不强求统一；portal 双库并存 |

### 架构原则

- **统一权限模型**：所有 app（含 mobile）的菜单/操作权限都来自 `userCenter/user/getUserInfo` 返回的 `sysAuthMenu.QDT`，菜单权限（authMenu key）+ 操作权限（actionCodeList）两级，路由守卫按 `meta.code` 匹配。
- **API 三层约定**：`api/const/*`（URL 常量=网关后缀+路径）→ `api/modules/*`（ajax 函数）→ `config/request.js`（axios 单例+拦截器族），tms/qms/dms/mobile 四份 request 层高度同源。
- **网关后缀寻址**：后端网关按模块后缀分发（`tms`/`qdms`/`userCenter`/`wf`/`basicData`/`msgCenter`），前端各 app 共享同一套 BFF 网关；私有化环境统一相对路径 `/api/` 走 nginx 反代。
- **自动验证 + 人工兜底**：仓库合并提供机器可验证基线（docs/repository-consolidation-baseline.md 全命令 PASS 表）+ 13 项人工验收清单（登录/部门选择器/eForm/BPMN 等运行时行为）。

---

## 模块清单

### apps/（8 个应用）

| 模块 | 包名 | 路径 | 职责 | 关键依赖 |
|--------|------|------|------|---------|
| platform | mdzy-frontend-platform | apps/platform | 平台主壳：登录、菜单 rail、工作台、微前端容器 | md-ui, icons, i18n, micro-app fork, pinia |
| portal | mdzy-frontend-portal | apps/portal | 旧门户（hcc）：用户中心、工作流/流程设计器宿主、eForm、系统配置 | i18n, @portal/bpmn, vuex+pinia |
| tms | mdzy-frontend-tms | apps/tms | 培训管理：培训创建/我的培训/审批中心/问卷 | md-ui, icons, i18n, vuex |
| qms | mdzy-frontend-qms | apps/qms | 质量管理：流程总览/记录核查/供应商/动态表单渲染 | md-ui, biz-adapter, i18n, vxe-table |
| dms | mdzy-intellgent | apps/dms | 受控文档管理：生命周期/在线填写记录/水印/打印（dms/qdms 双形态） | md-ui, md-components, icons |
| mobile | mdzy-frontend-mobile | apps/mobile | 移动端 H5：扫码/巡检双形态、移动培训/签署 | i18n（Vue2 + Vant） |
| bpmn | @portal/bpmn | apps/bpmn | BPMN 流程设计器组件包（被 portal 引用） | tsconfig, bpmn-js |
| md-ui-docs | @mdzy/md-ui-docs | apps/md-ui-docs | md-ui 组件库文档预览站 | md-ui, icons, chart-theme |

### packages/（11 个共享包）

| 模块 | 包名 | 路径 | 职责 | 消费者 |
|--------|------|------|------|--------|
| md-ui | @mdzy/md-ui | packages/md-ui | 设计系统组件库（46 组件 + filter 族 + styles） | platform/tms/qms/dms/md-ui-docs |
| icons | @mdzy/icons | packages/icons | 1079 个 SVG 图标（Figma 导出，raw 字符串表） | md-ui/md-components/platform/tms/dms |
| i18n | @mdzy/i18n | packages/i18n | 公共语言包（zh-cn.json/en.json 两个扁平大 JSON） | 6 个 app（含 Vue2 的 mobile） |
| md-components | @mdzy/md-components | packages/md-components | 业务语义组件层（当前 MdFileTypeIcon） | dms |
| biz-adapter | @mdzy/biz-adapter | packages/biz-adapter | 各平台字段→穿梭框树节点适配（注册表+依赖注入） | qms |
| chart-theme | @mdzy/chart-theme | packages/chart-theme | ECharts QDT 主题 | md-ui-docs |
| tsconfig | @mdzy/tsconfig | packages/tsconfig | base/vue/node 三级 TS 配置 | 几乎全部（devDeps） |
| eslint-config | @mdzy/eslint-config | packages/eslint-config | base/vue3/vue3-typescript 三变体 | 几乎全部（devDeps） |
| prettier-config | @mdzy/prettier-config | packages/prettier-config | printWidth 100 / 无分号 / 单引号 | tms |
| version-tool | @mdzy/version-tool | packages/version-tool | 版本写入 CLI + 前端版本轮询强制刷新 | portal/qms/tms（apps 内另有本地运行时副本） |
| commonmodule | commonmodule（无 scope） | packages/commonmodule | ⚠️ Vue2 时代公共库的遗留快照，**无任何消费者**（活代码在 portal/src/commonmodule） | 无 |

## 模块依赖架构

```mermaid
graph LR
    Icons["@mdzy/icons"] --> MdUiPkg["@mdzy/md-ui"]
    Icons --> MdComp["@mdzy/md-components"]
    MdUiPkg --> BizAdapter["@mdzy/biz-adapter 类型对齐"]
    MdUiPkg --> Platform["apps/platform"]
    MdUiPkg --> Tms["apps/tms"]
    MdUiPkg --> Qms["apps/qms"]
    MdUiPkg --> Dms["apps/dms"]
    MdComp --> Dms
    BizAdapter --> Qms
    I18n["@mdzy/i18n"] --> Platform
    I18n --> Tms
    I18n --> Qms
    I18n --> Dms
    I18n --> Portal["apps/portal"]
    I18n --> Mobile["apps/mobile"]
    BpmnPkg["apps/bpmn 组件"] --> Portal
    ChartTheme["@mdzy/chart-theme"] --> MdUiDocs["apps/md-ui-docs"]
    MdUiPkg --> MdUiDocs
```

---

## 应用详析

### platform — 平台主壳（微前端容器 + 工作台）

<details>
<summary>Related Source Files</summary>

- `apps/platform/src/router/index.ts` - 全局守卫（SSO ticket/AAD SSO/分享登录/micro-app 路由解码）
- `apps/platform/src/router/modules/home.ts` - 首页路由与工作台重定向
- `apps/platform/src/layout/components/nav-menus-vertical.vue` - 2026R2 左侧 rail 菜单（1148 行）
- `apps/platform/src/const/menuConf.ts` - 纯前端声明菜单树，与后端 authMenu 按 code 匹配
- `apps/platform/src/const/navRailIcons.ts` - 菜单 code→图标映射（NAV_RAIL_ICONS/NAV_RAIL_ACTIVE_ICONS）
- `apps/platform/src/store/modules/user.ts` - 用户 store，authMenus 菜单权限合成
- `apps/platform/src/views/micro-application/` - 微前端容器（主子混合/单子应用/iframe 兜底）
- `apps/platform/env.yaml` - 环境矩阵（网关地址/onlyOfficeUrl/navUrl/cookie 键）
</details>

#### 职责与边界

platform 是 QDT 一体化平台的主壳：负责登录（含多种 SSO）、左侧菜单 rail、首页工作台，并通过 micro-app 把 tms/qms/dms 作为子应用挂载。**它不做业务**——业务都在子应用里；它管理的是「进入业务的入口与身份」。

#### 内部架构

```mermaid
graph TD
    Router["router/index.ts 守卫链"] --> Layout["layout/index.vue"]
    Layout --> Nav["nav-menus-vertical.vue 左菜单"]
    Layout --> Header["header.vue 顶栏"]
    Layout --> Main["main.vue"]
    Router --> Home["views/home/workbench 工作台"]
    Router --> Micro["views/micro-application 微前端容器"]
    Micro --> TmsM["tms.vue / qms.vue / dms.vue"]
    Micro --> Mixed["mixed-main-with-sub.vue 主子混合"]
    Micro --> Iframe["iframe-micro-view.vue 兜底"]
    Store["store/modules user/app/workflow/qms-tray"] --> Nav
    Store --> Home
```

关键机制：
- **菜单体系三层**：① 常规图标来自 @mdzy/icons（code→name 映射在 `navRailIcons.ts:38-77`）；② 选中态彩色 SVG 以 `?raw` 导入并用 v-html 渲染（`nav-menus-vertical.vue:46-52`，彩色图标不走 currentColor）；③ `assets/menu-icons/states/{link,highlights}/` 两套编号 SVG 是改版预留资产，当前代码未引用。
- **工作台单页多 tab**：`views/home/workbench/index.vue` 用 `query.category` 切换待办/已办/我发起/文件待办/我的团队；旧子路径全部 redirect 到 `/home/index?category=xxx`（`router/modules/home.ts:8-50`）。跨应用待办通过 qms-tray store 拉取。
- **环境配置**：无 `.env`；`env.yaml`（环境矩阵）+ `private-config.yaml`（私有化）经 buildScriptPlugin 生成运行时 `window.__APP_GLOBAL_QDT_CONFIG__`（本地开发版 `public/_app.qdt.config.js`）。`__EXTERNAL_BUILD__` 全局量切换 routes.external.ts（外部签批构建变体）。

#### 数据流：micro-app 子应用加载

```mermaid
sequenceDiagram
    participant U as 用户
    participant P as platform 主壳
    participant MA as micro-app 插件
    participant S as 子应用 tms/qms/dms
    participant B as 后端网关
    U->>P: 点击菜单项
    P->>P: 守卫校验 authMenu 菜单权限
    P->>MA: microApp.render 子应用
    MA->>S: 拉取 /xx/index.html 资源
    S->>S: isMicroEnv 检测（window.__MICRO_APP_ENVIRONMENT__）
    S->>B: userCenter/user/getUserInfo
    B-->>S: sysAuthMenu.QDT
    S->>P: subAppEventMsg 路由回传
```

### portal — 旧门户（hcc）

<details>
<summary>Related Source Files</summary>

- `apps/portal/src/commonmodule/router/helper/beforeEachHooks/` - 守卫钩子链
- `apps/portal/src/commonmodule/ajax/ajax.js` - 请求/响应拦截器（ajax 对象外部注入）
- `apps/portal/src/store/index.js` - vuex createStore（commonmodule 模块 + 本地模块混合）
- `apps/portal/src/view/workFlow/processDesigner/index.vue` - 流程设计器宿主页
- `apps/portal/env.process.js` - VUE_APP_BUILD_MODE 大 switch 出网关/子系统地址
- `apps/portal/public/config.js` - 私有化运行时覆盖（window.goConfig）
- `apps/portal/vite.config.mjs` - `# → src/commonmodule` alias（:48）、bpmn alias（:67-69）
</details>

#### 职责与边界

portal 是历史主门户（platform env.yaml 里代号 `hcc`），承载用户中心、系统配置（license/公告/集成/邮件）、工作流（流程模型/定义/设计器宿主）、eForm 电子表单、报表、日志等 PLM 侧功能。与 platform 是「旧门户 ↔ 新壳」并存关系（互相用 qdtUrl/navUrl 指向对方 index.html），正在被渐进抽干。

#### 关键事实

- **commonmodule 双树**：活的公共库在 `apps/portal/src/commonmodule/`（449 文件，`#` alias 消费，import 极多——util 152 处/api 84/ajax 61）；`packages/commonmodule` 是迁移遗留的陈旧快照（193 文件，无消费者，勿改）。portal 的 `commonmodule/md-components/`（22 个 md-* 组件）正被 packages/md-ui 渐进替代。
- **构建模式**：`VUE_APP_BUILD_MODE`（qdtTest/qdtProd/private/qdtDev…几十个）在 `env.process.js` switch 出 ajaxBaseUrl/teamDocUrl/workflowUrl/qdtUrl 等；scss 注入 `$env` 可做环境分支样式。
- **gate 门禁**：`build:ci = npm run gate && npm run build`，gate 是 AST codemod 门禁（`scripts/codemods/run-portal-gates.mjs`），约束存量代码迁移规范。
- dev 端口 9088/8088，代理 `/local-dev → http://10.0.101.144/api`。

### tms — 培训管理

<details>
<summary>Related Source Files</summary>

- `apps/tms/src/pages/pc/views/training-creation/` - 培训创建核心模块（课程/讲师/试卷/技能/学员角色/评估标准）
- `apps/tms/src/pages/pc/views/training-creation/pages/` - 14 个培训创建子页面
- `apps/tms/src/config/request.js` - 请求层（与 qms 同源）
- `apps/tms/src/router/businessRoutes.js` - 业务路由聚合
- `apps/tms/src/store/modules/user.js` - getUserInfo 拉取 sysAuthMenu.QDT
- `apps/tms/env.yaml` - 环境矩阵
</details>

#### 职责与边界

培训管理 PC 端，覆盖培训创建（课程/课程包/讲师授课/试卷/培训技能/学员角色/评估标准/培训计划/培训任务/年度评估）、我的培训、培训待办、审批中心、问卷调研、服务配置、数据录入、我的团队、日志。

#### 页面路径规律（AI 定位重点）

tms 的视图**不在 `src/views/`，而在 `src/pages/pc/views/`**（这是它与其他 app 的最大结构差异）。培训创建子页面在 `src/pages/pc/views/training-creation/pages/` 下，每个业务一张 `*.vue`（course.vue、test-paper.vue、training-skill.vue、student-role.vue、appraisal-criteria.vue、lecturer-teaching.vue…），配套组件在同模块 `components/` 目录。路由按模块拆在 `src/router/<模块名>.js`。

#### 技术要点

- vue 3.5.40 + element-plus ~2.7.8 + vuex 4 + vite 4.5.14；富文本 tinymce 6.8.5、视频 video.js/hls.js、分片上传 simple-uploader.js。
- 网关前缀常量 `src/api/const/`：`TMS_SUFFIX='tms'`、`userCenter`、`wf`、`basicData`。
- 构建：`build = npm-run-all -s version-tool:update "build-vite-env -- --mode {1}"`，mode 对应 env.yaml 块；有大量按客户/版本的构建脚本（quality-v2025r2、inval-2025R1 等）。
- 近 100 提交热区：training-creation 的 course/lecturer-teaching 组件、service-config 组件。

### qms — 质量管理

<details>
<summary>Related Source Files</summary>

- `apps/qms/src/plugins/md-render-form/` - 动态表单渲染引擎（JSON Schema → Element Plus）
- `apps/qms/src/plugins/md-render-form/src/form-item-render/components/` - 36 个部件渲染器
- `apps/qms/src/config/request.js` - 约 900+ 行核心请求层（拦截器族最全）
- `apps/qms/src/services/menuPermission.js` - 菜单/操作/pdKey 三级权限服务
- `apps/qms/src/biz-adapter/index.ts` - 注册 qms 字段源到 @mdzy/biz-adapter
- `apps/qms/src/router/index.js` - 守卫：routesList 为空先 getUserInfo，hasAuth 双重校验
</details>

#### 职责与边界

质量管理 PC 端：流程总览（process-overview）、变更（capa）、数据录入（data-in）、记录核查（record-check）、模板管理（template-mgr）、供应商（supplier）、特殊过程（special-process）、报告（report/heng-shi-report）、水印（water-mark）、质量评审（quality-review）、联动（linkage）、打印（print-page）等 28 个 views 模块。

#### 核心插件：md-render-form（动态表单引擎）

**不是 markdown 渲染表单，而是「JSON Schema → Element Plus 动态表单」渲染器**，用于渲染电子表单模板（e-form templateJson）：

- 入口 `index.js`：install 注册全局组件，按需导出 `MdRenderForm`/`generateFormData`/`createBaseWidgetConf` 等；挂载于 `src/main.js:34`。
- 根组件 `src/index.vue`：遍历 formItems，支持 **card（分组卡片）/ grid（栅格）** 两种容器递归嵌套，含 conditionShow 条件显隐、forceRenderTextFields 只读态、customWidget 插槽。
- 部件渲染器 `src/form-item-render/components/`（36 个）：input/textarea、select 及 select-multiple/select-remote、radio/checkbox、date-picker/date-range-picker/time-picker、input-number/input-range、slider/rate/switch、upload/chunk-upload（分片）、edit-list（可编辑列表）、relation-list、action-records（行动项记录）、person-render/dept-render/user-render（人员/部门选择）、auto-code（自动编码）、editor（富文本）、office-dialog（OnlyOffice 在线编辑）、file-pointer、custom-render 等；人员/部门选择配 common/ 下 person-dialog、dept-dialog 等弹窗。
- 部件类型常量在 `src/config/widgets.js`（EDIT_LIST_TYPE_WIDGET、CHUNK_UPLOAD_TYPE_WIDGET、FORM_LAYOUT_TYPE 等）。

#### 技术要点

- vue 3.5.40 + element-plus ~2.9.11 + **vxe-table 4.x**（md-vxe-table 插件封装）+ vitest/happy-dom 单测（`test:ci = vitest run`）。
- **权限最细**：`services/menuPermission.js` 提供 hasActionPermission（菜单内操作码）、hasModulePermission、hasPdkeyActionPermission（按产品/流程 key 的权限矩阵：create/edit/print/copy/reportDown/redistribution/downloadAttachment 等）。
- **biz-adapter 独有消费方**：`src/biz-adapter/index.ts` 注册 qms 字段源（分组 dataJson→树、按 sort 还原设计顺序），供 `views/process-overview/pages/all-processes.vue:470` 的筛选自定义字段/表格自定义列使用。
- 微前端：isMicroEnv 时 authMenu 只取 `sysAuthMenu.QDT`（`store/modules/user.js:99-118`），路由跳转经 subAppEventMsg 回传主应用。

### dms — 文档管理（dms/qdms 双形态）

<details>
<summary>Related Source Files</summary>

- `apps/dms/src/views/online-fill-record/` - 在线填写记录（file-detail/control-print-record/print-list/balance）
- `apps/dms/src/views/watermark/` - 水印（rule/ 规则、template/、watermark.ts 工具）
- `apps/dms/src/config/request.ts` - 请求层（CSRF、分享 token、未编辑校验取消）
- `apps/dms/src/const/module.ts` - 网关后缀（DMS_SUFFIX/QDMS_SUFFIX/QDT_MODULE_CODE）
- `apps/dms/build/config/appConfig.ts` - 运行时配置（BASE_API_URL=/api/、BASE_PUBLIC_URL=/dms/）
- `apps/dms/src/router/index.ts` - 守卫：setFilterHasAuthMenu 按权限过滤子路由
</details>

#### 职责与边界

受控文档管理：文件管理（含 dcc/dcr）、受控文档生命周期（lifecycle）、归档（archive-manage）、档案（dossier-manage）、电子表单（e-form）、**在线填写记录**（online-fill-record：领用/在线填写/打印回收闭环）、**水印**（watermark + classifywatermark 分类水印）、记录管理、打印（print-record/dcr-print/outer-print/printer）、文件分享、图谱（atlas）、库房（warehouse）等 38 个 views 模块。

#### 关键事实

- **双产品形态**：包名 `mdzy-intellgent`（历史拼写，注意 build 脚本过滤必须用全名），同一代码库按 `build:prod-quality-dms` / `build:prod-quality-qdms` 构建 dms/qdms 双形态——QDMS 是质量+文档一体化。
- **一套代码调多网关**：`src/const/module.ts` 同时声明 `dms`/`qdms`/`tms`/`qms` 后缀，dms 页面可调质量网关。
- **20+ 客户定制构建模式**（demo-qdms、prod-gaush-qdms、trinomab/osk/whiteson-qdms…），构建三段式 `update-pack → build-vite-script → build-script(esno ./build/script/build.ts)`；`iconfontLocal.ts` 私有部署图标本地化。
- 技术栈与其他 app 有差异：vue **3.4.4 锁死**、element-plus 2.4.4（其余 app 2.7~2.9）、moment（其他 app 用 dayjs）、TS 为主、路径别名 `/@/`。
- 近 100 提交热区：online-fill-record/file-detail（在线填写记录明细）、watermark/rule（水印规则）、classifywatermark（分类水印配置）。

### mobile — 移动端（唯一 Vue2 应用）

<details>
<summary>Related Source Files</summary>

- `apps/mobile/src/views/training-creation/pages/` - 移动端培训创建（与 tms 页面清单基本镜像）
- `apps/mobile/src/ui/vant/index.js` - vant 按需注册（Button/Toast/Dialog/ImagePreview 等）
- `apps/mobile/src/config/request.js` - 请求层（L349 请求拦截器 / L494 响应拦截器）
- `apps/mobile/src/utils/web/menuPermission.js` - hasModulePermissionByCode
- `apps/mobile/src/router/index.js` - VueRouter 3 + 白名单（Login/AutoLogin/MobileSign/NotFound404/PrivacyPolicy）
</details>

#### 职责与边界

TMS+DMS 的移动端 H5：扫码（scanEnv）/巡检（logEnv）双形态入口（`main.js` + `ScanApp.vue`），移动端培训（培训创建审批、我的培训）、文件/记录查看、移动签署（mobile-sign）、工作台、审批中心、问卷调研。页面清单与 tms 的 training-creation 基本镜像（course/test-paper/training-skill/student-role/appraisal-criteria…）。

#### 技术要点

- **vue 2.6.14 + vant 2.12 + vuex 3 + vue-router 3 + vue-i18n 8**；vite 2.9.16 + vite-plugin-vue2 + postcss-px-to-viewport 移动适配。根 package.json 的 `pnpm.packageExtensions` 专门为它把 vue-template-compiler@2.6.14 注入 vue 2.6.14（否则构建失败）。
- vant **按需注册**（`src/ui/vant/index.js` 逐个 Vue.use），不是全量引入。
- 仅依赖 `@mdzy/i18n` 一个 workspace 包；组件自建 `src/ui/` + `src/components/`。
- `build:private-scan` 扫码专用构建（rename-scan.js）。

### bpmn — 流程设计器组件包

<details>
<summary>Related Source Files</summary>

- `apps/bpmn/src/index.js` - 组件出口（BpmnProcessDesigner/createMockHost/i18n 合并）
- `apps/bpmn/package/process-designer/ProcessDesigner.vue` - 设计器画布
- `apps/bpmn/package/refactor/PropertiesPanel.vue` - 右侧属性面板
- `apps/portal/src/view/workFlow/processDesigner/index.vue` - 宿主适配层
</details>

#### 职责与边界

基于 bpmn-js 7.5 的 BPMN 流程设计器/属性面板**组件库**，以 `@portal/bpmn` workspace 包被 portal 引入（不是独立站点）。双入口：`src/index.js`（组件出口 + inject 宿主适配 `src/adapter/`）与 `package/`（设计器本体：ProcessDesigner.vue 画布 + PropertiesPanel.vue 属性面板及 properties/{form,listeners,flow-condition,select-assign,multi-instance} 子模块）。portal 的宿主页通过 portal-bpmn-adapter.js / adapter-middle-platform.js 对接。

### md-ui-docs — 组件文档站

`@mdzy/md-ui-docs`：md-ui 组件库文档预览站，极简 vite 单页（无路由库，`App.vue:34-43` 自管 key→component 路由表）。页面 = RoadmapHome（落地进度总览，数据 `src/roadmap-data.js`）+ 27 个组件 Demo 页。vite alias 直接把 md-ui 指到 `packages/md-ui/src` 源码，改组件即时生效。dev 端口 5199。

---

## 核心系统深入分析

## 1. 微前端平台壳体系（platform ↔ 子应用）

<details>
<summary>Related Source Files</summary>

- `apps/platform/src/plugins/micro-app/lib/micro-app.local.js` - 本地 fork 的 micro-app
- `apps/platform/src/plugins/micro-app/lifeCycles.ts` - 子应用生命周期
- `apps/platform/src/plugins/micro-app/routerGuard.ts` - 主子路由同步
- `apps/platform/src/const/appConf.ts` - BASE_NAVS_URL（/dms/index.html 等）
- `apps/qms/src/utils/micro-app/microEnv.js` - 子应用侧环境检测
</details>

### 问题与方案

QDT 有 4+ 个独立演进的前端应用，需要一个统一入口。常规做法是 monolithic 单应用或 iframe。本项目选择 micro-app 微前端：子应用保留独立构建/部署能力（`/xx/index.html` 平级部署），同时能嵌入壳获得统一登录/菜单；iframe 仅作兜底（iframe-micro-view.vue）。

### 子应用集成契约

| 契约点 | 实现 |
|-----------|------|
| 环境检测 | 子应用 `window.__MICRO_APP_ENVIRONMENT__` 判断独立/嵌入形态 |
| 权限收敛 | 嵌入形态下 authMenu 只取 `sysAuthMenu.QDT` |
| 路由回传 | 子应用跳转经 subAppEventMsg/baseRouter 通知主壳 |
| 依赖单例 | 各 vite.config 强制 vue/element-plus 单实例（dedupe），防 pnpm 拆双实例 |

### 部署寻址约定

所有系统按 `/xx/index.html` 平级部署（portal=`/portal/index.html`、dms=`/dms/index.html`…），互相用 BASE_NAVS_URL / navUrl / qdtUrl 指路；后端统一 `/api/` 相对路径 + nginx 反代（SaaS 环境构建期为绝对网关域名）。

## 2. 统一权限体系

<details>
<summary>Related Source Files</summary>

- `apps/platform/src/store/modules/user.ts` - authMenus 合成（:575-620）
- `apps/qms/src/services/menuPermission.js` - 三级权限服务
- `apps/qms/src/router/index.js` - 守卫双重校验（:290）
- `apps/dms/src/router/index.ts` - setFilterHasAuthMenu 过滤子路由（:92）
- `apps/mobile/src/store/modules/userInfo.js` - setAuthMenu（:249,288）
</details>

### 数据流

```mermaid
flowchart LR
    Login["登录（任意 app 或 SSO）"] --> UserInfo["userCenter/user/getUserInfo"]
    UserInfo --> SysAuth["sysAuthMenu.QDT 菜单树"]
    SysAuth --> AuthMenu["store.user.authMenu"]
    AuthMenu --> MenuFilter["路由守卫 hasAuth 过滤"]
    MenuFilter -->ActionCode["actionCodeList 操作权限"]
    MenuFilter --> PdKey["qms: pdKey 产品/流程权限矩阵"]
```

所有 app 权限同源：菜单权限（authMenu 的 key=菜单名）+ 操作权限（actionCodeList）两级；路由 meta.code 与 authMenu 匹配。qms 额外有按产品/流程 key 的操作矩阵（create/edit/print/copy/reportDown/redistribution/downloadAttachment）。

## 3. 统一 API 请求层

<details>
<summary>Related Source Files</summary>

- `apps/qms/src/config/request.js` - 核心请求层（最完整，约 900+ 行）
- `apps/qms/src/config/request/axiosCancel` - 重复请求取消
- `apps/dms/src/config/request.ts` - 同源变体（CSRF/分享 token）
- `apps/tms/src/config/request.js` - 同源变体
- `apps/qms/src/api/const/module.js` - 网关后缀常量
</details>

### 三层约定

```mermaid
flowchart LR
    A["api/const/*.js URL 常量 = 网关后缀+路径"] --> B["api/modules/*.js ajax 函数"]
    B --> C["config/request.js axios 单例+拦截器族"]
    C --> D["后端 BFF 网关"]
```

拦截器族职责（以 qms 为基准，tms/dms/mobile 同源）：token（KEY_USER_TOKEN）、租户（MDZY_SAAS_TENANT_ID/MD_TENANT_ID）、多厂区编码快照 COMP_CODE_SNAPSHOT、语言 MDZY_I18N_HEADER_NAME、时区 TIMEZONE_HEADER、重复请求取消、下载流错误拦截、401 踢登、账号锁定。

**AI 排查提示**：看一个接口在前端的调用链，从 `api/const/` 里找 URL 常量 → `api/modules/` 找函数 → 看 `config/request.js` 拦截器是否改写了请求。

## 4. md-ui 设计系统与 filter 族

<details>
<summary>Related Source Files</summary>

- `packages/md-ui/src/index.ts` - 549 行出口（60+ 组件导出 + MdUI 插件）
- `packages/md-ui/src/components/filter/MdFilter.vue` - 筛选容器（405 行）
- `packages/md-ui/src/components/filter/MdFilterSelect.vue` - 最大子项（898 行）
- `packages/md-ui/src/components/filter/composables/useFilterOptions.ts` - 静态/远程选项统一分页
- `packages/md-ui/src/utils/i18n.ts` - 跟随宿主 vue-i18n 的 useMdI18n
- `packages/md-ui/tests/` - 38 个 vitest 测试
</details>

### 问题与方案

46 个组件的设计系统，跨 4 个 Vue3 app 共享，还要兼容 element-plus 版本差异（dms 2.4.4 vs md-ui 2.9.11）。方案：peerDeps 声明 + 消费方 vite alias 直引 src 源码 + dedupe 防双实例；i18n 解耦——组件库不自带语言包，`useMdI18n` 从宿主 vue-i18n 实例取 global，缺 key 回退内置中文（兼容 legacy/composition 两种模式）。

### filter 族（全仓库最热目录，2025 年以来 40+ commit）

| 组件 | 文件 | 说明 |
|-----------|------|------|
| MdFilter | filter/MdFilter.vue | 筛选容器：fields 注册、统一重置、关键字搜索、展开收起、searchOnInput 防抖 |
| MdFilterText/Number/Radio/Select/Date/Time/Cascader | filter/MdFilter*.vue | 每种值类型一个子项，自治注册（FilterFieldDef） |
| MdFilterSelect | filter/MdFilterSelect.vue | 898 行：下拉/树面板双模式、查看更多、已选回显浮窗（popoverSingleton 互斥单例） |
| useFilterOptions | filter/composables/ | 静态 options 本地过滤+真分页 / 远程 remote 防抖+分页，requestSeq 丢弃过期响应 |
| useFilterField | filter/composables/ | 子项注册/取值/重置 |

近期提交全部是 UI/UX 打磨（筛选项外框合一、超五条查看更多、回显浮窗互斥单例、禁用选项不可选 #381494），filter 是当前迭代焦点。

### 消费梯度

dms（md-ui 49 处 import，全仓库最高）> tms（49 处）> platform > qms（9 处，另有 vxe-table 体系）> mobile（不用，自建）> portal（不用，用旧 commonmodule/md-components）。

## 5. md-render-form 动态表单引擎（qms）

见「qms 应用详析」一节。设计要点：部件渲染器按 `src/config/widgets.js` 的类型常量分发；容器（card/grid）递归嵌套；自定义部件经 custom-render 透出 customWidget 插槽；表单数据生成/版本工具在 `src/helper/`。电子表单模板（e-form templateJson）→ 该引擎 → 可填写/只读两种形态。

## 6. BPMN 流程设计器

见「bpmn 应用详析」。宿主链：portal 流程设计器页 → portal-bpmn-adapter.js → @portal/bpmn 的 BpmnProcessDesigner（inject 宿主适配）→ package/ 内 ProcessDesigner.vue（画布）+ PropertiesPanel.vue（属性面板）。CI 中 bpmn 因被 portal 以 `workspace:*` 依赖而在 portal-stack job 里先于 portal 构建。

## 7. i18n 公共语言包

<details>
<summary>Related Source Files</summary>

- `packages/i18n/src/zh-cn.json` - 中文语言包（3131 个顶层 key）
- `packages/i18n/src/en.json` - 英文语言包
- `packages/i18n/index.ts` - 4 行出口
</details>

组织方式：**两个扁平大 JSON 即语言包**（key 风格：大写下划线错误码 + `message.xxx` 点分层级，扁平展开约 14719 个 key）。README 明确「各应用共享的公共语言包唯一数据源」，tms/platform/dms/portal 的 src/i18n 旧目录已删；应用私有 key 留在应用侧合并。同包同时服务 Vue2（mobile/vue-i18n@8）与 Vue3 应用（纯 JSON 无框架耦合）。热区本质是业务文案随需求增量（近 14 次提交全是词条增改）。

---

## 基础设施与工具链

## 构建系统

### 构建编排（scripts/run-app.mjs，277 行）

```mermaid
flowchart LR
    Entry["根 package.json build:xxx"] --> RA["run-app.mjs planCommands"]
    RA --> I1["pnpm install --frozen-lockfile --filter 包名...（SKIP_INSTALL=1 可跳）"]
    I1 --> I2["build:* 时先 write-version.mjs 生成 build.json"]
    I2 --> I3["npm run 脚本 --prefix apps/xxx（故意用 npm）"]
    I3 --> Pub["publishAppDist：产物复制到根 dist/"]
    Pub --> Docker["Dockerfile：COPY dist 进 nginx:alpine"]
```

要点：
- **分发表**：短名→包名映射（`APP_PACKAGES`，如 dms→`mdzy-intellgent`），filter 必须用完整包名。
- **pnpm 引导降级链**：PATH pnpm → corepack → `npm exec pnpm@7.18.2`，版本唯一来源是根 package.json 的 `packageManager` 字段（lockfile 格式跟 pnpm 大版本走）。
- **执行阶段故意用 npm**：Jenkins 节点常没有 pnpm/corepack。
- 产物发布：构建后清空根 `dist/` 并从 `apps/<app>/dist` 复制过来，配合根 Dockerfile（仅 2 行：nginx:alpine + COPY dist）。

### 构建模式矩阵

| 模式 | 语义 |
|--------|------|
| build:ci | CI 确定性构建（多为 --mode test；portal 为 gate+build） |
| build:test | 测试环境 |
| build:private | 私有化部署（dms/portal 额外 iconfont-local 本地化图标） |
| build:external | 外网/分享页（platform env.yaml external 块 → external-dms/external-platform） |
| external-private | 外网+私有化叠加 |
| 20+ 客户定制 | dms 的 prod-gaush-qdms、trinomab/osk/whiteson-qdms 等 |

环境配置体系（无 `.env` 文件，被 source-policy 禁止）：

| App | 机制 |
|-----|------|
| platform/tms/qms/mobile | `env.yaml` 环境矩阵（baseApiUrl/applicationPrefix/onlyOfficeUrl/navUrl/userTokenKey/tenantTokenKey）+ mode 脚本 |
| platform 私有化 | `private-config.yaml` + buildScriptPlugin 生成 `window.__APP_GLOBAL_QDT_CONFIG__` |
| portal | `VUE_APP_BUILD_MODE` + `env.process.js` 大 switch + `public/config.js`（window.goConfig 运行时覆盖） |
| dms | `build/config/appConfig.ts` 硬编码运行时配置 + esno build.ts 后处理 |

## CI/CD 流水线

```mermaid
flowchart TD
    Push["git push"] --> V["validate 阶段"]
    V --> S1["source-policy: check:source + check:secrets + test:policy"]
    S1 --> B["build 阶段（node:16.8.0，frozen install 全局一次）"]
    B --> J1["portal-stack: build:bpmn → build:portal"]
    B --> J2["dms / mobile / tms"]
    B --> J3["platform: type-check + build"]
    B --> J4["qms: vitest + build"]
```

要点：lockfile 即缓存 key（`.pnpm-store/` 缓存）；`SKIP_INSTALL=1` 使 run-app.mjs 不再二次安装；bpmn 被 portal 以 workspace:* 依赖故同 job 顺序构建；platform/qms 附加 type-check/vitest。

## 源码治理（本仓库特有）

<details>
<summary>Related Source Files</summary>

- `scripts/repository/source-policy.mjs` - 禁止文件黑名单 + commonmodule 裸导入检查
- `scripts/repository/check-source-secrets.mjs` - 冒烟脚本硬编码口令检查
- `scripts/repository/source-policy.test.mjs` - 17 个用例锁死契约
- `docs/repository-consolidation-baseline.md` - 合并基线（锚点 commit + 全命令 PASS 表）
- `docs/repository-consolidation-manual-checklist.md` - 13 项人工验收清单
</details>

三层防线：
1. **source-policy**（check:source）：对 git 跟踪文件做约 20 条黑名单（node_modules/dist/.env/private-config.yaml/package-lock.json/.gitmodules…）；commonmodule 全部源文件 bare import 必须在 package.json 声明（防隐式依赖宿主）。
2. **check-secrets**：针对 `smoke|debug|capture` 脚本检查硬编码登录常量（LOGIN_/TENANT/USER/PASSWORD 赋字符串字面量即报错；从 process.env 取值安全）。
3. **test:policy**（17 用例）：把契约本身测死——workspace 清单、lockfile 含全部 importer、commonmodule 无 submodule 残留、CI 文本断言（七个 job/frozen install/pnpm 版本）、各 app CI 脚本契约、DMS 业务防回归（logo 不用 public/ 引用、md-input 不直绑 prop）。

## 多仓库合并与同步机制

| 同步档案 | 源仓库 | 规模 | 方法 |
|---|---|---|---|
| docs/bpmn-sync/ | bpmn 仓库（31 笔） | 16 文件 | Vue2→Vue3 语义合并；git apply 正/反向判定落地状态 |
| docs/commonmodule-sync/ | commonmodule 仓库（21 笔） | 3 处净变更 | 揭示两棵树：portal 内副本（活）与 packages 遗留（孤儿） |
| docs/qms-sync/ | frontend-qms（157 提交） | 30 文件 +898/−252 | 逐文件三方对照（base/theirs/ours），按批次记录落点 |
| docs/platform-sync-2026-11-11.md | frontend-platform（94 提交） | 46 改 + 9 新 | 三方合并 + 路径前缀重映射 |
| docs/tms-sync-2026-10-30.md | frontend-tms（227 提交） | 105 文件 +6703/−837 | merge commit + 冲突逐个标注 |

同步流程：①确定源仓库+增量 commit 区间与路径映射（`src/** → apps/<app>/src/**`）→ ②逐提交 git apply 正/反判定 → ③真缺口做 Vue2→Vue3 语义移植，冲突按「本地契约优先、上游意图等价实现」裁决 → ④真实构建 + i18n 词条核对 → ⑤逐提交状态表归档。

## 测试基础设施

| 测试类型 | 工具 | 位置 |
|-----------|------|------|
| 组件单测 | vitest + happy-dom | packages/md-ui/tests（38 文件，含表格冻结/拖拽/列宽专项）、apps/qms |
| 策略测试 | node 内联 runner（兼容 node 14+，无 node:test） | scripts/repository/source-policy.test.mjs（17 用例） |
| smoke 测试 | @playwright/test | apps/tms |
| 类型检查 | tsc --noEmit + vue-tsc | apps/platform（CI 附加） |
| codemod 门禁 | 自研 AST 门禁 | scripts/codemods/run-portal-gates.mjs（portal build:ci 前置） |

## 依赖管理

- **版本锁死点**：pnpm 版本（packageManager 字段）、dms 的 vue 3.4.4、mobile 的 vue 2.6.14（packageExtensions 注入 vue-template-compiler）、Node 16.8.0（CI 镜像 + tms engines）。
- **共享 lockfile**：`sharedWorkspaceLockfile: true` + 策略测试断言 lockfile 含全部 importer。
- **源码直引**：各 app vite.config 把 md-ui/md-components/icons/i18n/biz-adapter alias 到 `packages/*/src`；dms 因 EP 版本差异加 `dedupe: ['vue','element-plus']` 防双实例。
- **依赖自持**：@mdzy/eslint-config 自带 @typescript-eslint/eslint-plugin-vue 具体版本（peerDep eslint>=8）。

---

## 附录：AI 代码定位速查（智能支持导航）

**典型问题 → 先看哪里**（按本仓库路径规律归纳）：

| 现象 | 首查位置 |
|------|---------|
| 菜单不显示/菜单图标异常 | `apps/platform/src/const/menuConf.ts`（菜单树）、`navRailIcons.ts`（code→图标映射）、`store/modules/user.ts:575-620`（authMenus 合成） |
| 页面按钮无权限/操作被隐藏 | 对应 app 的 `services/menuPermission.js`（qms）或守卫 + 路由 meta.code；操作码来自 getUserInfo 的 actionCodeList |
| 工作台待办/卡片问题 | `apps/platform/src/views/home/workbench/`（todo/done/launch/my-team 子目录 + panels/ + components/） |
| 接口报错（PC 端） | 先定 app：培训=tms、质量=qms、文档=dms、平台=platform；再走 `src/api/const/`（URL 常量）→ `src/api/modules/`（函数）→ `src/config/request.js`（拦截器） |
| 电子表单渲染/填写问题 | `apps/qms/src/plugins/md-render-form/`（36 个部件渲染器，widgets.js 类型常量） |
| 流程设计器问题 | `apps/bpmn/package/`（画布+属性面板）、宿主 `apps/portal/src/view/workFlow/processDesigner/` |
| 培训创建（课程/试卷/技能等） | `apps/tms/src/pages/pc/views/training-creation/pages/*.vue` + 同模块 components/；移动端镜像在 `apps/mobile/src/views/training-creation/pages/` |
| 在线填写记录/打印回收 | `apps/dms/src/views/online-fill-record/` |
| 水印/分类水印 | `apps/dms/src/views/watermark/`（rule/ 规则）、`apps/dms/src/views/classifywatermark/` |
| 筛选项 UI/交互问题 | `packages/md-ui/src/components/filter/`（MdFilter.vue 容器 + 7 个子项 + composables/） |
| 通用组件样式/行为 | `packages/md-ui/src/components/<comp>/`（46 个组件，一组件一目录） |
| 图标显示问题 | `packages/icons/src/svg/`（1079 个 SVG）+ `apps/platform/src/const/navRailIcons.ts` |
| 文案/多语言问题 | `packages/i18n/src/zh-cn.json` / `en.json`（公共词条）；应用私有词条在应用侧 |
| 图表颜色/主题 | `packages/chart-theme/src/index.ts`（QDT_CHART_COLORS 五色） |
| 构建失败/环境配置 | 根 `scripts/run-app.mjs`（编排）、各 app `env.yaml`（环境矩阵）、`.gitlab-ci.yml` |
| 登录/SSO 问题 | `apps/platform/src/router/index.ts`（守卫链：SSO ticket/AAD/分享登录）、portal 守卫钩子链 |
| 旧门户（用户中心/系统配置） | `apps/portal/src/view/`（28 个业务目录）、活公共库 `apps/portal/src/commonmodule/`（`#` alias） |
| 移动端问题 | `apps/mobile/src/views/`（Vue2+Vant，注意按需注册在 src/ui/vant/） |
| 文件类型图标 | `packages/md-components/src/file-type-icon/`（MdFileTypeIcon） |

**结构速记**：
- tms 视图在 `src/pages/pc/views/`（不是 src/views/）；portal 视图目录是 `src/view/`（单数）；dms 路由每模块一个目录；mobile 是唯一 Vue2 应用。
- `packages/commonmodule` 是孤儿（勿改）；活代码在 `apps/portal/src/commonmodule/`。
- 网关后缀：tms/qms/qdms/dms/userCenter/wf/basicData/msgCenter。
- 权限永远来自 `sysAuthMenu.QDT`；嵌入 platform 时子应用只取 QDT 段。
- 构建模式：ci/test/private/external/external-private + dms 20+ 客户定制。
