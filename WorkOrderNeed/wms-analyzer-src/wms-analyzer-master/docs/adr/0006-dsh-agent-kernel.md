# 把 DeepSeek Harness 的 AI 分析内核装进 wms-analyzer

> **状态更新（后续决定，已实现）**：本文档前半部分记录的是迁移落地时的形态 —— 两个引擎并存、
> 默认 `builtin`、由 `app.ai.engine` 分叉。落地之后决定**收敛为只用 DSH 内核一个**，并把
> 「模型配置」页接成内核的 provider 来源。见文末〈后续：收敛为单一内核，并让「模型配置」页当配置入口〉。
> 前文凡涉及"两个引擎 / 默认 builtin / `app.ai.engine` / `app.dsh.provider` / `app.dsh.model`"的
> 表述，一律以那一节为准（这些开关都已经删掉了）。

## 结论

wms-analyzer 仍然是宿主：账号、角色、项目可见性、工作副本、审计、提问统计、代码防套取、原生前端与 SSE **一律不动**。
被换掉的是它自己那套 agent 循环 —— `AnalysisService.agentLoop`（L517-707）连同周边的预算、上下文瘦身、收口（合计约 1000 行），
改由 DeepSeek Harness（下称 DSH）的内核驱动。

**这不是代码级移植。** DSH 是 Node/TypeScript 的 cordis 插件化 harness，本工程是 Java 8 + Spring Boot 2.7，
两者之间不存在搬代码的可能。落地形态是**进程内嵌式驱动**：wms-analyzer 起一个 DSH 进程当内核，
用协议驱动它，并把 8 个只读工具经 MCP 回授给内核执行。

## 为什么是这个接缝

DSH 对外有三条可编程通道，只有一条同时满足"按会话指定工作目录 + 按会话挂载工具 + 能取消"：

| 通道 | 取消 | 按会话挂 MCP | 按会话选模型/推理强度 | 结论 |
| --- | --- | --- | --- | --- |
| ACP（`dsh --profile acp`） | `session/cancel` | ✅ `session/new` 收 `cwd` + `mcpServers` | ✅ `session/set_config_option` | **选中** |
| SDK 协议（`dsh-sdk-jsonrpc-server`） | ❌ 只有关闭进程 | ❌ 只能靠 profile | ✅ `initialize` | 否 |
| Web / Typert Remote（GUI 那条） | — | — | — | 否：无认证、与 GUI 组合强耦合、非自动化接口 |

依据（本机安装的 `@deepseek-ai/*` 0.1.7-rc.2）：

- `dsh-acp/lib/index.js` L1168 `newSession(params)` 取 `params.cwd` 与 `params.mcpServers`；L592 `toolCallUpdate`；
  L562 `assistantUpdates` 按已提交 assistant 消息的内容块产出更新；L1323 是方法注册表（`session/new`、`session/list`、
  `session/resume`、`session/close`、`session/set_config_option`、`session/prompt`，通知 `session/cancel`）。
- `dsh-app-boot/lib/index.js` L539 `acp: { bundles: ["@deepseek-ai/dsh-base", "@deepseek-ai/dsh-acp-app"] }` —— acp 是随附 profile。
- `dsh/lib/bin.js` L104 `--profile <name>` 与 `--patch <path>`（可重复）；补丁层序为 bundle 层 → profile 层 → `--patch` 覆盖层。
- `dsh-sdk-jsonrpc-server/README.zh.md`「已知限制」明写：**协议没有逐会话关闭或提示词取消方法**。

一条 ACP 连接可以同时跑多个会话，所以 DSH 进程数从"提问数"降到 1（多会话共用）。

## 工具回授：wms-analyzer 自己当 MCP 服务器

8 个只读工具（`list_projects` / `list_dir` / `find_files` / `search_code` / `read_file` / `list_logs` / `search_log` / `read_log`）
由 wms-analyzer 起一个最小 MCP 服务器（Streamable HTTP）暴露，`session/new` 时按会话挂载，URL 里带这次提问的 ask token。
`ToolService.execute(name, argsJson, ctx)` 一行不改 —— 项目边界、路径沙箱、敏感文件黑名单、字符预算全部照旧。

- MCP 客户端版本（本机 `@modelcontextprotocol/client` 2.0.0）：`LATEST_PROTOCOL_VERSION = "2025-11-25"`，
  `DEFAULT_NEGOTIATED_PROTOCOL_VERSION = "2025-03-26"`。只用到 `initialize` / `notifications/initialized` / `tools/list` / `tools/call`，
  这四个方法在该区间内稳定。
- 官方 MCP Java SDK 要求 JDK 17+，本工程是 Java 8，**用不了，只能手写**这四个方法。

## 把"轮次/时长预算、用户停止、工作副本变动"搬进工具层

`dsh-agent-loop/README.zh.md` 明写**没有内置轮次预算**，ACP 也没有"再给几轮"的控制。但每一条工具调用都必须经过 Java 的 MCP 端点，
所以这三件事从"循环控制"改成"工具层准入"：

