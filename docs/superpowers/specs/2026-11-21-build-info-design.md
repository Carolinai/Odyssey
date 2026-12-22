# 构建信息即时查询 —— 设计文档

日期：2026-11-21（2026-11-21 增补：全端口扫描、IP 记忆、扫描历史存储、长文本悬停、时间解析修复）
状态：已确认（用户批准）

## 意图与背景

同事在 `../../../WorkOrderNeed/三期工程/fetch-build-info.sh`（Windows 包装 `版本110.bat`）里实现了内网 Spring Boot 应用构建信息采集：并发探测指定 IP:端口 的 `/actuator/info`，提取应用名、分支、版本、提交、构建时间、提交时间、dirty。它回答的是"客户环境到底部署的是哪个分支/哪个 commit"，是预修复单（代码分支对比）的前置环节。

现把该能力移植进 Odyssey 作为**即时查询页面**。不能直接跑脚本：生产为 Docker 容器，无 bash/curl/jq 依赖保证；故用 Java 原生实现。

## 目标

- 输入 IP（多个，逗号分隔）与端口（支持 `8080`、`9000-9100` 范围写法），即时扫描并展示结果
- 结果表格 9 列：IP、端口、应用、分支、版本、提交、构建时间、提交时间、dirty，附状态徽标（OK / 有响应无构建信息 / 未响应）
- 一键复制 TSV（Excel 导入用途）
- 挂入「工单」菜单组，子项「构建信息」（用户认可：本质是工单预修复工作流的一环）

## 非目标 / 反目标

- 结果不落库、不关联客户环境、不做定时扫描（二期再做扫描结果回填客户环境块 Server Info / 代码分支）
- 不在服务器上执行外部脚本

## 约束

- 生产环境 Docker，后端只能用 JDK 自带能力 + 现有依赖（Jackson）
- 遵循现有页面骨架：static HTML + `js/common.js` 侧栏 + `style.css`
- 菜单为两级结构（`DEFAULT_MENUS`），内置菜单变更需 `MENU_VERSION` +1 触发老用户存档迁移补入

## 方案取舍

- **移植为 Java 后端 + 前端页面**（选定）：Docker 内零外部依赖，融入系统登录态与菜单体系
- 直接在容器内跑 shell 脚本：否决——依赖不保证，且交互式形态不适合网页
- 结果落库并关联客户：本轮否决（用户明确先看页面效果，二期联动）

## 设计

### 后端

- `BuildInfoService`：
  - 展开端口参数（范围 → 端口列表，去重升序）
  - Java HttpClient 并发 `GET http://ip:port/actuator/info`（默认超时 2s、并发 20，可由请求覆盖）
  - Jackson 解析 `build`（artifact/name、version、time.epochSecond）与 `git`（branch、commit.id 对象取 full/abbrev、commit.time.epochSecond、dirty），兼容脚本处理过的变体；epochSecond 转 `yyyy-MM-dd HH:mm:ss`
  - 每行结果模型：`ip, port, status(OK/HTTP xxx/非Actuator/无构建信息), app, branch, version, commit, buildTime, commitTime, dirty`
- `BuildInfoController`：`POST /api/build-info/scan`，入参 `{ ips: [...], ports: [...], timeout, concurrency }`，返回行数组与汇总计数

### 前端

- `build-info.html` + `js/build-info.js`：
  - 输入区：IP 文本框（逗号分隔）、端口输入（范围写法原样传给后端展开）、超时/并发折叠为高级选项
  - 结果区：表格 + 状态徽标；汇总行「发现应用 N 个 / 有响应未取到 M / 未响应 K」
  - 复制 TSV 按钮
- 菜单：`common.js` 的 `DEFAULT_MENUS` 工单组加 `{ key: 'build-info', label: '构建信息', url: '/build-info.html' }`；`MENU_ICONS` 加图标；`MENU_VERSION` 3→4

## 留给实现者

- 并发实现细节（CompletableFuture/线程池按项目现有习惯）
- 前端交互细节与状态徽标样式按现有页面惯例
- 是否需要针对扫描接口的防滥用限制（内网工具，暂不做，登录态已有）

## 增补（2026-11-21 第二轮，用户 5 点反馈）

1. **全端口扫描**：勾选「扫描全部端口」后端口输入框禁用；全端口 = 1-65535，后端放开 1024 上限（仅此模式）；勾选时前端并发默认自动填 200（仍可改）；全端口模式下后端 rows 只返回**有响应**的行，未响应聚合计数（6 万行 DOM 会卡、且未响应行无查询价值）。非全端口模式行为不变。
2. **IP 记忆**：浏览器 localStorage 存最近发起过扫描的 IP，去重、最多 20 条，输入框 datalist 下拉可选 + 清空记忆入口。仅本地，不进服务端。
3. **扫描历史存储**（用户拍板：服务端 SQLite、全员共享可删）：
   - 每次扫描完成自动入库：主记录（时间、目标 IP/端口描述、是否全端口、超时/并发、三类汇总计数、探测点总数）+ 明细行（只存有响应的行）
   - API：`GET /api/build-info/history`（记录列表，不含明细）、`GET /api/build-info/history/{id}`（明细）、`DELETE /api/build-info/history/{id}`（删主+明细，不记审计——非客户数据，实现者裁量）
4. **长文本悬停**：长文本列（应用/分支/版本/提交/时间/dirty）超出省略 + title 悬停；IP/端口列不省略。样式用新增专用类，不改全站共用的 `.data-table` 基础样式。
5. **时间显示修复**（bug）：git-build-info 插件实测输出 epochSecond 为数字字符串，且 build 嵌在 git 下——解析兼容两种形态并补 `git.build.time` 回落（已修，14/14 绿）。
