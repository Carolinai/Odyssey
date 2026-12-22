# AGENTS.md

写给在本仓库工作的 AI agent。项目是什么、有什么功能，看 `README.md`，这里只放工作方式上的约定。

## 运行：源码直接跑，不做编译打包

- 启动用 `start.bat`（Windows）或 `start.sh`（Linux / macOS），脚本内部是 `mvn spring-boot:run`，从源码直接起服务，访问 <http://localhost:8088>。
- 改 README、启动脚本这类文档和脚本，直接改文件就好；同样不需要为了验证去编译打包。
- 改完代码直接交付：**不要执行 `mvn compile`**，也不要为了验证去启动服务 —— 编译与启动验证由使用者跑 `start.bat` 自己完成。
- 改完 Java 代码重启一次启动脚本即生效，不需要额外的构建动作。
- 运行期状态全在 `./data/`（H2 库、镜像仓库、用户工作副本），删掉它等于恢复出厂设置；不要把它写进任何交付物。

## 日志：出问题时的第一现场

- **级别口径**：INFO = 正常但值得留痕（受理 / 收尾 / 状态变化 / 耗时），WARN = 被拒绝或预期内的失败
  （权限不够、配额满、页面断开、内核没起来），ERROR = 需要人看的（带堆栈，如"分析失败"）。
  别把正常流程打成 WARN —— 真出事时没人会去看一个满屏 WARN 的日志。
  **"同一个原因反复失败"要降噪**：`git grep` 不可用时（部署机上没装 Git）`ToolService.logGitGrepFallback`
  只在**第一次**记 WARN、之后同样的回退记 DEBUG（成功一次后标志复位）—— 实测一天 897 条一模一样的 WARN。
  降噪而已：**别把回退本身删掉**（没 Git 也得能检索），也别打回"每条一次 WARN"。
- **askId 是排查的索引**：`AskController.ask()` 生成 `AskId.next()` 放进 MDC，日志格式里那格
  `%X{askId:-}` 就是它。分析线程、看门线程 `dsh-watch`、MCP 工具线程（Tomcat）、内核 stdout 读取线程
  都各自 `AskId.bind(...)` 一次 —— **线程是池化的，bind 必须配一个 finally 里的 `clear()`**，
  否则下一次提问的日志会顶着上一个 id。排查顺序：先找 `受理提问：账号 …` 那行拿到 id，再用 id 过滤。
- **日志同时落盘** `./data/logs/wms-analyzer.log`（单文件 50MB、留 14 天、封顶 1GB），与控制台同一套 pattern。
  `logging` 那段只影响日志，删掉不影响任何功能。
- **日志编码固定 UTF-8**（`logging.charset.console/file`），**别去掉这两行**：Boot 的 logback 默认取
  `${file.encoding}`，而 JDK 8 在中文 Windows 上它是 GBK —— 中文日志会写成 GBK 字节，在 chcp 65001 的窗口、
  DSH 面板、编辑器里全是乱码（`δ���� certs/ Ŀ¼` 就是"未启用 certs/ 目录"）。审计文件与上传附件不吃这一项。
- **加日志不许打印这些东西**：口令与散列、APIKey（**明文或掩码都不要**）、上传的代码/日志原文、
  工具返回值原文、模型回复正文。需要"看见内容"就记字符数或摘要 —— 口径与 `DshAskContext` 一致。
- **加日志不许改行为**：状态码、响应体、审计行的字段顺序（`AuditService.recordAsk` 那 15 个制表符字段
  —— 现在多了第 16 个「本次用过的日志附件 id」，**只能加在最后**，前 15 个一个都不许动）、
  SSE 那 7 个事件名都不动。日志只是旁路的一行，不是顺手重构的理由。
- 排查时的关键行：`受理提问` / `开始分析` / `工具调用：…` / `内核轮次结束` /
  `一次提问结束：结果=…、备注：…`；内核侧 `内核启动上下文`、`内核握手失败`、`内核进程意外退出`、
  `[内核stderr]`。内核 stdout 每一行、工具参数全文、心跳细节默认只在 DEBUG（开关在 `application.yml`）。
- **断连类问题（`页面连接已关闭，分析中止`）现在有两条对得上的证据**：服务端那行
  `SSE 连接已断开…` / `SSE 心跳写失败…` 带来源 IP:端口、连接存活秒数、`已推送 N 条事件（最后一条 M 秒前）`；
  页面另外用 `sendBeacon` 往 `POST /api/ask/disconnect` 上报一行 `页面自报连接中断：原因=…、页面可见性=…`
  （`pagehide` / `hidden` / `eof` / `fetch-error` / `abort`）。**这个端点只记日志**：不上库、不碰收尾、
  字段按白名单取、解析失败也返回 ok —— 它是排查旁路，别让它变成写入口或状态来源。
  失败 / 中止的那一问还会落进会话（`AnalysisService.persistFailure`：用户消息 + `（本次没有结论：…）`），
  所以会话里也看得到"问过但没结论"，不再只靠审计备注。页面断了之后**不是立刻中止**：还会留
  `app.ai.disconnect-grace-seconds` 秒（默认 60）把这一轮跑完，跑完的那次备注是
  `页面已断开，宽限期内跑完（答案已落库）`—— 同一个 askId 下这两种结局都要认得出来。
  **断开之后页面会自己回来续看**：每次提问的每条事件都带递增序号（`seq`）并在服务端留一份环形缓冲，
  页面断了就改走短连接轮询 `GET /api/ask/events?askId=…&since=…`（askId 由 `POST /api/ask` 的响应头
  `X-Ask-Id` 给出；端点只认**本人这一次提问**，只往回交已推过的事件 —— 不碰模型、不推进状态、不上库）。
  服务端那行 `页面回来续看了（…）` 和断连那两行对得上，就是"这次提问被救回来了"的证据。
  **刷新页面也一样接得回来**：页面拿到 `X-Ask-Id` 那一刻把它（连同会话 key、用户气泡文案前 3000 字）
  写进 sessionStorage（`wms.liveAsk`，只在同一个标签页内有效、关掉就没了），启动时先探一次
  "这一轮还在跑吗"——还在跑就把会话打开、气泡挂回来接着收（等作答的反问卡片也会重新画出来），
  已经结束就丢掉存档（结论本来就在会话里）。**服务端没有为它新增任何状态**，用的还是续看那套接口。
  **续看会刷新租约**（30 秒）：有人在看（连接还在，或最近来续看过）就不按"页面断了"中止 ——
  这与"连接还在就不中止"是同一个口径，不是新语义；没人看才走宽限期。
  读日志时记住：**心跳写成功不等于页面还活着**（对端消失后连接会先处于半开状态，服务端还在往黑洞里写，
  实测 53 秒后才发现），判断页面在不在只能靠"最后一次写失败 + 页面自报"两头对。
- 一次提问失败时，**审计里的工具次数与轨迹是空的**（那两个字段只在成功路径上赋值），
  所以工具轨迹只能靠 `DshAskContext` 每调用一行的 INFO 与 `DshAgentEngine` 的
  `本轮分析异常结束：…（连接状态：…）` —— 改这两处之前先想清楚"下次靠什么定位"。

## 打包：给部署用，由使用者执行

- `mvn -DskipTests package` 产出 `target/wms-analyzer.jar`（Spring Boot 可执行 jar）+ `start-jar.bat` / `start-jar.sh` + `certs`，
  一起拷到服务器即可运行（脚本会 `cd` 到自己所在目录，`data/` 落在旁边）。这是**部署产物**，不是开发流程的一环。
- 启动脚本的源文件在 `../../../../scripts`、证书在 `certs/`，由 Maven 在 `prepare-package` 阶段复制到 `target/`：**要改就改源目录下的文件**。
- **`../../../../scripts` 里还有老库修列宽的一键脚本** `fix-ask-record-width.bat` / `.ps1`（老部署升级后
  `t_ask_record` 两列太窄、写长提问报 `Value too long` 时，让使用者拷到服务目录双击 `.bat`；它自己备份 mv.db、
  两条 `ALTER`、回读确认，最后提示去「提问统计」点一次「从审计日志导入」）。形态照 `make-portable-harness` 那套：
  **`.bat` 必须纯 ASCII，中文提示全在 UTF-8 带 BOM 的 `.ps1` 里**，改完照例复查那 3 个字节。
  它借胖包的 `PropertiesLauncher` 跑 `org.h2.tools.Shell`（部署机可能只有 JRE），
  判成败要"退出码 + 输出文本"一起看 —— **H2 Shell 的退出码永远是 0**。几条易错点都在脚本头注释里，改之前先读它。
- 打包同样由使用者执行，agent 不主动打包、不把 `../../../../target` 里的产物当交付物（`target/` 已在 `.gitignore` 里）。