- **预算用尽** → 工具返回"检索预算已用完，请直接用已有证据收口"，模型自然收口。现在那种"再补一轮不带工具的模型调用"（L666-706）不再需要。
- **用户点停止** → 工具层开始拒绝，模型收口；`session/cancel` 作为兜底。
- **工作副本被切走** → 工具调用直接拒绝并说明原因。现在只在**每轮开始前**查一次（L535），轮内仍有窗口；改完是**每次工具调用都查**，更严。

净效果：预算是"环境事实"而不是"循环条件"，比现在更硬。

> **本分支限定**：上面这三件事里，"轮次/时长预算"那一件后来被整个拿掉了，只剩"用户停止"与
> "工作副本漂移"，再加一条卡死兜底 —— 见〈轮数与时长判断：本分支整个拿掉，只留卡死兜底〉。

## 只读怎么保证：第三层从"白名单"变成"内核没有别的工具"

前两层不变（接口层不存在 commit/push/download；`ReadOnlyGuardFilter`）。第三层用 `--patch` 覆盖层
把 `dsh-base` 里所有会写、会执行、会上网的工具行 `disabled: true` 关掉，内核的工具表里只剩 `mcp__wms__*`：

`tool-bash`、`tool-pwsh`、`tool-fs`（含 write/edit）、`tool-fs-search`、`tool-skill`、`skill-filesystem`、`tool-jobs`、
`tool-web`、`tool-subagent` / `-control` / `-list-agents` / `-fork`、`tool-workflow`、`workflow-ptc`、`tool-plugin-manager`、
`tool-todo`、`tool-goal`、`tool-ralph`、`agent-instructions`、`plan-mode`、`command-*`。

行 id 取自 `@deepseek-ai/dsh-base/cordis.patch.yml`（本机已核对）。再叠一层沙箱 read-only 兜底。

顺带必须说明：`tool-fs-search` 是直接搜磁盘（打包的 ripgrep），既绕过项目绑定也绕过敏感文件黑名单，**禁掉它是必须的，不是可选项**。

## 已知代价（四条，都要认）

1. **交付形态变了。** wms-analyzer 原来的卖点是"源码 + 启动脚本，不用装 Node"。dsh 引擎要求 Node ≥ 24 与一份装好的
   `@deepseek-ai/*`。这一条**默认仍然落在部署前置条件里**（服务能起、能登录、能拉代码，只有提问需要内核），
   但**现在可以打便携交付包把它省掉**（便携 Node + 装好的 dsh 一起进包，`mvn -Pportable`）——
   见下面「Node 依赖与交付形态」一节，那里的体积与平台约束都是实测数字。
2. **流式粒度变粗。** ACP 只发**已提交**的语义更新（`assistantUpdates` 按已提交 assistant 消息的内容块切），
   **不发上游逐 token 增量**（README：「原始提供方增量…不会进入协议」）。所以打字机效果要由 Java 侧按块重新切片模拟，
   不是上游真实增量。前端 SSE 事件与 `AnswerCodeLimiter` 的接口不受影响，但"看起来在流"这件事的性质变了。
3. **模型协议适配层已退役并删除。** `ai/` 那 2617 行（5 个协议适配 + `HttpTransport` + 文本工具协议兜底）
   已随 builtin 引擎一起删掉，provider 适配归 DSH；`ai/` 只剩 `AiMessage` / `AiToolDef` / `ToolCallMarkup`。
4. **对话历史被压平。** 一次提问开一个内核会话（会话之间不共享上下文），而 ACP 的 `session/prompt` 只有
   "用户内容块"，没有系统消息这个角色 —— 所以 `PromptFactory` 拼出来的 system + 历史 + 本次提问会被压成
   一段提示词递进去。用户看到的行为不变（模型确实看得到历史），但内核那边没有真实的多轮消息结构，
   前缀缓存也谈不上。要做真正的多轮，得把 `t_chat_session` 映射到内核的 `session/resume`，那是另一件事。

## Node 依赖与交付形态

冲突是硬的：本工程原有的交付卖点是"不用装 Node/Redis/Git/DB"，而 DSH 内核是 Node 写的。
**收敛为单一内核之后，这个冲突不再是"某个可选功能的代价"，而是必须写在文档最显眼处的部署前置条件**：

1. **默认形态**：分析功能要求机器上有 Node（≥ 24）与一份装好的 `dsh` 包及其依赖。
   这与 `gitlab.mingdutech` 的自签证书同一个性质：一条"机器上得先有"的事，写进环境要求与常见问题。
   内核入口 `app.dsh.entry`（`dsh` 的 `lib/bin.js` 绝对路径）**可以留空**，那时 `DshAcpClient.resolveEntry`
   按「随包内核 → 开发态组装的内核 → 服务目录 → 跟着 node 可执行文件上溯」的顺序自动探测；
   探测**只认 `lib/bin.js` 文件本身**，因为 `$DSH_HOME/profiles/node_modules` 下那个同名目录是个 0 文件的
   空壳（照着它启动只会得到一个看不懂的报错）。
   **依赖没装好时提问明确报错**，不静默降级（降级会让人以为在用内核，比报错糟得多）。
