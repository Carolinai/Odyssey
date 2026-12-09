# 提问中途向用户反问（跨越 ACP 的 user-questions 通道）

## 结论

提问过程中允许模型**停下来问用户一句**（确认口径、二选一、补一个只有用户知道的事实），
用户在当前页面作答后，模型接着把这一轮跑完。

落地形态有两条路，本仓库选了**在内核侧自带一个回答方插件**：

| | A：把"问用户"做成第 9 个 MCP 工具 | B：用内核原生的 `ask_user_question`（**选中**） |
| --- | --- | --- |
| 交互语义 | 归平台：模型看到的只是一次普通工具返回文本 | 归内核：问题 id、选项、多选、推荐项、错误分类都是内核的正式词汇 |
| 谁在等 | 平台的 Tomcat 线程阻塞在 `tools/call` 里 | 内核的 agent loop 等一次 ACP 客户端交互 |
| 等待上限 | **60 秒硬顶**（`dsh-mcp-client` 的 `toolCallTimeoutMs` 默认 60000，且 `dsh-acp` 不把它透传进来） | 无协议级默认超时，由用户作答或取消结束 |
| 只读边界 | 不动 | 要动只读覆盖层（放开 `user-questions`、插入 `tool-ask-user`），但**能力面不增** |
| 平台侧可观测性 | 好（进审计工具轨迹） | 差（不走 MCP 端点，工具轨迹里看不到） |

选 B 是因为"决策点"这件事的语义本来就在内核里，A 只能造一个形状相似的东西；
而 A 的 60 秒硬顶与"人可能想两分钟"直接冲突。

## 为什么必须在内核侧加代码

ACP 这条通道上**原本没有任何回答方**，三件事都要说清：

1. **seam 是挂着的，回答方不在。** `user-questions` 在 `dsh-base/cordis.patch.yml` L71-72 就是启用状态；
   模型侧工具由 `@deepseek-ai/dsh-tool-ask-user` 提供（`ask_user_question`，内部调
   `ctx.userQuestions.ask({questions, agent, signal})`）。但 acp profile 只由
   `@deepseek-ai/dsh-base` + `@deepseek-ai/dsh-acp-app` 组成，后者
   （`dsh-acp-app/cordis.patch.yml`）只插了 `acp-app-startup` 与 `acp` 两行 —— **没有 `tool-ask-user`**，
   它只出现在 `@deepseek-ai/dsh-web-app` 的三个 preset 里。
2. **协议上没有 elicitation。** `@deepseek-ai/dsh-acp` 的 README 明写 elicitation、mode、plan、终端等
   "不属于此自动化界面"；其方法表里只有 `session/request_permission`（`lib/index.js` L1134）。
   所以就算工具挂上了，也没有现成通道把问题送到 Java 客户端。
3. **没有回答方时是明确失败，不是挂住。** seam 的兜底是
   `NO_PROVIDER`（"no user-questions answerer accepted the request"）。只读覆盖层里那句
   「开着只会让一轮提问挂住」写在更早的版本上，与 0.1.7-rc.2 的实际行为不符 —— 但它指向的
   "没有回答方"这个事实是对的：**不自己提供回答方，这条通道就是死的**。

于是只有两种做法：改上游 `dsh-acp`（把 seam 桥到 ACP 的 `elicitation/create`，Java 侧再实现
elicitation 客户端方法），或者**自己提供一个回答方**。选后者：

- 改 `dsh-acp` 是改**装好的第三方包**。开发态用的是机器上那份 dsh（多半就是 DSH Desktop 的），
  改它等于改别人的安装 —— 开发态直接走不通，与"两种交付形态都要能走通"（见 AGENTS.md）冲突。
- 自带回答方不动上游一个字节，且只在 `--patch` 覆盖层里加两行。

## 只读边界：为什么这次动覆盖层不算破例

AGENTS.md 的硬约束是**不给模型"改代码 / 提交 / 推送 / 下载 / 打包"的能力**，而不是"覆盖层永不可改"。
本次新增的能力面只有一项：**向人问一句**。

- `ask_user_question` 的参数是问题与选项，没有路径、没有命令、没有 URL；它不能读文件、不能执行、
  不能联网 —— 真正危险的那些工具（`tool-fs` / `tool-bash` / `tool-pwsh` / `tool-web` / 子代理 /
  工作流 / `tool-goal` / `plan-mode`）在本文件里依然全部 `disabled: true`。
- 回答方插件只做一件事：把问题转给**回环地址上的本服务**（与 MCP 端点同一套信任模型：
  只认回环 + 一次性凭据），再把用户的选择原样还回 seam。
- 因此第九节"刻意保留的"与"不要把别人放进来"的口径都不变；变的是第八节多了一个**由我们实现的回答方**。

## 实现要点

### 内核侧：`dsh/wms-ask-bridge/`