## 内网环境

- `gitlab.mingdutech` 用的是**自签且已过期**的证书，浏览器靠"继续访问"放行，JVM 默认不认。它的副本在 `certs/gitlab-mingdutech.crt`。
- **默认走手动导入**：把证书 `keytool -importcert` 进服务所用 JDK 的信任库，再重启服务 —— 步骤在 `README.md` 的常见问题里（这是当前采用的方案）。
- 另有可选机制 `ExtraCaTrustInitializer`：`app.security.trust-extra-ca: true` 时启动会把 `app.security.extra-ca-dir`（默认 `certs`）里的证书**追加**进信任链（**当前默认关闭**）。
  它只做加法：不替换 JDK 默认信任库、不关闭证书校验、只认该目录里的显式文件 —— 改动时别破坏这三条边界（见类注释）。

## 账号与权限

- 账号体系：**用户名 + 密码**登录。`app.security.admins` 名单里的账号是「开门账号」，口令取 `app.security.admin-password`（默认 `syd123456`），
  并自动授予系统管理员角色，**不强制首次改密**；由管理员在界面上新建的用户，初始密码是 `app.security.initial-password`（默认 `123456`），
  首次登录必须改掉，之后可自助修改，**没有密码有效期**。库里只存 PBKDF2 散列，管理员也只能「重置」不能查看。
- 六个内置角色（`Role` 常量）：系统管理员 `SYSTEM_ADMIN` / 项目经理 `PROJECT_MANAGER` / 交付顾问 `DELIVERY_CONSULTANT` /
  测试 `TESTER` / 产品经理 `PRODUCT_MANAGER` / 售后 `AFTER_SALES`，可自建角色但自定义角色无额外权限。
  **后三个与交付顾问同权限，区别是"负责全部项目"：它们能进入全部启用项目，不依赖 `t_user_project` 的逐条绑定。**
  这条口径只在一处判定 —— `AccountService.seesAllProjects`，并由 `projectsOf` / `canEnter` 两处落地
  （`SessionSupport.requireProject` 也走 `canEnter`）。**加角色或改可见范围时别在别处另起一套判断**（见 `docs/adr/0005-role-based-project-visibility.md`）。
  权限只看角色 code，落地在 `AccountService.isSystemAdmin / isProjectManager / canManageProjectBranches` 与 `SessionSupport.requireSystemAdmin / requireBranchManager` —— **这两个 require 都返回通过校验的账号**，写"是谁做的"日志时直接接住它，别再 `require(request)` 查第二遍。
- 业务项目（`BizProject`）与仓库（`GitProject`）是两层：仓库注册表放 GitLab 地址与凭据（仅系统管理员），
  「项目 ↔ 仓库 ↔ 允许分支」的绑定在 `ProjectRepo` 里，只有系统管理员或**本项目的项目经理**能改。
  用户进入项目后在智能问答顶部下拉里切分支，候选只能来自本项目绑定的分支。
- **项目成员**（谁能进这个项目）同样由系统管理员或**本项目的项目经理**维护，入口是「项目与分支」页每个项目那一行的
  「成员管理」（那一页是一张表，**一个项目占它自己的几行**：项目 / 成员那两格用 `rowspan` 跨着，
  项目级的按钮在「项目」格里，仓库绑定一行一个、「操作」列只放这一行那个仓库上的动作）：`GET/POST /api/projects/{id}/members`、`POST /api/projects/{id}/users`（加入）、`DELETE /api/projects/{id}/users/{userId}`（移出）。
  接口一次只加/减一个项目上的一个人（`AccountService.setMembership`，不是整表覆盖），所以项目经理改不了别人在其他项目的绑定；
  附加约束集中在 `ProjectMemberPolicy`：**改不了系统管理员账号的绑定**、**不能把自己移出项目**、已停用账号不加入。
  `用户与角色`页的 `POST /api/admin/users/{id}/projects` 仍是仅系统管理员的"整表替换"入口，两者别混用。
- 页签可见性：`智能问答` / `项目与分支` / `项目空间` 所有人可见；`用户与角色`、`仓库注册`、`模型配置`、`代码防套取`、`空间与清理`、`操作审计`、`提问统计` 只有系统管理员可见
  （服务端 `/api/admin/**` 与各处 `requireSystemAdmin` 才是真正的闸门，前端隐藏只是体验）。
- **关系表不能写「先按 user 全删、再全插」**：`t_user_role`、`t_user_project` 上都有 `(userId, xxxId)` 唯一约束，主键又是
  `GenerationType.IDENTITY`（`save` 必须立刻发 INSERT 取自增 id），而同一个事务里 `delete` / `deleteByUserId` 只是把 DELETE 排队、
  flush 时才落库 —— 于是 INSERT 会跑在 DELETE 前面，**保留下来的**角色/项目当场撞唯一索引
  （`UK_USER_ROLE_INDEX_3 … [23505-214]`，症状是"新建用户能存、编辑已有用户一保存就 500"）。
  `AccountService.setRoles / setProjects / setMembership` 一律按差集来：只删多出来的、只插缺少的，删完 `flush()` 一次。
- 空间是**项目共享**的：一个项目一份 `data/workspaces/{spaceKey}/{repoKey}`。同一项目可以多人同时提问（提问只读、不持锁：提问走 `WorkspaceService.prepareForAsk`，分支不对就报错让用户自己切）。
  但**改写工作副本**的动作（切分支 / 拉取代码 / 删空间 / 删项目 / 解绑仓库）要独占并给提问让路：有人在提问时它们直接拒绝、清理跳过。
  **例外是提问前的一次对齐**：本轮开始前若本项目没有别的提问在读、且立刻拿得到写锁，会先 `fetch + reset` 到镜像里的远端最新（拿不到就跳过、沿用现有副本，见 `docs/adr/0018-align-workspace-before-ask.md`）。所以「提问永不改写工作副本」这句不再成立，别按老口径改回去。
  提问侧每轮开始前用 `WorkspaceService.liveBranch` 校验工作副本有没有被切走，被切走就中止本次分析。
  改这条语义之前先读 `docs/adr/0003-concurrent-readonly-asks.md` 与 `docs/adr/0018-align-workspace-before-ask.md`。
- **代码新鲜度是一个只读旁路**：`GET /api/workspace/freshness` 只读 mirror 的 `refs/heads/<branch>` 与工作副本 HEAD（无锁、无网络、不遍历文件），页面上的同步按钮状态点 / 分支弹层 / 输入框告示都取它；多仓库取最坏值（`stale > missing > unknown > latest`）。别把它改成扫描工作副本或调远端 —— 它会在进入项目、切分支、每次提问结束后各被调一次。
- **工作副本可能只剩一个"空壳 `.git`"**：删注册行与删目录是两步，而 Windows 上 `.git` 里的对象文件常带只读属性、
  `Files.walk` 没关的流还会占着目录句柄 —— 于是行没了、目录没删掉，只留下一个没有对象库的 `.git`。这种副本要按"需重建"处理：
  只看 `.git` 存不存在，就会把它当成"已经克隆好了"，于是**提问**报「共享代码副本暂时读不出分支」、
  **「拉取代码」**直接 `RepositoryNotFoundException: repository not found` —— 两条恢复路径一起断，
  现场只能手工删掉那个目录等它重克隆（2026-11-03/04 康弘 `project_bd741` 实测）。判据集中在
  `GitService.isUsableWorkspace`（`.git` 打得开才算能用：`RepositoryNotFoundException` = 按损坏重建，
  其它异常不当成损坏），`deleteQuietly` 删失败要先 `setWritable(true)` 再删一次并把流关掉，
  `currentBranch` 读不出分支时补一行 DEBUG（`null` 是调用方的正常输入，但"为什么读不出"只有那里看得见）。

## 审计与统计（别踩的两条）

- **审计日志永久保留，不要给它加自动清理**：`data/audit/yyyy-MM-dd.log` 一天一个文件、一行一条、制表符分隔，
  既是「借提问套代码」的追责底账，也是提问量统计的历史来源（`AskStatsService.importFromAudit` 从它补数据）。
  改行结构（字段顺序/新增字段）要同步 `AuditService.recordAsk` 与 `AskStatsService.toEntity`，并让 `parse()` 能容忍老行。
- 每次提问另外往 `t_ask_record` 落一行结构化记录（`AskStatsService.record`，报表用它做 SQL 聚合）。
  这个写入**绝不能抛异常**：统计只是报表，写失败只记日志 —— 审计文件那边还有完整记录可以补回来。