2. **便携交付（已实现）**：把便携 Node 与一份装好的 `dsh` 一起打进交付包，
   `app.dsh.node-path` 与 `app.dsh.entry` 由 `start-jar` 脚本自动指到包内那份 ——
   服务器上只要有 JDK 就能跑，`node-path` / `home` / `entry` / `env` 都是可配的绝对路径，接口不用改。
   落地是 `scripts/make-portable-harness.ps1`（组装 + 自检）与 Maven 的 `portable` profile（产出 `target/harness/`）。

   实测数字（Windows x64，dsh `0.1.7-rc.2` 从公网 npm 装）与几条必须记住的边界：

   - **体积约 545 MB**：便携 `node.exe` 85 MB + `node_modules` 457 MB（装了 519 个包，顶层 159 个目录），
     其中 `@deepseek-ai` 占 240 MB。**刻意没有瘦身**：虽然不少能力（`node-pty` 27 MB、
     `sherpa-onnx` 22 MB、`sharp` 19 MB）已经被只读覆盖层关掉，但那层是**按行 id** 关工具的，
     删掉包会让那些行解析不了 —— 与其把"明确关掉"换成"加载期的未知行为"，不如留着完整的发行版。
   - **不能跨平台拷**：依赖里有 13 个原生模块（`node-pty`、`@koromix/koffi-win32-x64`、
     `@img/sharp-win32-x64`、`sherpa-onnx-win-x64`、`node-addon-require-builtin-win32-x64-msvc`），
     都是 win-x64 的二进制。要发 Linux 就得在 Linux 上重跑组装脚本。
   - **别用 DSH Desktop 自带的那份 `dsh`**：那份被桌面应用改造过（`package.json` 里 90 个依赖，
     含 `react-dom`、`dsh-desktop-*` 等），既大又和这里的用法无关。从 npm 装才是干净的一条线。
   - **`acp` 不需要预先准备 `profiles/acp` 目录** —— 它是 `dsh` 包自带的应用定义。
     组装脚本的自检正是配一个**空 `DSH_HOME`** 跑的，证明的就是这一条在部署机上成立。
   - 组装脚本里那个 `.ps1` **必须带 UTF-8 BOM**：Windows PowerShell 5.1 会把无 BOM 的脚本
     按 ANSI/GBK 解析，注释里的中文会把字符串引号吞掉，整个脚本语法崩塌（报一堆
     `Missing expression after ','`）。这是踩过一次的坑，不是理论风险。

另外两条与交付相关的实现口径：

- 内核进程的工作目录固定在 `./data/dsh`（`app.dsh.working-dir`，不存在会建），**不放在源码目录**：
  内核会从自己的 cwd 里找 `.dsh` 配置与会话数据，让它和运行期状态待在一起，也就顺带保住了
  "删掉 `./data/` 等于恢复出厂设置"这条口径。
- `app.dsh.stop-on-shutdown: true` 时关服务会一并收掉内核进程（先 `destroy`，3 秒不退再 `destroyForcibly`）。

## 免登录端点与它的三道门

MCP 端点（`/mcp/ask/{token}`）是**全站唯一免登录的接口**，这不是疏忽而是必须：内核是一个独立进程，
它没有浏览器会话，而"必须登录"那条拦截器挂在 `/api/**` 上。所以门是另外三道，缺一不可：

1. **一次性令牌**：每次提问现生成、只映射到"这一次提问的上下文"（项目、分支、工作副本、兜底时长、SSE 通道），
   拿不到用户、角色、或别的项目；提问结束（成功/失败/中止都算）立刻注销。
2. **只认回环地址**：内核只在本机跑，所以非 `127.0.0.0/8`、`::1` 的请求一律 403。
3. **路径上不能出现 `patch` 等禁用词**：`ReadOnlyGuardFilter` 的禁用关键字里有 `/patch`
   （`download|export|archive|zip|bundle|patch|raw|blob|commit|push|merge|packag|tarball`），
   端点命名要避开 —— 这是既有过滤器无意中给的一条硬约束。

顺带记一笔：`ReadOnlyGuardFilter` 放行 `GET/POST/DELETE/HEAD/OPTIONS`，所以 POST 形态的 MCP 天然可用。

## 轮数与时长判断：本分支整个拿掉，只留卡死兜底

> **这一节讲的是分支差异，不是主线现状。** 主线（`dev_harness` / `dev_harness_portable`）保留了
> 上文那套"按思考级别给轮数/时长预算、到点暂停、人点「继续查」再叠一份"的做法；本分支
> （`dev_harness_unbounded`）就是它的对照实验：**把"轮数"与"时长"这两类判断从工具准入里删掉**，
> 查几轮、查多久由模型自己判断。

**决策。** `DshAskContext.admission()` 里与"检索预算"有关的两道闸 —— **轮数用完**与**检索次数用完**
（连同它们的状态字段）—— 整个删掉，`app.ai.thinking-budgets` 整块配置与 `AppProperties.Ai.Budget` /
`budgetFor` / `totalRounds` / `defaultThinkingBudgets` 一并删除。删完之后它只剩三类判断：页面连接已关闭
（抛错中止）、工作副本漂移（抛错中止）、**用户手动停止或卡死兜底到点**（两者都走"不再放行工具"的收口）。
`AppProperties.Ai` 只剩 `totalTimeoutSeconds(int resumeCount)` 一个算式，由提问侧给内核那一轮设超时、
`AskController` 给 SSE 连接设兜底超时**两处共用**（各算一遍的后果是踩过的：续查加了时间却没加连接超时，
那次提问会在跑完之前先被"分析超时"打断）。