零依赖 ESM 插件，`export function apply(ctx)` 里一句
`ctx.on('user-questions/request', (request) => answer(request))` 就是全部接线。

**为什么根作用域注册就够**：seam 用 `scopeTarget(agent, agent)` 派发
（`dsh-user-questions/lib/index.js` L69），而 `scopeTarget` 的过滤器对
**没有 scope 标签的 listener 直接放行**（`dsh-scope/lib/index.js` L329-335：
`if (tag === void 0) return true;`）。所以不必挂钩 agent 生命周期、也不必按 agent 维护注册表 ——
路由信息从 `request.agent.session.id` 取即可。

**路由键**：ACP `session/new` 自己生成 `sessionId` 再交给 `AcpSession.create`
（`dsh-acp/lib/index.js` L1168-1182），此后 `record.agent.session.id` 就是它 ——
**即 ACP 回给本服务的 `sessionId` 与内核 agent 的会话号是同一个值**，
所以按会话号就能把问题路由到对应的那次提问。

**两条纪律**：日志只写 stderr（内核的 stdout 归 ACP 协议，写一行就毁掉整条 JSON-RPC 流）；
不打印问题原文（与"工具参数全文只在 DEBUG"同一口径，只记条数与会话号）。

### 插件怎么被内核找到

覆盖层里那行是**包名**，内核按两锚点解析：先 dsh 安装目录，再 profile 目录，
其中 profile 自己的 `node_modules` 优先（`dsh-app-boot/lib/index.js` L486-490）。
profile 目录是 `$DSH_HOME/profiles/<profile>`（同文件 L533-536），而 `app.dsh.home`
在本仓库被钉在 `./data/dsh/home` —— 那是我们自己的目录。

所以由 `DshAcpClient.materializeAskBridge` 在 **fork 内核之前**，把覆盖层旁边的
`dsh/wms-ask-bridge/` 按内容同步到 `$DSH_HOME/profiles/<profile>/node_modules/wms-ask-bridge/`。
三个刻意的选择：按内容比对不无脑覆盖；放真实目录不放符号链接（内核启动会清 profile 下指向
`.dsh-module-fallback` 的链接）；`app.dsh.home` 留空时明确报错而不是猜（留空会退回开发者个人的 `~/.dsh`）。

### 两份来源：覆盖层旁边那份优先，jar 里那份兜底

源码与覆盖层同目录，于是"谁带着这份覆盖层，谁就带着回答方"。但**这句只在交付完整时成立**：
覆盖层旁边的目录一旦缺了（踩过的是 `dsh/` 目录只补进了补丁文件 —— 服务能起、能登录、能拉代码，
第一次提问却因为插件解析不到而"内核起不来"），代价与"少一个反问能力"完全不成比例。
所以 `mvn package` 现在**把这个插件目录再从同一个源目录复制进 jar 一份**
（`BOOT-INF/classes/dsh/wms-ask-bridge/`，见 pom.xml 的 `copy-ask-bridge-into-classes`），
`materializeAskBridge` 的取源顺序是：

1. 覆盖层旁边的 `dsh/wms-ask-bridge/`（整目录同步，现场改一版插件不用重新打包）；
2. jar 内那份（按 `DshAcpClient.ASK_BRIDGE_FILES` 逐个取 —— Spring Boot fat jar 里 `jar:` 是它自己的
   URL handler，`getJarFile()` 返回的不是 `java.util.jar.JarFile`，按标准 API 枚举条目会踩空）。

两处都是仓库里同一个目录的副本，**不存在"两份要同步"**；往 `dsh/wms-ask-bridge/` 里加文件时，
清单与 pom 的复制执行要一起看（覆盖层旁边那份还在时，`warnIfBackupCopyOutdated` 会点一句 WARN）。

只读覆盖层**不跟着进 jar**：它是安全层，缺了必须当场失败（"内核带着全套写工具跑起来"严重得多），
所以 `dsh/dsh-readonly.patch.yml` 仍然只在磁盘上、仍然找不到就拒绝分析。

### 依赖从哪来

`@deepseek-ai/dsh-tool-ask-user` 是 `@deepseek-ai/dsh` 自己的 **runtime dependency**
（`dsh/package.json` L72，位于 `dependencies` 段内），所以便携交付那条
`npm install @deepseek-ai/dsh --omit=dev`（见 `scripts/make-portable-harness.ps1`）会把它带上。
两条交付形态都不必额外装包。

## 当前状态

**已落地，链路完整**：模型调 `ask_user_question` → 内核 seam 派发到桥插件 → 插件 POST 到本服务的
`/kernel/ask`（回环 + 进程令牌）→ 平台按会话号找到这次提问、推 SSE 第 8 个事件 `question` 并回
`202 Accepted` → 插件每 2 秒带着同一份请求再取一次 → 页面出现追问卡片 → 用户作答
`POST /api/ask/answer` → 平台把答案交给下一次取件 → 插件还给 seam →
模型拿到一次普通的工具结果，接着往下查。