- **「操作审计」页是偏移分页、故意没有总数**（`AuditService.page` / `GET /api/admin/audit?page&size`）：
  审计文件永久保留、没有索引，"一共多少条"要把全部文件扫一遍，代价与收益不成比例，所以只回
  `hasPrev / hasNext`；翻得太深（或筛选太稀疏）时回 `truncated=true`，页面提示"更早的记录没扫到，请用筛选缩小范围"。
  **别为了"显示总页数 / 总条数"改成全量统计**，那正好是这条口径要避免的事。
- **审计里能下载当次提问用过的日志**，这是"永久保留"的**两半**，缺一半就变成一堆点不动的按钮：
  ① `AuditService.recordAsk` 第 16 个字段记下附件 id（逗号分隔，`AttachmentService.auditIds`）；
  ② 提问一开始就 `AttachmentService.pin(...)` 把这一轮的附件钉进 `t_attachment.pinned`，
  此后 `CleanupJob` / 删会话 / 删项目 / 单独删附件**全部绕开它**，`GET /api/admin/audit/attachments/{id}`
  才对它开放（三重条件见 `AttachmentService.auditDownloadPath`：被钉住、路径在 `data/attachments/` 里、文件在）。
  **别只加字段不加钉住，也别"顺手"把 pinned 的行清掉** —— 这条例外是产品明确选的：
  这部分日志会一直占磁盘，与"空间不会无限增长"相反。管理员每下载一次都会往审计里补一行
  （类型 `attachment`，`AuditService.recordAttachmentFetch`；只记文件名与 id，不记正文）。
  取舍与被否掉的方案见 `docs/adr/0008-audit-log-download.md`。
- **提问与回答的原文另存一份永久快照**（`t_ask_record.question` / `answer_snapshot`），
  与审计账同寿 —— 这是「审计里能下载问答」的那一半。**别再想"回 `t_chat_message` 现取"**：
  会话消息会被 `CleanupJob.purgeSessions` 按 `app.attachment.ttl-days`（默认 7 天）删掉，
  而"事后追责、复盘"恰恰发生在 7 天之后。写快照的地方是 `AnalysisService.run` 收尾
  （题面取发起时那段字、答面取真正落库的那一份 `ChatMessage.answer`，作废的那次不取），
  只在**真出了回答**时才写 —— 失败 / 中止 / 空中止（用户叫停、还没写出结论）的提问没有答面，
  页面不给下载入口、接口回 404。
  **答面快照要保留原始换行**（`AskStatsService` 用 `clip`、别用会把 `\n` 压成空格的 `trim`）：审计里的文本下载与 Excel 都靠它排版；只有题面 / 备注才压成单行。
  `MAX_QUESTION` 与实体列宽必须一起改：`ddl-auto: update` 只加列、**不会把已有库上那一列改宽**，
  改了常量不改列宽，老库上写长问题会直接 "Value too long"。取舍见 `docs/adr/0012-ask-transcript-snapshot.md`。
- **回答与过程分两段落库**（`t_chat_message.answer` / `content`）：`answer` 是第一个 Markdown 标题起的
  干净回答，`content` 是全文（过程 + 回答）。页面首屏只铺 `answer`，"我先查了…"折在
  `details.narrative-box` 里；`content` 仍然保留，老数据没有 `answer` 时前后两处都退回整段 `content`。
  **别把 `answer` 当成"再裁一刀的 content"**：它由 `AnswerSplit` 在代码额度过滤之后切出来，
  没有标题时就是全文；`emptyOutput`（模型一个字都没写）时是空串，兜底文案不算回答。
  审计快照、导出、下一轮历史都取 `answer` —— 过程叙述不该混进"问答"也不该挤占上下文。
  SSE 的 `done` 事件只新增 `answerChars` / `cancelled` 两个载荷字段，事件名与原有字段不变。
  取舍见 `docs/adr/0019-answer-vs-narrative.md`；空中止见 `docs/adr/0020-empty-abort-not-answer.md`。
- **回答下面有两个导出（Markdown / PNG 长图），两个入口在审计详情里也有；图始终是浏览器画的，
  服务端没有第二个正文出口**：每个完成且有干净回答（`ChatMessage.answer`）的回答下面都有「导出 Markdown」与「导出图片」，
  问题取它前面最近的一条用户消息；它们只覆盖当前仍存在的会话消息，**不经服务端、不写审计**
  （`txMarkdown` / `txSaveMarkdown` 拼文本，`txSheet` + `txExportPng` 画图）。
  **审计页走另一条素材线**：那边只有服务端永久快照（`t_ask_record`），所以详情里的「导出 Markdown」(.md)
  与「导出图片」都取 `GET /api/admin/audit/transcripts/{id}`，用 `?format=md` / `json`
  （`json` 只把题面答面原文交回页面画图，**不落文件**）。**页面上的「下载问答」(.txt) 已经删掉**（用户点名只要
  Markdown 与图片），服务端 `format=txt` 照旧支持 —— 只是没有入口；三种取法权限、id 口径、
  留痕（类型 `transcript`）一字不差 —— **多一个 format 不等于多一个出口**，别再给它加路径 / 文件名参数、
  也别为它新增接口、文件或缓存。这两颗按钮在页面上带颜色（`.btn.tint-md` 走主色浅底、`.btn.tint-img` 走琥珀浅底，
  见 `styles.css`）：一眼分得清哪个出文本、哪个出图，**别把实心主色铺上去**（主色只留给主操作）。
  实现散在 `app.js` 的 `tx*` / `buildAnswerExportRow` / `auditExportImage`
  与 `styles.css` 的 `.tx-sheet` 段，几条踩过的：
  ① 导出的 SVG 文档里**没有 `html` 元素**，`:root` 与 `html[data-theme=…]` 都匹配不到，所以主题令牌要用
  `getComputedStyle` 算出来钉在 `.tx-sheet` 上（`txTokens`）；② 样式表从 `document.styleSheets` 的
  `cssRules` 抄（同源才读得到）；③ PNG 必须先铺满 `--panel`，否则透明底贴到浅色文档里等于没字；
  ④ **一次只出一张图**：普通内容 2 倍输出，超高内容逐级降倍率；单边超过 32767 px、总面积超过
  6400 万像素或版面窄于 600 CSS px 就明确失败，**绝不切页成多张，也不输出不可读的图**；
  ⑤ 导出的 `.md` **带 BOM**（`'\ufeff'`）—— 记事本与 Office 靠它认 UTF-8，去掉中文就成乱码；
  正文原样交出，别包代码块、别转义（回答本身就是 Markdown）。
  取舍见 `docs/adr/0017-answer-image-export.md`（审计页那段历史见同文件末尾的修订说明）。

## 提问解决标注（别踩的几条）

「这一次提问解决了没有」是回答下面那排按钮（已解决 / 未解决 / 不算问题），**挂在"这一次提问"上** ——
不按会话归组、不跨提问合并（"几个问题凑成一个已解决"那种问题台账被明确否掉过，别再绕回来）。
值写在 `t_ask_record`（`markStatus` / `markedByName` / `markedAt`，锚点是 `answerMessageId`），
写口只有 `POST /api/asks/{messageId}/mark`（`AskMarkController` → `AskMarkService.mark`），页面上按回答消息 id 找回来。

- **汇总卡片分两排，别合并**：上面六张是"这次提问跑得怎么样"（提问数 / 人数 / 项目数 / 成功失败 /
  平均耗时 / 工具调用），下面四张（`#stats-mark-cards`）是"事解决了没有"（已解决 / 未解决 / 不算问题 /
  解决率），列序与两张分组表的「解决情况 → 解决率」对齐。两条都踩过：`.stat-card .v` 是
  `white-space: nowrap` + 省略号、卡片只有 ~180px 宽，把三档塞进「解决率」那张卡的括号里会被截成半截
  （页面上就只剩一个解决率）；把这四张并进上面那一排，flex 又会从中间折断、最后一张拉成一整行宽。
  值本身放不下的（如成功率）走 `.stat-card .sub` 副行，别往 `.v` 里堆长文本。
- **「操作审计」页也有「解决情况」这一列 + 一个筛选，值不在审计文件里**：审计文件只记「这次提问发生了」，
  标注是人事后改的、只落在 `t_ask_record` —— 所以读侧把窗口内**被人标过**的行（`AskRecordRepository.marked`）
  按判重键摊到审计行上（键只有一处：`AskStatsService.dedupeKey`，历史导入判重用的也是它），
  没人标过的仍按默认值算（`AskMarkService.effectiveCode`），页面把按默认算出来的那几个标一个「默认」。
  **失败且没人标过的提问这一栏是空的**（没有默认档，见下一条），所以筛「未解决」筛出来的是
  "确实有人标过未解决"的那些。**只取"标过的"那一半是有意的**：
  默认值看审计行自己的 `status` 就推得出来，把窗口内全部提问都拉进内存才是随体量涨的那一半。