**留下的唯一时长是卡死兜底。** `app.ai.safety-timeout-seconds`（默认 7200 秒）不是产品判断，而是
"防挂死"：内核或上游网关卡住了，总得有人把这一轮掐掉，否则这次提问、以及它占着的那个内核会话，
会一直挂在那儿没人收。它不随思考级别变 —— 思考级别现在只管推理强度（`reasoning_effort` 与 token 预算）。

**到点之后仍是"暂停"，不是"收口"。** 兜底到点后不再放行工具、用已经读到的证据作答，回答下面挂一颗
「继续查」，按 `app.ai.continue-timeout-seconds`（默认 3600 秒）再叠一份**时间**，一条问题链最多
`app.ai.max-continues` 次（默认 5）。本分支**没有 `continue-rounds`**：续的是时间不是轮数，
接口里的 `continueRounds` 一律传 0，前端在 `<= 0` 时把按钮写成「继续查（再查一次）」。
续查不是"恢复现场"：内核会话在一次提问结束时就 `session/close` 了，续查是**新的一次提问**，
靠历史里那份"已经查到的部分结论"接上（提示词里另有一句"接着往下查、别重复已经查过的位置"），
所以它会体现为提问统计里多出来的一次提问 —— 这是实话，它确实多花了一次钱。

**为什么去掉轮数。** 平台的"轮"本来就是折算出来的近似值（内核没有"轮"这个概念：
**连续一串 `tool_call` 算一轮**、**一条助手消息按 `messageId` 算一轮**，刻意不数 `agent_thought_chunk`，
否则同一条消息会被数两遍），拿一个近似值当硬闸门，误伤的正是"正常但慢"的提问；而内核自己**没有轮数上限** ——
模型不再要工具、直接给结论，这一轮就结束了。既然"该不该接着查"最终还是取决于模型自己手里证据够不够，
平台就不再代它判断。轮数仍然数出来，但只用于界面进度、审计与统计，不再参与任何准入判断。
（随之消失的还有"检索次数"闸，以及它那条"单轮最多 8 次工具调用"的防跑飞上限：本分支连单轮的
工具调用次数都没有平台侧限制，只有内核自己的 `maxParallelToolCalls`（默认 10）—— 它限的是
"同一时刻并行几个"，不是一轮的总次数。）

**实测依据（本机开发实例 `data/audit/*.log`，2026-10-12 ~ 10-14）。** 轮数闸不是理论上的紧：
「中」档（当时 15 轮上限）的提问**反复停在正好 15 轮**，而模型耗时只有 84–165 秒（时长预算是 600 秒）——
撞的一直是轮数，不是时长。同一批记录里，15 轮会产生 **56 次**工具调用，也就是说"单次回答超过 40 次
工具调用"这条告警在正常深层提问上会稳定触发（按设计只留痕、不熔断，见下面的代价清单）。
更早、预算还没收紧时有 45 / 57 / 64 轮的提问，模型耗时 357 / 557 / 735 秒 —— 难问题自然就要几十轮，
这正是本分支存在的理由。

**代价（真实代价，不是优点，要记账）：**

- **成本超线性**：每一轮都要把累积的上下文整份重新 prefill 一遍，查得越久、每一轮越贵 ——
  一次长提问的花费不是"轮数 × 单价"那样线性叠加。
- **人要一直等**：没有"到点先给一版中间结论"的机制了（那正是被删掉的预算暂停在做的事），
  兜底 2 小时；中途想要结论只能自己按停止，而手动停止只是收口、不会挂「继续查」。
- **内核 compaction 可能悄悄压掉证据**：上下文压缩归内核，平台看不见也插不上手，
  长提问里越可能把前面读到的证据压掉，而模型不一定还记得自己读过什么。
- **长提问期间工作副本动不了**：切分支 / 拉取代码 / 删空间这些要改写工作副本的动作会给提问让路，
  有人正在查时它们直接被拒绝（清理任务跳过）—— 提问跑两小时，这两小时里这个项目的副本就动不了。
- **防套取留痕变多**：单次回答的工具调用超过 40 次就会留一条告警（`ExtractionWatch.ONCE_TOOL_CALLS`），
  这条规则**按设计只留痕、不熔断**，而本分支没有轮数上限，正常难题现在会稳定越过它。
  真正会熔断的是另一条：**10 分钟内提问次数**达到告警阈值的 2 倍，而它数的是提问次数、不是单次读了多少。

**被否掉的替代方案 = 按思考级别给检索预算。** 那正是主线的做法（历史决策见
`docs/adr/0001-thinking-level-drives-budget.md`），本分支是它的对照实验：一边由平台替模型判断
"该查多久"、到点掐断再让人手动加，一边把这件事整个还给模型、只用一条卡死兜底兜住极端情况。
判据很具体：看一次提问的成本分布，以及"其实是证据不足、却被预算掐断"的次数 ——
前一套会低估（正常难题被截断），后一套会超支（没人拦着）。