**平台这一侧不阻塞等人**，这是刻意的：等的应该是内核那次工具调用（它本来就设计成"暂停等人回答"）。
若平台用一个长响应挂着，会同时撞上两件事：一个 Tomcat 线程为人"去吃个饭"停几十分钟，
以及 Node `fetch` 默认 **300 秒**的响应超时 —— 用户真答了，模型拿到的却是一次工具报错。
轮询把这两个问题一起消掉：每次调用只花几十微秒，而"人能想多久"只受这次提问自己的兜底时长约束。

几个落点：

| 环节 | 落在哪 |
| --- | --- |
| 内核侧回答方 | `dsh/wms-ask-bridge/`（起内核前由 `DshAcpClient.materializeAskBridge` 落到 profile 的 `node_modules`；缺了就用 jar 内那份兜底副本） |
| 内核 → 平台 | `POST /kernel/ask`（`KernelAskController`；回环 + 请求头 `X-Wms-Ask-Token`，令牌按内核进程生成） |
| 会话号 → 提问 | `DshAskRegistry.bindSession`（建会话时绑，收尾时解） |
| 挂起与收口 | `DshAskContext.fetchAnswer`（复用 `admission()`：停止 / 到点 / 漂移 / 页面断开同一套判断） |
| 平台 → 页面 | SSE 事件 `question`（载荷里的 `id` 是取件号，`selected` 里放的是**选项标签**） |
| 页面 → 平台 | `POST /api/ask/answer`（登录态 + 取件号 + "是不是本人那次提问"） |

**没有新增配置项**：等待时长不是新旋钮，它的上限就是那次提问自己的兜底时长
（`app.ai.safety-timeout-seconds` + 续查叠加）；插件那边的 `WMS_ASK_TIMEOUT_MS` 由
`DshAcpClient` 按"平台可能出现的最大预算"顶上去，只兜"平台真挂了"。

## 待验证（只能跑起来才知道）

1. **插件名能否从 profile 的 `node_modules` 解析出来。** 自证方式：
   `node <dsh>/lib/bin.js --profile acp --patch dsh/dsh-readonly.patch.yml --dump-config`
   —— 组合树里应当出现 `tool-ask-user` 与 `wms-ask-bridge` 两行，且插件加载时会往 stderr 打一行"已挂载"。
   万一解析不到，退路是把插件放到 `$DSH_HOME/profiles/node_modules/wms-ask-bridge/`（profile 的**拦截层**，
   `dsh-app-boot` L1237-1238），只需改 `materializeAskBridge` 的目标路径。
2. **模型会不会主动调 `ask_user_question`。** 现在平台提示词里已经写了第 8 条工作方法（"只有用户能回答的
   关键信息就问他一句"），但这条到底够不够、会不会被滥用，要看真实提问的表现 —— 这也是
   `PromptFactory` 里那段话将来最可能要微调的地方。
3. **便携组装的末尾自检会不会被这行插件影响。** `scripts/make-portable-harness.ps1` 用包内 node + 包内 dsh
   配一个**空的 `DSH_HOME`** 跑 `--dump-config`，而 `wms-ask-bridge` 那一行要靠运行时落盘才能解析。
   按 `dump-config` 模块自己的说明它"只读各层、不组合"（不 import 插件），所以预期不受影响；
   若下次组装时这条自检真的失败，退路是把那行改成**由 Java 派生的补丁**（与 `wms-providers.patch.yml` 同一手法：
   插件就位了才写出这一行，没就位就不写），代价是"内核起不来"变成"回答方缺席"（后者只在日志里可见）。

## 代价与已知损失

- **平台侧看不到模型问了什么、用户答了什么**：请求不走 MCP 端点，而 `DshAgentEngine.Rendering`
  刻意忽略内核推的 `tool_call`（防工具结果原文外泄）。若将来"审计要留这次问答"成为硬需求，
  要在桥插件转发的回环端点上顺手记一行（那里本来就有会话号与提问上下文）。
- **仓库里多了一个 JS 交付物**（`dsh/wms-ask-bridge/`），且它随覆盖层一起交付，
  部署时 `dsh/` 目录必须完整（这一条本来就已经成立：覆盖层本身就是该目录里的文件）。
  jar 里另有一份兜底副本，所以"只拷 jar"或"`dsh/` 只补了一半"不再让内核起不来；
  代价是同一个插件在一台机器上可能有两个可能的来源（覆盖层旁边那份优先，日志里会写清用了哪份）。
- **与上游版本的耦合**：插件按 0.1.7-rc.2 的事件名、scope 语义与 profile 组装方式写成。
  上游若把 elicitation 接进 `dsh-acp`，本方案可以平滑迁回协议原生形态 ——
  对用户可见的那一层（追问卡片 + 答案回填）不用重做。