- **筛「解决情况」必须在扫描时套上，不能收满一页再过滤**（`AuditService.RowFilter` → `AskMarkService.filterBy`
  → `AuditService.collect`）：审计页是偏移分页，"跳过的条数"数的是匹配的记录，先收满一页再筛会让页码与
  `hasNext` 全错位 —— 用户名 / 日期那两个筛选本来就是在扫描时做的（`matches`），沿用同一条口径。
  筛选值认不出（不是三档之一）要**明确 400**（`AuditController` 里 `AskMark.parse` 校验），别静默变成
  "什么都不匹配"（那会被读成"这段时间没有记录"）。对不上的三类行一律退回默认值：收尾刚好跨分钟、
  统计表上线前的老提问、统计写入失败那几次。
- **默认值是两处孪生表达式，必须同步改**：`AskMark.defaultCode(ok)`（Java）与
  `AskRecordRepository.EFFECTIVE_MARK`（JPQL）。口径是"没人标过时：**这次提问有结论算已解决；
  失败（没结论）没有默认档**（null）"—— 所以没有"未标注"这一档、也不需要覆盖率，
  但**失败的那些既不进「未解决」、也不进解决率的分母**（跑挂了不等于问题没解决：
  那会把未解决数灌水、解决率压低）。失败量在汇总的「成功 / 失败」那一栏看，别为它再加第四档。
  改一边不改另一边，页面上的默认值就会和报表对不上。依据见 `docs/adr/0013-failed-ask-out-of-resolution-rate.md`。
  **注意"有结论"就是统计行上的 `ok`**：用户手动停止时**已经写出了干净回答**、卡死兜底到点也写出了回答，
  才算 `ok = true`；**空中止（叫停时 `answer` 还是空）和真失败（工作副本被切走、模型报错、没落库）
  一样没有默认档**（ADR 0020）。别把"中止"一律当成失败，也别把它一律当成成功。
- **标注写入必须当场报错**（`AskMarkService.mark`）：它是用户按的按钮，静默丢掉会让整张解决率报表失真。
  这与"统计写入绝不失败"（`AskStatsService.record` 只记日志）正好相反，分界在"这是谁的动作"。
- **「继续问」不是第四档标注**：它只是"标成未解决 + 把追问开头预填进输入框"的快捷方式，
  写库仍然走 `POST /api/asks/{messageId}/mark`，只预填、**不自动发送**（`app.js` 的 `followUpAsk`）。
  同一人 1 小时内重问只在 `AskStatsService.noteReAsk` 记一行日志，**不自动改历史标注**（ADR 0021）。
- **默认值不写审计行**：一次提问一条默认值是推导出来的，不是谁做的动作；审计只记人的动作（类型 `ask_mark`），
  否则每次提问都要多一行噪声。`ask_mark` 与 `setting` / `attachment` 一样是"非提问"类型，
  `AskStatsService.importFromAudit` 只认 `ask` 行，别让它被当成一次提问。
- **标注只归提问人**（`AskMarkController.requireOwnAnswer`：消息所在会话必须是当前账号的）——
  这与"项目成员"那套无关，别放宽成"项目经理也能改"。
- **`answerMessageId` 为空 = 只能看不能标**：从审计文件导入的历史提问没有对应的会话消息，
  报表里按默认值算，但页面上不会挂按钮。
- **空中止不挂标注按钮**（`ChatMessage.cancelled = true`，前端 `setSummary` / `appendAssistantMessage`
  都按它跳过）：它没有可评价的回答，连"已解决 / 未解决"都不该出现。
- **刚问完那一轮有个毫秒级窗口**：统计行写在 `sse.complete()` 之后（见 `AnalysisService.run` 的收尾），
  所以 `done` 事件与统计行落库之间点标注会拿到"这次提问还没有统计记录，刷新会话后再试" ——
  这是刻意的（不去猜一个默认值糊弄），别改成"找不到就现造一行"。

## 界面：两个「整屏不滚」的表页

- **「操作审计」「项目与分支」是"整屏不滚、表格自己滚"**：`index.html` 里那两个 section 带 `fill` 类，
  `styles.css` 的 `main > section.fill` 把「section → panel → panel-body → `.table-scroll`」串成一条 flex 链，
  高度整块撑满一屏（`main` 的高度是确定的，所以链上不写死像素），筛选条 / 说明 / 分页条按内容占高，
  剩下的全给表格块 —— 于是翻多少行页面都不动，只有表格块内部滚，表头 sticky 停在块顶。
  **别把 `fill` 去掉，也别在中间插一层没写 `min-height: 0` 的容器**：那样表格块分不到高度，
  整页又开始跟着行数上下滚。`.table-scroll` 的 `min-height: 140px` 是给矮窗口兜底的
  （放不下时退化成整页滚，而不是把表格压成一条缝或裁掉内容）。
- **表格自己也按块高铺满**（`main > section.fill .table-scroll > table.grid { height: 100% }`）：
  行少时多出来的高度摊到数据行上，表格正好占满这一屏，不会出现"表只占上半屏、下面一大片空白"；
  行多时 `100%` 只是下限，表格照旧按内容高、在块里滚。表头行不参与摊高（仍是一行 36px）。
  **别把这条删掉/改成 `max-height`** —— 用户明确要的就是"行少也把当前页占满"。
- **`.table-scroll` 这个类名不是这两个页专用的**，`styles.css` 里原本就有一条
  （在「用户与角色：角色表是可点的筛选行」那一段）`.table-scroll { max-height: 52vh; overflow-y: auto }`
  并带着吸顶表头的规则。整屏页复用它就会**白捡一个 52vh 的高度上限** —— 踩过：
  1894×1100 的窗口下表格块只有 572px（该有 862px），下面 290px 全空，就是用户说的
  "表格下方一大片空白"，而且**窗口越大空白越大**。所以整屏页那条用更高优先级的选择器
  显式写了 `max-height: none`（外加 `border-radius: 0`，圆角会把吸顶表头裁出角）。
  **改这一段之前先全局搜一遍 `.table-scroll`**，那两条规则在两个不同的段落里。
  该页的吸顶表头与 overflow 仍取自通用那条，别在整屏页这里重复写 `position: sticky`。
- **「项目与分支」的列宽是钉死的**（`table.grid.project-table { table-layout: fixed }` 配上 `thead` 里各列的
  `width`：改宽度就改 `renderProjectTable` 里那几个数字，它们现在就是最终宽度）。
  成员那一格原先是 `.clamp1`（`white-space: nowrap`）的一行名字，自动布局下这一列的
  **最小内容宽度等于整串名字** —— 成员一多，列就被撑开：实测 12 个成员时成员列 1294px、
  表格 2247px 塞进 1318px 的块，`thead` 给的 190/150/160… 全被无视，「项目」列被挤没、整张表横向溢出。
  现在成员名单走 `.member-names`（`-webkit-line-clamp: 3` + 省略号，`title` 里放全名单）。
  **只锁列宽、不锁行高**：项目 / 成员那两格是 `rowspan` 跨多行的，所以**别把 `.grid-tight` 那套
  （36px 定高 + nowrap）搬到这张表上**，那会把跨行的名字和成员裁掉。
  窄窗口下这张表横向滚（表格块本来就是 `overflow: auto`）：**`min-width` 在 `table-layout: fixed` 下会被
  浏览器无视**（实测「允许提问的分支」那列被压成 0px、内容看不见），所以那一列给的是明确的 `width`。
- **这张表只有一个「操作」列，别再拆成两列**：它只放**这一行那个仓库**上的动作（改分支 / 解绑）；
  项目级的按钮（成员管理 / 配置 / 删除）在「项目」格里跨行，一个项目只出现一次。
  以前是「项目操作」+「仓库操作」两列，但两边的绑定动作其实是同一个弹窗 ——
  「改分支」打开的就是「绑定仓库与分支」，它把项目下**所有已登记仓库**一次列全
  （留空 = 解绑、填上 = 绑定、`POST /api/projects/{id}/repos/batch` 一次提交），所以单开一列只是重复。
  一个仓库都没绑的项目没有「改分支」那一行可用，那种情况下操作格里放的是「绑定仓库与分支」——
  **别为了"顺手"把它加回项目格**，那又变回两个入口了。