**这不是新实验，是把 0001 之前那版行为再跑一遍。** 0001 记过当时的实测：完全不限轮数、只靠提示词劝
模型"够了就停"，实测无效 —— 模型会一直"再确认一下"；一次提问跑了 **45–64 轮**、**60–785 秒**
（最久那次 13 分钟里有 **123 次**工具调用，工具只占 45 秒，其余几乎全是模型往返）。
与本分支的差别只有两点：内核换了（DSH 自带 compaction 与重复调用的提醒），以及现在有那条 2 小时的卡死兜底。
所以本分支的**预期本来就是"回到那个成本档位"**，而不是"模型学会了自己停下来"；真要判断它值不值，
看的是那些长提问的答案比主线被掐断时**明显更完整** —— 如果只是更慢、答案没有更完整，0001 的结论就仍然成立。

## Considered Options

- **SDK 协议当驱动面**：否决。没有取消（README 明写靠关进程），不能按会话挂 MCP。
- **Web/Typert Remote 通道**：否决。无 TLS/认证/来源策略，与 GUI 组合强耦合，不是自动化接口。
- **把工具做成 DSH 原生插件（npm 包）**：可行，但要写 TS、进 profile 安装、且每次提问的工具上下文要靠 profile 变体区分。
  MCP 用 `session/new` 就能按会话挂载，更贴合"一次提问一个工具上下文"。
- **在 Java 里重写一遍 DSH 的循环**（压缩、工具注册表、多 provider）：否决。永远追不上上游，且丢掉这次迁移的全部意义。
- **每个提问起一个 DSH 进程**：否决。ACP 一条连接多会话，共用进程能把进程数压到 1。
- **保留双引擎**：选中（`app.ai.engine: builtin | dsh`，默认 builtin）。这是回退路径，也是"没装 Node 的部署"的默认形态。

## Consequences

- `AnalysisService` 的 `agentLoop` / `SseListenerAdapter` 变成 `AgentEngine` 的一个实现；`run()` 的收尾
  （审计、提问统计、`sse.done`、`markAskIdle`）不动，`AskController` 不动，前端不动。
- 停止/漂移/卡死兜底语义下移到工具层，需要一个包着 `ToolService` 的准入层（MCP 端点内），`ToolService` 本体不动。
  （迁移时这里还包含"轮次/时长预算"，本分支已按〈轮数与时长判断…〉一节删除：`admission()` 只剩
  连接断开、漂移、停止三道闸加一条兜底时长。）
- `app.ai.thinking-budgets` 的 `rounds` / `timeout-seconds` 在迁移期曾当成工具层拒绝阈值；
  **本分支已连同整块配置删除**，只有 `app.ai.safety-timeout-seconds` / `continue-timeout-seconds` /
  `max-continues`，算式是 `AppProperties.Ai.totalTimeoutSeconds(int resumeCount)`。
- dsh 引擎下 `AiModelConfig`（URL / APIKey / API 格式 / 文本协议兜底）不再被使用，模型选择改由 DSH 的 provider 与模型目录决定。
  「模型配置」页与 DSH 路由之间需要一层映射 —— 这一条留作后续 ADR 或本文补充。
- **审计字段缩水（要记账）**：`promptCacheHitTokens` 在 ACP 下拿不到（只有 `usage_update` 的 `used`/`size`），
  审计里的"缓存命中 N%"要么留空、要么用 usage 推算。`rounds` 也变成由 assistant 消息数/`step` 推算。
- 运行期多了一个子进程要管：启动、健康检查、崩溃重启、服务关闭时一并收掉。
- 引擎接缝落在"一次提问"这一层：`AnalysisService.run()` 里按 `app.ai.engine` 分叉，
  两个引擎看到的输入是同一个 `AskRunContext`，产出是同一个 `AgentResult`（两者都从
  `AnalysisService` 里提了出来，成了独立的包内类型）。
- **builtin 的循环刻意留在原处**（`AnalysisService.agentLoop` + `SseListenerAdapter` 一行未动）。
  把 350 行已经验证过的代码搬进一个新类，而不做编译验证，风险大于收益；接缝的价值已经由
  `AskRunContext` / `AgentResult` 这对类型提供了。真要搬，那是下一步的独立改动。

## 附：实现时对着上游核对过的协议事实

这些不是照记忆写的，是从本机安装的 `0.1.7-rc.2` 包里逐条读出来的。留在这里，免得下次有人再考古一遍。

**ACP（`@agentclientprotocol/sdk` schema + `dsh-acp/lib/index.js`）**

- `PROTOCOL_VERSION = 1`。方法名：`initialize` / `authenticate` / `session/new` / `session/list` /
  `session/resume` / `session/close` / `session/set_config_option` / `session/prompt`，
  通知 `session/cancel`；反向通知 `session/update`，反向请求 `session/request_permission`。
- 分帧：`@agentclientprotocol/sdk/dist/stream.js` 的 `createJsonStream` 就是
  `JSON.stringify(message) + "\n"`（UTF-8），读侧按行 trim 后 `JSON.parse`。
- `initialize` 返回 `{protocolVersion, agentInfo, agentCapabilities{mcpCapabilities{http:true},…}, authMethods}`。
  `mcpCapabilities.http` 是 `true`，所以 HTTP 形式的 MCP 服务器是被支持的（我们的方案依赖这一点）。
- `session/new` 参数 `{cwd, mcpServers}`，返回 `{sessionId, configOptions}`；`cwd` 与 `mcpServers`
  都在发布会话之前过一遍校验，但**两者的失败方式不一样**：`cwd` 不对会明确报错，而 `mcpServers`
  的条目形状不对是**静默丢弃** —— 不报错、不挂载、提问照常成功。下面 MCP 一节有实测的形状表；
  别因为"这一步不报错"就以为工具挂上了。
- `configOptions` 的形状是内核定的：`model` 项的 `options` 是**按提供方分组的两层结构**
  （`{group, name, options:[{value,name}]}`），值是 `JSON.stringify([provider, model])`；
  `reasoning_effort` 项是**平铺数组**，值是各档位 id，"提供方默认"是空串。
- **选项表跟着当前模型走，而 `session/set_config_option` 的返回就是更新后的整张表
  （`result.configOptions`）—— 必须拿它刷新本地快照。** 实测（0.1.7-rc.2 + 平台自己生成的 provider 补丁）：
  `session/new` 报的是**内核默认模型** `deepseek-official/deepseek-v4-flash` 的
  `["off","low","high","max"]`，`set_config_option(model)` 之后才换成平台路由的
  `["","low","medium","high"]`。只认 `session/new` 那一份（也就是把 set 的返回丢掉）会挑出 `off`
  发给一条不认它的路由，内核以 `Invalid params: unknown reasoning effort for …` 拒掉，**整轮提问失败** ——
  踩过一次，所以 `Session.refreshOptions` 不是可选的。
- `off` **不是**"提供方默认"，空串 `""` 才是：`off` 在 pi-ai 那边只是"不发这个参数"，
  一条没把 `off` 写进 `reasoningEfforts` 的路由就是**不认**它（校验和公布用的是同一份 efforts）。
- 权限请求的选项：`allow-once` / `allow-always`（如果有）/ `reject-once`，`kind` 形如
  `allow_once` / `reject_once`；响应是 `{outcome:{outcome:"selected", optionId}}`
  或 `{outcome:{outcome:"cancelled"}}`。
- `session/prompt` **一轮结束才结算**（"内核空闲且有序更新都交付完之后"），所以它是个阻塞调用；
  这也是为什么需要 `flushNotifications` 这种屏障：`prompt` 的响应可能先于最后几条 `session/update` 到达。

**CLI（`dsh/lib/bin.js`）**

- `dsh <name>` 等价于 `dsh --profile <name>`（L128 显式展开）；`--patch <path>` 可重复（`collect`）。
  所以调用形式是 `node <dsh 包的 lib/bin.js> --profile acp --patch <overlay>`。
  **`DSH_HOME` 与包放在哪无关**：它只决定内核把自己的配置与会话记录写到哪。本工程把它默认隔离成
  `./data/dsh/home`（而不是留空去继承 —— 留空的结局通常是退回开发者个人的 `~/.dsh`）。
- acp profile 的 bundle 是 `["@deepseek-ai/dsh-base", "@deepseek-ai/dsh-acp-app"]`；
  `acp` 那一行的 config 里写着默认的 `provider` / `model`，`session-title-llm` 已经被 acp bundle 关掉，
  `hmr` 也是。

**MCP（`@modelcontextprotocol/client` 2.0.0）**

- **`mcpServers` 条目必须是 `{name, type:"http", url, headers}`，`type` 与 `headers` 缺一不可。**
  这是实跑出来的，不是纸面推导（拿 0.1.7-rc.2 内核 + 一个记账用的假 MCP 服务器逐形状试，
  看内核有没有真的发请求、以及模型请求体里有没有工具）：

  | 条目形状 | 内核有连 MCP 吗 | 模型拿到的工具 |
  | --- | --- | --- |
  | `{name, url}` | ❌ 零请求 | 只有自带工具 |
  | `{name, type:"http", url}` | ❌ 零请求 | 只有自带工具 |
  | `{name, url, headers:[]}` | ❌ 零请求 | 只有自带工具 |
  | `{name, type:"http", url, headers:[]}` | ✅ `server/discover` → `initialize` → `notifications/initialized` → `tools/list` | 自带工具 + `mcp__<server>__<工具>` |

  失败是**静默**的：`session/new` 照样返回 `sessionId`，`agentCapabilities.mcpCapabilities.http` 照样是
  `true`，只是那条服务器被丢掉了。`headers` 的形状是 ACP 的条目数组 `[{name, value}, …]`，不是对象
  （写成交付对象会在 `entriesToRecord` 的 `for…of` 上炸）。**`headers` 无内容时也要发空数组**，
  所以 `DshAcpClient.httpMcpServer` 里那句"有 header 才发"是 bug，改回去就等于把工具表清空。
- 工具名带命名空间：`mcp__wms__search_code`。另外 `mcp-resources` 会额外贡献 3 个资源读取工具
  （`list_mcp_resources` / `list_mcp_resource_templates` / `read_mcp_resource`），所以"只读工具"是
  8 + 3 而不是恰好 8 个 —— 这三个也是只读的，硬约束不受影响。