- **问答面板的「全屏」是页面内的铺满层（`#ask-panel.panel-full`），不是浏览器原生全屏**：
  `toggleFullscreen` **不调 `requestFullscreen`** —— 原生全屏会把浏览器页签、地址栏和系统任务栏一起吞掉，
  想切页签、看别的窗口都得先退出全屏（用户提过这条）。要真·满屏由用户自己按 F11，平台不代劳。
  所以：别再给这个按钮加回原生全屏（哪怕"顺手留个 Alt+点击"），也**别把提示条往铺满元素里挂**
  （`toast()` 只往页面最外层的 `#toast` 写，它的 `z-index: 200` 比铺满层的 90 高，铺满时照样看得见）；
  `#ask-panel:fullscreen` 那条 CSS 与 `.toast-inline` 已随原生全屏一起删掉，别照着老代码补回来。
  **铺满时不再藏「问答配置」**：它已经不是消息区上面那一块，而是输入框右下角的一颗按钮
  （`.cfg-wrap` 里那颗 + 挂在它上方的 `.cfg-pop#ask-setup` 浮层，见下一节），铺满时并不占消息区高度 ——
  原先那条 `#ask-panel.panel-full .ask-cfg { display: none }` 已随之删掉，**别再把它加回来**。

## 界面：问答面板右侧的轮次刻度条

一次提问一个刻度（口径与来源见 `docs/adr/0016-session-turn-rail.md`，实现散在 `index.html` 的 `.msg-area`、
`styles.css` 的「轮次导航」段与 `app.js` 的 `turnRail*` 那段）。改之前先记住几条：

- **它是与消息区并排、恒定占着 22px 的沟槽**（`#messages` 现在包在 `.msg-area` 里，不再是 `.panel-body` 的直接子节点）：
  所以气泡比从前窄 22px，换来刻度永不压住气泡与消息区滚动条。**别改成浮在消息区上或用绝对定位盖上去**。
- **隐藏判据是消息区自己的尺寸**（`TURN_RAIL_MIN_WIDTH = 440` / `TURN_RAIL_MIN_HEIGHT = 60`，**JS 常量，不是媒体查询**：
  左侧会话列表、铺满状态都会改消息区宽度，而视口看不出来）。观察的是 `.msg-area` —— 用 `#messages` 的宽度判，
  藏掉后它宽 22px 又够阈值，会在阈值上反复闪。
- **刻度认 `.msg.user` 节点**，不是"一问一答"配对：续查只多助手消息，按配对 / 助手数当刻度会凭空多一格。
  预览认气泡里的 `.md` 与流式标记 `.md.typing`。改 `appendUserMessage` / `appendAssistantMessage` /
  `createStreamingBubble` 时要顺带想一下这里。
- **刷新只用 `MutationObserver` 看 `#messages` 的 childList**（不订阅 subtree）：流式输出每 140ms 重写气泡正文，
  订阅 subtree 会变成每 140ms 重建刻度、把 hover 与焦点踩掉；而"切会话 / 新提问 / 流式气泡上屏"都在 childList 上。
  **预览文案每次 hover 现读 DOM、不缓存**，理由同上。
- 刻度条与 `#messages` 的 `margin-top` 必须都是 14px（两者的"顶"是同一条线，否则活跃刻度整体偏一格）；
  预览卡挂在 `.turn-rail` 上（不在滚动容器里）、`top` 现算并夹在轨道高度内，`pointer-events: none` 不许去掉。

## 界面：提问输入区是一条框 + 一颗圆按钮

`#askbox` 里只有**一条框**（`index.html` 的 `.composer`、`styles.css` 的「提问输入区」那一段、
`app.js` 的 `askOrStop` 与 `setAsking`）：问题、附件、工具行**全在框里**，所以输入栏下方什么都不挂 ——
用户要的就是"底部的问题输入栏下方不要有任何按钮"，顺带把输入区占的高度压到最小。几条别改回去的：

- **工具行在框内底部**（`.composer-tools`：`＋ 上传日志` + `Ctrl+Enter 发送` + 摘要
  + 折叠开关（收起态才落回这一行）+ 模型 / 思考级别 + `拉取代码` + 那颗圆按钮），
  附件 chips 挂在**框内顶部**（`.attach-list` 在 `.composer` 里，`:empty` 时整块不占高度）——
  附件自带一颗「×」，放框外下方就又变成"输入栏下面挂东西"。**别把按钮或附件挪回框下面**。
- **那颗圆按钮是一颗两用**（`#btn-go`，`.round`：30px 圆、主色底、图标是文字节点 `#btn-go-icon`）：
  不分析时 ▶「开始分析」，分析中由 `setAsking` 挂 `.stop` 变成 ■「停止」并换 `--danger` 底。
  点击一律走 `askOrStop()`（按 `state.asking` 分流到 `ask()` / `stopAsk()`）—— **别拆回"开始 + 停止"两个按钮**，
  也别把它移出 `.composer`。
- **折叠开关是框右上角那颗双箭头**（`#btn-collapse`：展开态 `︾`、收起态 `︽`，点击走 `toggleAskbox`）：
  双箭头用**竖排双角括号 U+FE3E / U+FE3D** —— 微软雅黑里有；`⌄` / `⇊` / `˅` 这些小箭头在 Windows 字体里
  **实测是豆腐块**，别换。展开态它**绝对定位在输入框的右上角**（`.composer` 是定位祖先，正文 `textarea`
  与附件 chips 各留了 44 / 48px 右侧余量），收起态 `position: static` 落回工具行**最左边**。
  收起后框里只剩"双箭头 + 摘要（`#askbox-sum`）+ 右下角那几颗"这一行（输入框、附件、`＋ 上传日志`、
  `Ctrl+Enter` 提示由 CSS 的 `.askbox.collapsed` 藏掉），高度全让给消息区。
  它是**一颗 28px 的方按钮**（描边 `--muted`、箭头 `--text`、悬停与收起后染主色，见 `.composer-btn.icon`），
  不是一排幽灵按钮里的一个淡字形 —— 先按幽灵按钮做、再按 24px 淡描边做，用户两次都嫌"不明显"；
  后来又要"放到输入框右上角、换成双箭头向下"（原话："加的不好看，不明显，重做"；
  "折叠输入框给放到输入框右上角，应该有一种图标是双箭头向下的这种"）。**别再改轻、别改回纯字形、
  也别把它挪到框外或框下面。** 圆按钮**留在这一行上**，所以折起来照样停得掉。原先那一条「提问输入」
  摘要条与它上面那颗 `#btn-stop-bar` **已经删掉**（原话："提问输入这个感觉也不需要，输入框旁边加一个
  折叠图标就好了，现在这个占用很大空间"）—— **别再把它加回来**。
- 输入框的**焦点环在框上**（`.composer:focus-within`），里面那个 `textarea` 自己不带边框、不带 hover/focus 描边；
  改的时候别把全局 `textarea` 那条规则又带进来（会变成框里套框）。
- **只读告示并进了输入框那一行**（`.composer-hint`：显示"只读分析 · Ctrl+Enter 发送"，完整那句放在它的
  `title` 上）：它原先挂在输入框下面、后来挪进面板标题栏，现在标题栏本身没了（见下一条）——
  **别再挪回输入框下方，也别把标题栏里那个 `.hint` 加回来。**
- **面板标题栏只剩右上角一颗全屏图标**（`.panel-head.mini` 里的 `#btn-fullscreen`，图标是"四方"那颗 `⛶`，
  铺满时由 `syncFullscreenButton` 挂 `.active` 染主色、`title` 换成"退出全屏"）：原先那一整条
  （标题「提问分析」+ 只读告示 + 「拉取代码」「全屏」两颗文案按钮）都删掉了（用户原话："把提问分析删了，
  不需要，这个也占用空间，右上角保留一个全屏的图标即可，好像是一个四方的图标"）。
  **别再写回标题，也别把全屏改回文案按钮** —— 那颗按钮里放着图标，往 `textContent` 里写文案会把图标抹掉。
- **「模型 · 思考级别」与「拉取代码」在输入框右下角**（`.composer-tools` 里 `.cfg-wrap` 那两颗
  `.composer-btn.cfg`，排在 `.spacer` 之后、那颗圆按钮之前）：那颗按钮的**字面就是当前模型与思考级别**
  （`#cfg-label`，由 `updateAskSummary` 现读两个下拉框写入；分支不进按钮、只放它的 `title` 里）——
  用户原话："问答配置不要这么显示，就直接显示模型名，然后思考等级就好了，显示效果参考 Harness，
  不要很复杂"。点开是挂在框上方的浮层（`#ask-setup`：分支 chips + AI 模型 + 思考级别，
  **没有摘要行、也没有那段长说明**），点别处 / 再点一次 / Esc 收起，开跑时由 `toggleAskSetup(false)` 收起；
  拉取代码是一颗普通按钮（`syncCode()`，拉的时候文案变"拉取中…"）。
  **配置原先那条"消息区上面可折叠的一栏"（`.ask-cfg` / `.ask-cfg-bar` / `.ask-cfg-chev` / `.ask-cfg-tip`）
  已经删干净，别再把它加回消息区上方**（原话："问答配置也删了，给挪到下方输入框右下角，参考
  DeepSeek Harness，拉取代码也放到这里，做一个按钮"）。