- **静默失败的后果要记住**：只读覆盖层把内核自带工具全关了，工具表就只剩 MCP 那一条来源；
  这条一断，模型手里**一个工具都没有**，于是它把工具调用当普通文本吐出来（DeepSeek 的
  `<｜｜DSML｜｜ calls>` 标记），页面上是一段看不懂的东西，答案没有任何代码依据，而且工具耗时只有几十毫秒。
  见到"答案像乱码、耗时可忽略"的现象，先查工具表是否真的挂上了，别怀疑提示词或模型。
- `LATEST_PROTOCOL_VERSION = "2025-11-25"`，`DEFAULT_NEGOTIATED_PROTOCOL_VERSION = "2025-03-26"`。
- 我们实现的是 Streamable HTTP 的最小子集：`initialize` / `notifications/initialized` / `ping` /
  `tools/list` / `tools/call`。请求回 `application/json`（规范允许服务端在
  `application/json` 与 `text/event-stream` 之间二选一），通知回 202 空体。
- 刻意不做 `Mcp-Session-Id`：本服务无状态，一次提问的上下文全挂在 URL 的令牌上。
- 协议修订号按客户端报的回显（认得 2024-11-05 / 2025-03-26 / 2025-06-18 / 2025-11-25），
  认不出来退回 `2025-03-26`。官方 MCP Java SDK 要 JDK 17，本工程是 Java 8，所以这四个方法是手写的。

## 附：两份覆盖层的实测核对（不是纸面推导）

在动手写 `DshProviderOverlay` 之前，拿两台机器上真实装着的 0.1.7-rc.2 内核把两份补丁**真的加载了一遍**，
用的是 `dsh` 自带的配置转储（它会合成整棵插件树再退出，不挂载任何服务）：

```
node <dsh>/lib/bin.js --profile acp --dump-config \
     --patch dsh/dsh-readonly.patch.yml \
     --patch <按 DshProviderOverlay 的输出逐字仿写的 provider 补丁>
```

结果（退出码 0，两个补丁都被接受）：

- **只读覆盖层 42 行全部命中。** 把它写的每个 id 与转储里内核实际拥有的 95 个行 id 做了差集：
  **一个空放的都没有**；逐行确认 `disabled: true` 的有 42 行（`sandbox-policy` / `approval` 两行
  是策略行，效果看的是 `mode` / `policy` —— 转储里确认为 `mode: read-only` 与 `policy: ask`）。
  这条以前只有结构性校验，现在是实测过的。
- **provider 覆盖层逐字段原样落地**：`displayName` 的中文、`api: openai-completions`、`baseURL`、
  `apiKeyEnv: WMS_AI_KEY_1`、`thinkingBudgets` 四项、`models[].id/name`（`maxTokens` 只在「模型配置」
  页上真的填了最大值时才出现 —— 默认留空，由内核回退到适配器默认的 32,768）、
  `reasoningEfforts` 三档；`agent-default-model` 收到的 `provider` 就是 `wms-1`。
  也就是说"平台生成 provider 补丁"这条路是通的，不是猜想。

顺带纠正两处原本写错的交付细节：

- **`--profile acp` 不需要预先存在 `$DSH_HOME/profiles/acp` 目录。** `acp` 是
  `dsh-app-boot` / `dsh-acp-app` 里自带的应用定义，上面那条命令在没有该目录的机器上直接就跑通了。
  真正的部署前置条件是**装上 `@deepseek-ai/dsh` 这个包**（它带着自己的 bundle），不是准备 profile 目录。
- **`app.dsh.entry` 不要照着 `<DSH_HOME>/profiles/node_modules/@deepseek-ai/dsh/lib/bin.js` 猜。**
  实测那台机器上这个目录存在但是个空壳，真正的入口在 DSH Desktop 的
  `<安装目录>\resources\app.asar.unpacked\node_modules\@deepseek-ai\dsh\lib\bin.js`。
  `DshAcpClient` 的报错文案已按这条改写。

## 后续：收敛为单一内核，并让「模型配置」页当配置入口

**背景。** 上面那套"两个引擎"是迁移期的过渡形态：`app.ai.engine` 在 `AnalysisService.run()` 里分叉一次。
落地之后这个分叉的代价大于它的价值 —— `builtin` 那条路要一直保持能用，于是每次动引擎行为都得考虑两边，
而实际提问只会走其中一条。所以**只保留 DSH 内核一个引擎**。

**为什么「模型配置」页能留下。** 因为内核的 provider 定义本来就是**普通的 patch 行**：
`llm-pi-ai` 的 `config.providers` 就是 `{baseURL, api, apiKeyEnv, models[]}`，而 `--patch` 可重复、
优先级最高。于是平台可以自己生成一层补丁，把页面上的配置送进内核 —— 管理员看到的界面一个字都不用改。
落地在 `DshProviderOverlay`：每次提问前生成 `./data/dsh/wms-providers.patch.yml`，
里面是 `llm-pi-ai`（每条启用的配置一个路由 `wms-<配置id>`）与 `agent-default-model` 两个 patch 行，
作为第二个 `--patch` 传给内核。会话路由由这次提问选中的那条配置决定（不再是 `app.dsh.provider/model`）。