- `main > section` 现在是**满宽**（只留一点左右内边距当安全边）—— 上限 1400px 的居中栏在宽屏上左右各留一大片白，
  用户为此提过意见。整屏不滚的表页（`main > section.fill`）不受影响：它只吃 height / flex / padding-bottom。

## 附件上传：压缩包当场解包

上传口只有一条（`POST /api/sessions/{key}/attachments` → `AttachmentService.upload`），它现在有两种收法：
普通日志直接落盘；**压缩包当场解包**，把里面像日志的文本逐条落成附件 —— 一个包可能变成好几条，
**包本身不落库**（进模型上下文、被审计下载的都是解出来的那份日志原文）。
支持 `zip` / `7z` / `tar` / `tar.gz`(`.tgz` / `.taz`) / `gz` / `bz2`(`.tbz` / `.tbz2`) / `xz`(`.txz`)；
**`rar` 写进名单只是为了给出明确的拒绝理由**（RAR5 没有可靠的纯 Java 实现，`junrar` 只认老的 RAR4）
—— 别硬撑着"支持"到让人拿到一句看不懂的报错。

规矩都写在 `AttachmentService.extract` 的注释里，改之前先读。几条别放宽的：

- **条目名只取最后一段文件名**：`..` 这类 zip slip 路径在拼落盘路径之前就丢掉了，
  落盘名另有 `targetPath` 的 `startsWith(dir)` 兜底。别再引入"按包内目录结构落盘"的写法。
- **四道上限**：一个包最多 20 个文件（`MAX_ARCHIVE_FILES`）、单个 100MB（`MAX_FILE_BYTES`）、
  **从包里读出来的总量 200MB**（`MAX_EXTRACTED_BYTES`，按"读出来"算，含被丢掉的超限条目）、
  最多看 2000 个条目（`MAX_ARCHIVE_ENTRIES`，防"几百万条空条目"让循环空转）——
  防的是压缩炸弹：100MB 的 zip 能解出上百 GB。**别信条目自己声明的大小**，真闸门是"读出来的字节"这个计数器。
- **这个计数器有三条喂法，缺一条闸门就多一个绕过去的入口**：真写下去的（`copyCapped`）、
  被丢掉前嗅过的 4KB（`metered`）、tar 跳过时读掉的（`drain`）。
  zip / 7z 走**随机访问**（`ZipFile` / `SevenZFile`：跳过 = seek，不花解压），tar 没有目录只能顺序读，
  所以 tar 是自己把剩下的字节读完再计数。**别把 zip 改回 `ZipArchiveInputStream`**：
  条目带数据描述符时它跳过一条得把整条解压出来才知道到哪儿结束，那些字节压根不经过计数器，
  等于把总量闸门拆掉（STORED 条目还会整条缓冲进堆）。
- **先按名字筛、再嗅开头 4KB**（有 `0x00` 或控制字符超过一成当二进制丢掉）：只把文本搬进来。
  归档里的轮转日志（`app.log.1` / `app.log.2024-10-01`）放行，**直接上传仍然不受理**（README 的口径）。
- **包里套包最多再解一层**（`MAX_ARCHIVE_DEPTH`）：`logs.zip` 里放一堆 `app.log.1.gz` 是现场常见的一种包，
  但再深就只是套娃。别改成"递归解到底"。
- 中途读坏时**已经解出来的留着**（提示里写"读取中断"），一个都没解出来才整体失败；
  超限的条目一律把半截文件删掉 —— 半截日志比没有更误导人。
- 解包用 `commons-compress`（`xz` 支持另需 `org.tukaani:xz`）。**首次构建要联网拉这两个 jar**
  （本机已验证 Maven Central 可达），拉过一次之后本机仓库里就有、可以离线构建。要加新格式先看这两个包认不认，
  别为了一个格式随手引一个没验证过的第三方库。

## 硬约束：只读

新增接口、过滤器、AI 工具都不能带来改代码、提交、推送、下载、打包的能力 —— 只读的三层防护见 `README.md` 第五节，落地在 `ReadOnlyGuardFilter`（`PUT` / `PATCH` 一律 405）和 `ToolService` 的工具白名单里。

**能把字节带回本地的接口有两个**，边界是同一套，别放宽：只认系统管理员（`requireSystemAdmin`）；
**没有任何路径 / 文件名参数**；取走一次就在审计里补一行。

- `GET /api/admin/audit/attachments/{id}`（操作审计详情里的「下载日志」）：只能命中**被审计记录引用过**的
  附件行（`AttachmentService.auditDownloadPath` 的三重条件，路径必须在 `data/attachments/` 里），
  落审计类型 `attachment`。
- `GET /api/admin/audit/transcripts/{id}`（详情里的「导出 Markdown」/「导出图片」）与 `GET /api/admin/audit/transcripts`
  （筛选条上的「导出问答 Excel」）：交出去的是**提问与回答的原文快照**（`t_ask_record.answer_snapshot`），
  落审计类型 `transcript`。它同样是"把用户自己看到过的东西还给他"—— 回答不是仓库里的代码。
  **没有快照就不给入口**（失败 / 中止 / 空中止的提问、以及本功能上线之前的老提问）：
  页面不显示按钮、接口回 404 并说明原因，不给空文件。
- **整批那边是"一个 Excel、一行一条问答"，别再改回"一个问题一个文件"的 zip；导的是整个筛选范围**：文件里只有
  「提问 / 回答」两列（与单条 `.txt` 同一口径），由 `util/SimpleXlsx` 现拼 —— 零依赖的极简生成器，
  **不引 Apache POI**（见 `docs/adr/0014-transcript-export-xlsx.md`），也别把它养成半个 POI。
  工作表**逐行写进 zip**（`SimpleXlsx.writeTo`，别改回"拼成整表 String 再压缩"）。条数与字数上限
  （`MAX_ARCHIVE_RECORDS` / `MAX_ARCHIVE_CHARS`，现 20000 条 / 3000 万字）只是保险丝；仍要先收齐再开写，
  因为"一条都没有"要回 404。撞上限是**少装几条**（审计行写清"已到单次上限"），不是静默截断；
  单格超 32767 字会被截断并补一句说明。
  **页面那颗按钮现在隐藏着**（`index.html` 里注释着，注释放开即恢复），别把 `auditDownloadTranscripts` 当死代码删掉。

**别把它们推广成通用下载口**（比如"顺便支持下代码空间里的文件"）—— 那就是在硬约束上开口子。
再想要第三个出口，先问清楚"带走的到底是谁的东西"。

反过来，**唯一一个写接口是 `POST /api/asks/{id}/mark`**（提问解决标注，见「提问解决标注」一节）：
它只写一个标注值，参数里没有路径 / 文件名 / 仓库，够不到工作副本、镜像仓库与工具结果 —— 它是"写状态"不是"写文件"。
别把它当成在硬约束上开口子的先例：再想要别的写口，先问清楚"它能不能把字节带走、能不能改代码"（两个都不能才有得谈）。

第三层落在内核里：**不是"白名单里没有写工具"，而是"内核里根本没有别的工具"**。
`dsh/dsh-readonly.patch.yml` 这层覆盖补丁把内核自带的写文件 / 执行命令 / 联网 / 子代理 / 读 `AGENTS.md`
等工具行全部关掉，模型能看到的只剩经 MCP 回授的 8 个只读工具，**再加一个 `ask_user_question`**。所以：

- **往那层补丁里"打开某个工具"就是在破坏硬约束**，哪怕它看起来无害（`tool-fs-search` 是直接搜磁盘、
  绕过项目绑定和敏感文件黑名单；`agent-instructions` 会把被分析仓库里的文件读进系统提示词，
  等于敞开提示词注入的入口）。要加能力就加 `ToolService` 里的只读工具，别解开内核的。
- **唯一的刻意例外：`ask_user_question`**（决策与依据见 `docs/adr/0007-ask-user-over-acp.md`）。
  它只能"问人"——参数是问题与选项，没有路径 / 命令 / URL，也读不了文件，所以能力面为零；
  为此才允许把 `user-questions` 从关改成开，并插入 `tool-ask-user` 与我们自己的回答方
  `wms-ask-bridge`（由 `DshAcpClient` 在起内核前落到 profile 的 `node_modules` 里）。
  它的源在覆盖层旁边的 `dsh/wms-ask-bridge/`，**同一份还会被打进 jar**
  （pom 的 `copy-ask-bridge-into-classes`）作兜底 —— 交付时 `dsh/` 只补了一半、或只拷了 jar，
  内核都不至于起不来；取源顺序是"覆盖层旁边优先，jar 内兜底"。
  **往插件目录里加文件时，`DshAcpClient.ASK_BRIDGE_FILES` 与 pom 那个 execution 要一起改**。
  **别把这条例外推广到别的工具行**，也别把它当成"既然能加插件，那就再加点功能"的落脚点。