**密钥的走法。** 补丁里**只写引用不写密钥**（`apiKeyEnv: WMS_AI_KEY_<id>`），真钥匙由平台解密后放进
内核子进程的**环境变量**。依据是 `dsh-authorization` 的凭据解析顺序：继承的环境变量 >
托管的 `$DSH_HOME/.credentials.yaml` > 项目/用户 `.env` —— 环境变量优先级最高，且密钥不落任何
DSH 自己的文件。代价是**环境变量在子进程启动时固定**，所以改了 APIKey 就得换进程：
`DshAcpClient` 按启动指纹判断，内核空闲时自动重启，还有会话在跑时明确报错让用户稍后重试
（不把别人正在用的内核从脚下抽走）。这就是"改配置不是即时生效"的原因。

**协议映射。** 内核的多提供方适配器只挂三种传输协议：`openai-completions` / `openai-responses` /
`anthropic-messages`。平台的 `ApiFormat` 五种里 `OPENAI` / `OPENAI_RESPONSE` / `ANTHROPIC` 一一对应；
`GEMINI` 与 `OLLAMA` 的原生协议没有对应，**明确报错并指引用户改填厂商的 OpenAI 兼容端点**
（两家都提供），而不是拼一个必然失败的配置。`GET /api/models/meta` 因此多了 `supported` 字段，
前端据此把不能用的选项标灰；「测试连接」也改成走内核真问一句（`DshAgentEngine.probe`）——
能被平台发出去，不等于内核能用同一个地址与模型名发出去。

**服务地址要归一化，不能原样写给内核。** 这是一个容易漏掉的坑：平台历来允许三种填法
（只填域名 / 填到 `/v1` / 直接填完整端点），旧的自研客户端会自己补全路径（`AbstractAiClient.openAiStyleUrl` /
`AnthropicClient` 里的那两段）。那层代码删掉之后，如果把页面上的值原样写成内核的 `baseURL`，
"只填域名"的老配置就会打到 `https://api.deepseek.com/chat/completions` 上 —— 404，
而且报错看起来像"模型不支持"。

内核用的是各家官方 SDK，补全规则与旧实现**不一样**：OpenAI 系 SDK 只在 baseURL 后面接端点名、
**自己不会补 `/v1`**；Anthropic 系 SDK 接的是 `/v1/messages`，即 baseURL 就是**根**、不该带 `/v1`。
依据是内核自己的 provider 目录 —— `openai.js` 的默认 `baseUrl` 是 `https://api.openai.com/v1`，
而 `anthropic.js` 的是 `https://api.anthropic.com`。

所以 `DshProviderOverlay.baseUrlOf` 会把用户填的值换算成内核要的那个 `baseURL`：
OpenAI 两族剥掉可能已写上的完整端点、末段不是版本号（`v1` / `v1beta` / `openai` / `compatible-mode`）
就补 `/v1`；Anthropic 剥掉 `/v1/messages` 或 `/messages` 与结尾的 `/v1`，得到根。
这个换算**对着被删掉的旧实现逐用例验过**：17 个填法（含 `http://127.0.0.1:8788/v1`、
`.../compatible-mode/v1`、`.../v1/chat/completions`、`.../v1/responses`、`.../v1/messages`、
带结尾斜杠、无协议的 `localhost:8080`）算出来的**实际请求地址与旧实现逐字一致**。

**思考级别保住了。** 内核的 `thinkingBudgets` 收 `{minimal, low, medium, high}` 四个 token 预算，
正好对上平台的 `ThinkingLevel.getBudgetTokens()`；`models[].reasoningEfforts` 的取值集合是
`off|minimal|low|medium|high|xhigh|max`。映射：OFF→`low`（能取到的最低档）、LOW→`low`、
MEDIUM→`medium`、HIGH→`high`、AUTO→不下发（用提供方默认）。

**这次删掉的**：`app.ai.engine` 开关、`app.dsh.provider` / `app.dsh.model`、`AnalysisService.agentLoop` /
`SseListenerAdapter` / 上下文瘦身与收口那一整套（约 430 行），以及 `ai/` 包下的 5 个协议客户端
（`OpenAiClient` / `OpenAiResponseClient` / `AnthropicClient` / `GeminiClient` / `OllamaClient`）+
`HttpTransport` + `AiClientFactory` + `TextToolProtocol` 等共 15 个文件。
`ai/` 只剩三个：`AiMessage`（只有角色与正文）/ `AiToolDef` / `ToolCallMarkup`。

**随之失效、并已删除的配置项**：`app.ai.history-tool-chars`
（历史与上下文管理归内核自己的 compaction），以及模型配置上的 `paramStyle` / `temperature` / `supportsTools`
（这三个已从实体、接口、页面与下拉框元数据里删掉：思考参数写法、温度、工具协议都由内核自己决定；
库里的同名旧列留着，`ddl-auto: update` 不动它，也没有代码读）。

**没变的**：只读的三层防护 —— 第三层因此变成**结构性**的（内核里根本没有别的工具，不是"白名单里没列写工具"）；
SSE 的 7 种事件；审计日志的字段顺序与永久保留口径；提问统计；代码防套取；账号 / 角色 / 项目隔离。
另外"内核进程的工作目录固定在 `./data/dsh`"这条口径依旧成立，`DshProviderOverlay` 生成的文件也落在那里，
**绝不碰被分析的仓库**。