- 覆盖层文件**必须存在**：`DshAcpClient` 找不到它会直接抛错。`entry` 配错只是起不来，补丁丢了是
  "内核带着全套写工具跑起来了"，后者严重得多 —— 所以这里宁可失败。
- 内核另有一道 `session/request_permission` 询问，`DshAgentEngine` 的回答是确定性的：
  只允许那 8 个只读工具与 `ask_user_question`，其余一律拒绝。别把它改成"凡是问就放行"。

## 分析引擎：只有一个 —— DeepSeek Harness 内核

提问只有一条路：`AnalysisService.run()` 把输入装进 `AskRunContext`，交给 `DshAgentEngine`，
由它驱动一个 `dsh` 子进程（ACP over stdin/stdout）跑完整轮次，工具经 MCP 回授。
原先那套自研循环（`agentLoop` / `SseListenerAdapter` / 上下文瘦身）与 `app.ai.engine` 开关
**已全部删除**，`ai/` 包只剩 `AiMessage` / `AiToolDef` / `ToolCallMarkup` 三个类型。
**别再把"两个引擎"的分叉加回来** —— 它意味着两套语义要同时维护，而提问只会走内核这一条。改这块时的约定：

- **「模型配置」页是模型的唯一来源。** `t_ai_model` 由 `DshProviderOverlay` 在每次提问前翻译成内核的
  provider 覆盖补丁（`./data/dsh/wms-providers.patch.yml`，作为第二个 `--patch`，优先级最高），
  路由 id 是 `wms-<配置id>`。**补丁里只有密钥的环境变量名**（`apiKeyEnv: WMS_AI_KEY_<id>`），
  真钥匙由平台解密后注入子进程环境 —— 补丁文件里没有密钥，也不许往里写密钥。
  这个文件只落在 `./data/dsh/`，**绝不碰被分析的仓库**，只读边界不动。
  另外 `app.dsh.home` 默认钉在 `./data/dsh/home`，**别改回留空**：留空会继承进程环境，
  而 `DSH_HOME` 一般不是系统级变量（只有 DSH 自己拉起的进程才有），内核于是退回开发者**个人**的 `~/.dsh`，
  那里若有自己的 provider / 默认模型就会被静默用上，正好击穿"这一页是唯一来源"。目录不存在内核会自己建。
- **内核只认三种传输协议**（`openai-completions` / `openai-responses` / `anthropic-messages`）。
  `ApiFormat` 五种里 `GEMINI` / `OLLAMA` 的原生协议没有对应，一律**明确报错并告诉用户改填厂商的
  OpenAI 兼容端点**；不要偷偷拼一个必然失败的配置，也不要为此在内核侧加协议实现。
  这层映射集中在 `DshProviderOverlay.apiFor`，并被保存 / 提问 / `/api/models/meta` 的 `supported` 复用。
- **交付形态有两条，都要能走通。** 默认要求机器上有 Node（≥ 24）与一份装好的 dsh 包
  （`acp` 是它自带的应用定义，**不需要**预先准备 `profiles/acp` 目录）；依赖没装好要**明确报错**。
  另一条是**便携交付**，把这条依赖省掉：`scripts/make-portable-harness.ps1` 组装
  「便携 Node + 一份装好的 dsh」到 `harness-dist/`，`mvn -Pportable` 复制成 `target/harness/`，
  `start-jar.bat` / `start-jar.sh` 发现它就把 `app.dsh.node-path` / `app.dsh.entry` 指过去。
  改这块时的四条硬约束（都是踩过的，不是理论风险）：
  - **不加 `-Pportable` 时打包结果必须和以前完全一样**；开发态照旧走机器上装好的那份。
  - `make-portable-harness.ps1` **必须带 UTF-8 BOM**（前 3 字节 `EF BB BF`）。Windows PowerShell 5.1
    会把无 BOM 的 `.ps1` 按 GBK 解析，中文注释会把字符串引号吞掉，脚本以一堆
    `Missing expression after ','` 崩掉。**有些编辑工具保存时会悄悄去掉 BOM** —— 改完务必复查这 3 个字节。
  - `start-jar.bat` 里那段内核参数拼装**别改回** `set "V=a=""b"" c"` 或塞进 `if (...)` 块里：
    双写引号不是字面引号（带空格的路径会被拆成两条参数），块里 echo 出的半角 `)` 会提前终结这个块。
    现在用的是 `goto` 分支 + 命令行上的字面引号，并且**只在用户没传 `--app.dsh.*` 时**才自动指定。
  - 组装脚本末尾的**自检不要拆**：它用包内 node + 包内 dsh 配一个**空的 `DSH_HOME`** 跑
    `--dump-config`，这是"这个包在部署机上到底能不能跑"的唯一证据。
  `DshAcpClient` 仍是**懒启动**的：不提问就不会 fork 内核进程，也不该去主动检查 Node 在不在。
- **改模型配置要重启内核进程。** 密钥走环境变量，而环境变量在子进程启动时固定。
  `DshAcpClient` 按启动指纹判断：**内核空闲时**自动换进程；还有会话在跑时**明确报错让用户稍后重试**，
  绝不把别人正在用的内核从脚下抽走。改这块时别把它降级成"静默用旧配置"。
- **免登录的接口只有两个，都是给内核回调用的**（内核是独立进程，没有浏览器会话，而"必须登录"挂在 `/api/**` 上）：
  `/mcp/ask/{token}`（把 8 个只读工具回授给内核）与 `/kernel/ask`（收下内核的反问，见
  `docs/adr/0007-ask-user-over-acp.md`）。它们的门是另外三道，缺一不可：只映射到"这一次提问"的凭据
  （工具端点是路径里的一次性令牌，提问结束无论成败立刻注销；反问端点是请求头 `X-Wms-Ask-Token`，
  按**内核进程**生成、不进 URL，免得落进访问日志）、只认回环地址、端点命名避开
  `ReadOnlyGuardFilter` 的禁用词（里面有 `/patch`，所以别拿这个词命名）。
  **反问端点不是新的信任缺口**：它只能"把问题交给页面、把答案带回去"，够不着项目、工具与账号权限；
  作答那一头走的是登录后的 `POST /api/ask/answer`，还校验了"这是不是你自己那次提问上的问题"。
- **工具返回值原文不许离开工具层。** `DshAskContext.execute` 是唯一的出口：它把工具结果喂给内核，
  同时只往 SSE 和审计轨迹里放**摘要**（工具名 + 参数描述 + 耗时 + 返回字符数）。
  内核推的 `tool_call` / `tool_call_update` 里带的是结果原文，所以 `DshAgentEngine` 刻意不理它们 ——
  想让工具事件显示得更好看，就改 `DshAskContext`，别去读内核那两份更新。
- **用户停止 / 工作副本漂移 / 卡死兜底到点唯一的执行点是 `DshAskContext.admission()`**，
  它在每次工具调用前跑一遍；"页面连接已关闭"是另一类 —— 抛错中止、不走收口，但**不是立刻**：
  断线后还给这一轮留 `app.ai.disconnect-grace-seconds` 秒（默认 60）把答案跑完并落库，
  让用户刷新会话还看得到；判据只有一处 `SseSession.shouldAbortBecauseClosed()`
  （工具准入与看门线程共用它，别再各判一次）。其中**"页面回来续看"也算还有人在看**：
  续看会刷一个 30 秒租约（`SseSession.notePoller()`），租约内的断线不中止 ——
  这是同一条判据里的一个分支，别在别处再判一次。`0` = 恢复"断线即中止"的老行为，
  负数 = 断线也不中止、跑到本轮预算用完。它**不延长任何预算**：SSE 兜底超时、卡死兜底、
  看门线程到点照旧 —— 别把它写成"断线也照跑到底"。
  **本分支没有检索预算**：轮数与"检索次数"那两道闸已经连同它们的状态字段一起删掉，所以这里只剩
  "人按的停止"和"防挂死的时长"两类**收口**。加新工具时若绕开它，就等于绕开了这几道闸。
- **提问入口有两处"当场回绝 / 自己接住"，别改回让用户自己猜**：
  ① 问题正文超过 `app.ai.max-question-chars`（默认 200000 字）时，`AskController.ask` 在受理前直接回 400
  并提示改用附件 —— 实测有人把 651 万字的日志整份贴进提问框，内核必拒（`Input exceeds the context limit`），
  而且失败记录本身也超长、连"这次提问没有结论"都写不进库。**同一个数**还用在
  `AnalysisService.buildUserMessage` → `clipQuestion` 的落库截断上（截完补一句"只保留了前 N 字"），
  所以无论多长，会话里一定留得下这一问 —— 改这个上限时**两处一起生效**（共用 `AppProperties.Ai` 里那一个字段），
  别只在受理侧判、也别只截不判。
  ② 带进来的会话不属于当前项目时（多半是在别的标签页里切过项目），`AnalysisService.ensureSession`
  **不再抛「这个会话属于另一个项目」**，而是在当前项目里另起一个会话继续这一问、用一条 `status` 说明
  "旧会话上的附件不会跟过来"，done 载荷里回的 `sessionKey` 让页面跟着换（前端 `adoptSessionKey`）。
  **旧会话的 projectId 一个字都不动**（它的历史属于那个项目），也别把这条改回抛错 ——
  日志里那 4 次连败就是这么来的。这些"卡住 / 莫名失败"的收口（含刷新接着收、等作答时限）是被否方案一起定了的，
  改之前先读 `docs/adr/0015-ask-stuck-recovery.md`。
- **反问用户是"内核那边挂着等"，平台这边不占线程**：`DshAskContext.fetchAnswer` 复用同一个
  `admission()` —— 用户停止 / 兜底到点会把那段"别再查了"原样当成答复还给内核（模型据此收口），
  页面断开（过了宽限期）/ 工作副本漂移直接抛错中止。取答复是**轮询**：第一次调用把问题挂上并推 SSE、回 202，
  内核侧桥插件每 2 秒再取一次。**别把它改成一个长响应挂着等**：那会同时占住一个 Tomcat 线程，
  并撞上 Node `fetch` 默认 300 秒的响应超时（用户答了也会变成工具报错）；**也别另设一套超时** ——
  多一套闸门就多一条挂死路径，插件那份时限（`WMS_ASK_TIMEOUT_MS`）由 `DshAcpClient` 按
  "平台可能的最大预算"顶上去，只兜"平台真挂了"。
  作答一头是登录后的 `POST /api/ask/answer`，只看取件号 + "是不是本人那次提问"，
  提交内容会按内核要的形状重拼一遍（`selected` 里是**选项标签**，不是序号）。
  唯一新增的那条时限判的是另一件事 —— **"还等不等得到人"**（`app.ai.answer-wait-seconds`，默认 600 秒）：
  它在 `fetchAnswer` 里判、**不在 `admission()` 里**（那条判的是"还给不给工具"，而等人期间没有工具在跑、
  卡死兜底也判不到 —— 实测干等过 32 分钟），到点就摘牌、按"未作答"把一段系统提示交给内核
  （`unanswered(...)`，工具调用正常返回，这一轮照常有结论）；`0` = 不等、负数 = 不设时限。
  它**不是**上面说的那种"另一套闸门"：它既不取消工具、也不改收口路径，别把它并进 `admission()`。
- **到点是"暂停"不是"收口"**：卡死兜底到点后回答照常给出（已经读到的部分），回答下面挂一颗「继续查」，
  点一下就用同一个问题、`resumeCount + 1` 重跑一次，**再叠一份时间**（`app.ai.safety-timeout-seconds` /
  `app.ai.continue-timeout-seconds`）。**本分支续的是时间，不是轮数**：`continue-rounds` 这个配置项在本分支
  不存在，接口里的 `continueRounds` 一律传 0（前端在 `<= 0` 时把按钮写成「继续查（再查一次）」），
  别再把轮数加回算式。按钮只挂在"兜底到点"上（`paused` 由 `ask.isTimeUp()` 置位）：**用户手动停止是收口、
  不挂按钮**，别顺手给它也挂一颗。续查次数以**服务端配置**为准（`AppProperties.Ai.clampResumes`，上限
  `app.ai.max-continues`），客户端传上来的数字只代表"他点了几下"。改这套东西时记住算式有**两个消费方** ——
  提问侧按它给内核设这一轮的超时（工具准入也按它判兜底到点）、`AskController` 按它给 SSE 连接设兜底超时 ——
  所以算式只留一处：`AppProperties.Ai.totalTimeoutSeconds(int resumeCount)`。各算一遍的后果是踩过的：
  续查加了时间却没加连接超时，那次提问会在跑完之前先被"分析超时"打断。
- 审计轨迹那一行的格式（`工具名 参数 (耗时ms)`，中间两个空格）与审计日志的字段顺序、永久保留口径都不动 ——
  `AskStatsService` 的历史数据按它们比对。
- **SSE 事件名是前后端的契约**：原有的 7 个（`status` / `content` / `reasoning` / `discard` / `tool` /
  `error` / `done`）一个都没动，第 8 个 `question` 是"内核在反问用户"用的
  （载荷 `{id, questions:[{id, question, header?, options?, multiSelect}]}`，`id` 是取件号，
  页面拿它 POST `/api/ask/answer` 作答）。**答完的卡片在页面上会自动收起**（`app.js` 的 `submitQuestion`
  给 `.qa-card` 挂 `.collapsed`，标题那一行兼作展开 / 收起开关，`.qa-said` 回执跟着问题一起收、展开才看得见）——
  别改成"答完把卡片删掉"：收起只是显示，答案提交那一刻就交给内核了，而回执是用户回头核对的凭据。
  加它是因为"停下来问一句"必须让页面知道**这次提问正在等人**，
  否则看起来就是模型卡住了。其中 `discard` 仍是个**预留**事件：服务端从来没发过它，
  前端收到 `tool` 时会自己把上一段流式内容清掉，效果相同。**别为了"把它用起来"顺手加发送方** ——
  那会改变页面的呈现节奏。另外工具事件的 `tool.preview` 只放"返回 N 字符"这类摘要，
  工具返回原文不许进浏览器（这条在 `DshAskContext` 里守）；反问事件同理，只放问题与选项，
  而且是**白名单挑字段**后推过去的（模型给的整个对象不透传给浏览器）。
  **续看的三个接口要素同样是契约，别去掉、别改名**：每条事件的载荷里多了个 `seq`（递增序号，
  页面拿它当续看游标 `since`）、`POST /api/ask` 的响应头多了个 `X-Ask-Id`（这次提问的 id）、
  以及按序号补事件的 `GET /api/ask/events?askId=…&since=…`。少了任何一个，页面在连接被重置之后
  就只剩干等 —— 而"连接被中间设备/终端重置"这种事，平台改不了，只能靠这条路兜住。
- **已删除的失效配置项**：`app.ai.history-tool-chars`（历史与上下文管理归内核的 compaction）、
  模型配置上的 `paramStyle` / `temperature` / `supportsTools`（思考参数写法、温度、工具协议都由内核自己决定）。
  它们已从实体、接口、页面与下拉框元数据里删干净，**库里的同名旧列不能只是"留着不管"**：
  `ddl-auto: update` 只加列、不删列、也不放宽约束，而老版本建的 `param_style` / `supports_tools`
  是 `NOT NULL` 且无默认值 —— 实体不再映射它们，Hibernate 的 INSERT 就不带这两列，H2 填 NULL 直接报
  `NULL not allowed for column "PARAM_STYLE"`（`[23502-214]`），「模型配置」页一保存就失败（2026-11-25 现场）。
  判据与处理在 `config/LegacySchemaFixup`（启动时按 `information_schema` 查一遍、有就 `drop column`，幂等）；
  **别再往 `t_ai_model` 加"实体里没有、库上 NOT NULL"的列**，也别把这段清理删掉。
  **别再加回"平台自己拼请求参数"的旋钮**：真要让某个参数生效，必须让它进 `DshProviderOverlay` 生成的覆盖层 ——
  `maxTokens` 就是这么做的（页面留空 = 不写进补丁，由内核回退）。
- **内核入口是自动探测出来的，不是必须手填。** `app.dsh.entry` 留空时 `DshAcpClient.resolveEntry` 按
  「随包交付的内核 → 开发态组装出来的 → 服务目录里的 → 跟着 node 可执行文件逐级上溯」找 `lib/bin.js`，
  最后一条同时覆盖 DSH Desktop 与 npm/pnpm 全局安装（两者都是"node 与 node_modules 同层"的格局）。
  **探测只认 `lib/bin.js` 这个文件**：`$DSH_HOME/profiles/node_modules` 下有个 0 文件的同名空壳目录，
  照着它配只会得到一个看不懂的报错。显式配了就以配置为准；一个都没探到就报错并列出找过的位置 ——
  **别把它改回"必须手填"**，那等于让开发态没法开箱跑起来。

背景与取舍（为什么选 ACP、为什么不是 SDK / Web、已知代价与交付形态）见
`docs/adr/0006-dsh-agent-kernel.md`，里面还附了一份"实现时对着上游核对过的协议事实"，省得下次再考古一遍 ACP 与 MCP 的细节。
