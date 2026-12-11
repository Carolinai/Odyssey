package org.odyssey.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 工单助手 SQLite 建表初始化：应用启动时幂等建库建表（CREATE TABLE IF NOT EXISTS）。
 *
 * 表设计见 .scratch/workorder-assistant/spec.md §4。约定：
 * - 所有时间戳列统一存 Unix 毫秒（ONES 原始微秒时间戳在同步时换算）
 * - ticket.uuid 为 ONES 任务 UUID，是全部子表的外键关联键（逻辑外键，SQLite 未启用外键约束）
 *
 * 数据目录的创建由 StoreConfig 的 dataSource Bean 保证（建库前 createDirectories）。
 * 本初始化器排 ApplicationRunner 最先（HIGHEST_PRECEDENCE）：后台任务等 runner 的
 * 启动逻辑依赖表已存在（如 TaskExecutor 的僵尸任务清理）。
 */
public class TicketSchemaInitializer implements ApplicationRunner, org.springframework.core.Ordered {

    private static final Logger log = LoggerFactory.getLogger(TicketSchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public TicketSchemaInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (String ddl : DDL) {
            jdbc.execute(ddl);
        }
        migrate();
        log.info("工单助手 SQLite 表结构就绪");
    }

    /** 存量库迁移（SQLite 无 ADD COLUMN IF NOT EXISTS，先探测再补） */
    private void migrate() {
        // ai_report 增加 type 列（issue 22）：存量报告默认 analysis（一期手动报告）
        try {
            jdbc.queryForList("SELECT type FROM ai_report LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE ai_report ADD COLUMN type TEXT NOT NULL DEFAULT 'analysis'");
            log.info("ai_report 表已迁移：新增 type 列（存量报告视为 analysis）");
        }
        // ticket 增加 resolved_at 列（issue 25）：存量已解决工单全量回填（幂等，口径见 TicketStore）
        boolean added = false;
        try {
            jdbc.queryForList("SELECT resolved_at FROM ticket LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE ticket ADD COLUMN resolved_at INTEGER");
            added = true;
            log.info("ticket 表已迁移：新增 resolved_at 列");
        }
        // 每次启动全量重算一次（幂等，万级数据毫秒级）：历史数据/口径变化时保持 resolved_at 正确
        new TicketStore(jdbc).refreshResolvedAt(null);
        if (added) {
            log.info("ticket.resolved_at 存量回填完成：{} 行已解决",
                    jdbc.queryForObject("SELECT COUNT(*) FROM ticket WHERE resolved_at IS NOT NULL", Integer.class));
        }
        // chat_session 增加 kind 列（智能支持 m1）：区分会话类型，存量会话默认 'qa'（工单问答）
        try {
            jdbc.queryForList("SELECT kind FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN kind TEXT DEFAULT 'qa'");
            log.info("chat_session 表已迁移：新增 kind 列（存量会话视为 qa）");
        }
        // chat_message 增加 attachments_json 列（智能支持 m1）：消息附件元数据 JSON
        try {
            jdbc.queryForList("SELECT attachments_json FROM chat_message LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_message ADD COLUMN attachments_json TEXT");
            log.info("chat_message 表已迁移：新增 attachments_json 列");
        }
        // chat_session 增加 status/claimed_by/ticket_number 列（智能支持 m2）：
        // 协作状态机（open/escalated/claimed/resolved）、认领人与回填工单号
        try {
            jdbc.queryForList("SELECT status FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN status TEXT DEFAULT 'open'");
            log.info("chat_session 表已迁移：新增 status 列（存量会话视为 open）");
        }
        try {
            jdbc.queryForList("SELECT claimed_by FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN claimed_by TEXT");
            log.info("chat_session 表已迁移：新增 claimed_by 列");
        }
        try {
            jdbc.queryForList("SELECT ticket_number FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN ticket_number TEXT");
            log.info("chat_session 表已迁移：新增 ticket_number 列");
        }
        // chat_message 增加 ask_id 列（智能支持 m2）：assistant 消息关联 support_ask.id，
        // mark 标注改按 askId 精确映射（根治 M1 按序映射错位问题）
        try {
            jdbc.queryForList("SELECT ask_id FROM chat_message LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_message ADD COLUMN ask_id INTEGER");
            log.info("chat_message 表已迁移：新增 ask_id 列");
        }
        // chat_session 增加 owner 列（智能支持优化轮 task 1）：会话当前归属人（写操作独占者），
        // 存量映射 owner = claimed_by ?? created_by（见 remapOwnership）
        boolean addedOwner = false;
        try {
            jdbc.queryForList("SELECT owner FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN owner TEXT");
            addedOwner = true;
            log.info("chat_session 表已迁移：新增 owner 列");
        }
        // chat_session 增加 group_id 列（智能支持优化轮 task 1）：转派给项目组时记录组 id
        try {
            jdbc.queryForList("SELECT group_id FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN group_id TEXT");
            log.info("chat_session 表已迁移：新增 group_id 列");
        }
        // support_ask 增加 model 列（智能支持优化轮 task 4）：per-ask 模型切换落库
        try {
            jdbc.queryForList("SELECT model FROM support_ask LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE support_ask ADD COLUMN model TEXT");
            log.info("support_ask 表已迁移：新增 model 列");
        }
        // user_name 补 updated_at 列（优化轮 task 5）：开发期表结构由 (user, name) 扩为
        // (user, name, updated_at)，存量库（若已按旧 DDL 建过表）探测补列
        try {
            jdbc.queryForList("SELECT updated_at FROM user_name LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE user_name ADD COLUMN updated_at INTEGER");
            log.info("user_name 表已迁移：新增 updated_at 列");
        }
        // chat_session 增加 customer_name 列（优化轮 task 6）：新建支持会话绑定客户
        //（AI 排查锁定该客户），存量会话为 NULL（ask 链路回退提问文本提取客户）
        try {
            jdbc.queryForList("SELECT customer_name FROM chat_session LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE chat_session ADD COLUMN customer_name TEXT");
            log.info("chat_session 表已迁移：新增 customer_name 列");
        }
        // support_ask 增加 M3 统计看板 5 列（智能支持 m3 task 1）：客户、用量统计
        //（轮数/失败轮数/输入输出 token），存量行均为 NULL（历史问答不参与统计口径）
        try {
            jdbc.queryForList("SELECT customer FROM support_ask LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE support_ask ADD COLUMN customer TEXT");
            log.info("support_ask 表已迁移：新增 customer 列");
        }
        try {
            jdbc.queryForList("SELECT ai_rounds FROM support_ask LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE support_ask ADD COLUMN ai_rounds INTEGER");
            log.info("support_ask 表已迁移：新增 ai_rounds 列");
        }
        try {
            jdbc.queryForList("SELECT ai_failed FROM support_ask LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE support_ask ADD COLUMN ai_failed INTEGER");
            log.info("support_ask 表已迁移：新增 ai_failed 列");
        }
        try {
            jdbc.queryForList("SELECT input_tokens FROM support_ask LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE support_ask ADD COLUMN input_tokens INTEGER");
            log.info("support_ask 表已迁移：新增 input_tokens 列");
        }
        try {
            jdbc.queryForList("SELECT output_tokens FROM support_ask LIMIT 1");
        } catch (Exception e) {
            jdbc.execute("ALTER TABLE support_ask ADD COLUMN output_tokens INTEGER");
            log.info("support_ask 表已迁移：新增 output_tokens 列");
        }
        // 存量归属映射：owner 空的行补 owner；escalated/claimed 状态统一归 forwarded（新状态机）
        remapOwnership();
        if (addedOwner) {
            log.info("chat_session 存量归属映射完成：{} 行已回填 owner",
                    jdbc.queryForObject("SELECT COUNT(*) FROM chat_session WHERE owner IS NOT NULL", Integer.class));
        }
    }

    /**
     * 存量归属与状态映射（幂等，每次启动全量执行）：
     * - owner = claimed_by ?? created_by：认领模式下的认领人即当前归属人，未认领的归创建人；
     * - status：M2 状态机 escalated/claimed 在新模型（委派转发 + 单归属人）下语义统一为 forwarded。
     * 包级可见供测试直接注入存量数据后验证映射。
     */
    void remapOwnership() {
        jdbc.update("UPDATE chat_session SET owner = COALESCE(claimed_by, created_by) WHERE owner IS NULL");
        jdbc.update("UPDATE chat_session SET status = 'forwarded' WHERE status IN ('escalated', 'claimed')");
    }

    /** 排在所有其他 ApplicationRunner 之前：先建表，后跑依赖表的启动逻辑 */
    @Override
    public int getOrder() {
        return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
    }

    private static final String[] DDL = {
            // 工单主表
            "CREATE TABLE IF NOT EXISTS ticket (" +
                    "uuid TEXT PRIMARY KEY," +
                    "number INTEGER NOT NULL," +
                    "name TEXT," +
                    "description_text TEXT," +
                    "status_category TEXT," +   // to_do / in_progress / done
                    "status_name TEXT," +
                    "priority TEXT," +
                    "assign_uuid TEXT," +
                    "assign_name TEXT," +
                    "owner_uuid TEXT," +
                    "owner_name TEXT," +
                    "customer_uuid TEXT," +     // ONES 自定义字段「客户（QDT）」_AST3JVZw
                    "customer_name TEXT," +
                    "create_time INTEGER," +    // Unix 毫秒
                    "deadline TEXT," +          // ONESDATE 格式：yyyy-MM-dd 或 null
                    "server_update_stamp INTEGER," +
                    "synced_at INTEGER)",       // 最近一次同步落库时间（毫秒）
            "CREATE INDEX IF NOT EXISTS idx_ticket_create_time ON ticket(create_time)",
            "CREATE INDEX IF NOT EXISTS idx_ticket_status_category ON ticket(status_category)",
            "CREATE INDEX IF NOT EXISTS idx_ticket_customer_name ON ticket(customer_name)",
            "CREATE INDEX IF NOT EXISTS idx_ticket_assign_uuid ON ticket(assign_uuid)",

            // 工单 × 产品线（ONES products 为多值）
            "CREATE TABLE IF NOT EXISTS ticket_product (" +
                    "ticket_uuid TEXT NOT NULL," +
                    "product_uuid TEXT," +
                    "product_name TEXT NOT NULL," +
                    "PRIMARY KEY (ticket_uuid, product_name))",
            "CREATE INDEX IF NOT EXISTS idx_ticket_product_name ON ticket_product(product_name)",

            // 工单 × 产品模块（ONES productModules 为多值）
            "CREATE TABLE IF NOT EXISTS ticket_module (" +
                    "ticket_uuid TEXT NOT NULL," +
                    "module_uuid TEXT," +
                    "module_name TEXT NOT NULL," +
                    "PRIMARY KEY (ticket_uuid, module_name))",
            "CREATE INDEX IF NOT EXISTS idx_ticket_module_name ON ticket_module(module_name)",

            // 工单 × 关注人（ONES watchers 为多值）
            "CREATE TABLE IF NOT EXISTS ticket_watcher (" +
                    "ticket_uuid TEXT NOT NULL," +
                    "watcher_uuid TEXT NOT NULL," +
                    "PRIMARY KEY (ticket_uuid, watcher_uuid))",
            "CREATE INDEX IF NOT EXISTS idx_ticket_watcher_uuid ON ticket_watcher(watcher_uuid)",

            // 评论（ONES messages 接口 type=discussion）
            "CREATE TABLE IF NOT EXISTS ticket_comment (" +
                    "uuid TEXT PRIMARY KEY," +
                    "ticket_uuid TEXT NOT NULL," +
                    "from_uuid TEXT," +
                    "from_name TEXT," +
                    "send_time INTEGER," +
                    "text TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_ticket_comment_ticket ON ticket_comment(ticket_uuid)",
            "CREATE INDEX IF NOT EXISTS idx_ticket_comment_send_time ON ticket_comment(send_time)",

            // 流转/字段变更历史（ONES messages 接口 type=system）
            "CREATE TABLE IF NOT EXISTS ticket_history (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "ticket_uuid TEXT NOT NULL," +
                    "send_time INTEGER," +
                    "operator_uuid TEXT," +
                    "field_name TEXT," +
                    "old_value TEXT," +
                    "new_value TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_ticket_history_ticket ON ticket_history(ticket_uuid)",

            // 解决经验（AI 提炼产物；一工单一经验，UNIQUE 支撑重跑幂等）
            "CREATE TABLE IF NOT EXISTS insight (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "ticket_uuid TEXT NOT NULL UNIQUE," +
                    "customer_name TEXT," +
                    "product_name TEXT," +
                    "content_md TEXT," +
                    "model TEXT," +
                    "status TEXT," +            // done / failed
                    "created_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_insight_customer_name ON insight(customer_name)",
            "CREATE INDEX IF NOT EXISTS idx_insight_product_name ON insight(product_name)",

            // AI 分析报告（type：analysis = 一期手动报告，summary = 定时摘要，spec-phase2 §5）
            "CREATE TABLE IF NOT EXISTS ai_report (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "params_json TEXT," +       // 生成参数（时间范围/产品线/客户等）
                    "type TEXT NOT NULL DEFAULT 'analysis'," +
                    "status TEXT," +            // pending / running / done / failed
                    "content_md TEXT," +
                    "error TEXT," +             // 失败原因
                    "created_by TEXT," +
                    "created_at INTEGER," +
                    "finished_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_ai_report_status ON ai_report(status)",
            "CREATE INDEX IF NOT EXISTS idx_ai_report_created_at ON ai_report(created_at)",

            // 同步水位与状态（key-value）
            "CREATE TABLE IF NOT EXISTS sync_state (" +
                    "key TEXT PRIMARY KEY," +
                    "value TEXT)",

            // 同步日志（每次同步一条：全量/增量、触发方式、数量与成败）
            "CREATE TABLE IF NOT EXISTS sync_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "type TEXT," +              // full / incremental
                    "trigger_type TEXT," +      // manual / auto
                    "status TEXT," +            // running / done / failed
                    "started_at INTEGER," +
                    "finished_at INTEGER," +
                    "ticket_count INTEGER," +
                    "comment_count INTEGER," +
                    "history_count INTEGER," +
                    "error TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_sync_log_started_at ON sync_log(started_at)",

            // ONES 用户缓存（UUID → 姓名）
            "CREATE TABLE IF NOT EXISTS ones_user (" +
                    "uuid TEXT PRIMARY KEY," +
                    "name TEXT)",

            // 预修复单（spec-phase2 §3.5：代码分析/分支对比/排查指令文档）
            "CREATE TABLE IF NOT EXISTS pre_repair (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "ticket_uuid TEXT NOT NULL," +
                    "ticket_number INTEGER," +
                    "status TEXT NOT NULL," +           // pending / running / done / failed
                    "base_branch TEXT," +               // 对比基准分支（默认 /dev）
                    "compare_mode TEXT," +              // api / paste（GitLab 不可达时的降级）
                    "paste_commits TEXT," +             // 降级模式手动粘贴的 commit 列表
                    "content_md TEXT," +                // AI 产物正文
                    "error TEXT," +
                    "created_by TEXT," +
                    "created_at INTEGER," +
                    "finished_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_pre_repair_ticket ON pre_repair(ticket_uuid)",
            "CREATE INDEX IF NOT EXISTS idx_pre_repair_status ON pre_repair(status)",

            // 后台任务（AI 报告 / 经验提炼等长任务的执行与进度，spec D12：手动触发 + 页面轮询）
            "CREATE TABLE IF NOT EXISTS task (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "type TEXT NOT NULL," +             // 任务类型：ai_report / insight_batch / ...
                    "params_json TEXT," +               // 任务参数（JSON）
                    "status TEXT NOT NULL," +           // pending / running / done / failed
                    "progress INTEGER," +               // 0-100
                    "stage TEXT," +                     // 阶段文案（如「准备语料」「调用 AI」）
                    "error TEXT," +                     // 失败原因
                    "created_by TEXT," +
                    "created_at INTEGER," +
                    "finished_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_task_status ON task(status)",
            "CREATE INDEX IF NOT EXISTS idx_task_created_at ON task(created_at)",

            // 工单问答会话（spec-phase2 §4.3；updated_at 供列表排序。
            // kind 为智能支持 m1 会话类型列（qa/support）；status/ticket_number 为智能支持
            // m2 状态机与工单回填列；owner/group_id 为优化轮新增：会话当前归属人（写操作
            // 独占者，创建即 owner=created_by，转派后改指向新归属人）与转派项目组 id。
            // customer_name 为优化轮 task 6 新增：新建支持会话绑定的客户（AI 排查锁定），
            // 存量会话为 NULL（ask 链路回退提问文本提取）。
            // claimed_by 为 M2 认领模式遗留列，仅存量数据迁移读取，不再写入）
            "CREATE TABLE IF NOT EXISTS chat_session (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "title TEXT," +
                    "created_by TEXT," +
                    "created_at INTEGER," +
                    "updated_at INTEGER," +
                    "kind TEXT DEFAULT 'qa'," +           // 会话类型：qa（工单问答）/ support（智能支持）
                    "status TEXT DEFAULT 'open'," +       // 会话状态：open / forwarded / resolved
                    "claimed_by TEXT," +                  // M2 认领模式遗留列（仅存量迁移读取）
                    "ticket_number TEXT," +               // 回填关联的工单号
                    "owner TEXT," +                       // 会话当前归属人（写操作独占者）
                    "group_id TEXT," +                    // 转派给项目组时记录的组 id
                    "customer_name TEXT)",                // 绑定客户（新建支持会话必填，AI 排查锁定）
            "CREATE INDEX IF NOT EXISTS idx_chat_session_updated ON chat_session(updated_at)",

            // 工单问答消息（多轮持久化；refs_json 为引用工单 uuid 列表 JSON；
            // ask_id 为智能支持 m2 新增：assistant 消息关联 support_ask.id，mark 精确映射用）
            "CREATE TABLE IF NOT EXISTS chat_message (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER NOT NULL," +
                    "role TEXT NOT NULL," +             // user / assistant
                    "content_md TEXT," +
                    "refs_json TEXT," +
                    "attachments_json TEXT," +
                    "ask_id INTEGER," +
                    "created_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_chat_message_session ON chat_message(session_id)",

            // 工单语义检索向量（issue 27）：float[] 按 BLOB 存，model+dims 记录嵌入模型，
            // 模型或维度不一致时重嵌；量级小，检索时内存暴力余弦
            "CREATE TABLE IF NOT EXISTS ticket_embedding (" +
                    "ticket_uuid TEXT PRIMARY KEY," +
                    "model TEXT NOT NULL," +
                    "dims INTEGER NOT NULL," +
                    "vector BLOB NOT NULL," +
                    "embedded_at INTEGER)",

            // 智能支持问答记录（spec-smart-support-m1：一次问答一条，含工具调用与执行追踪）
            "CREATE TABLE IF NOT EXISTS support_ask (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER," +       // 关联 chat_session.id，可空（无会话直接提问）
                    "user TEXT," +
                    "question TEXT," +
                    "answer TEXT," +
                    "tool_calls TEXT," +          // 工具调用 JSON（工具名 + 参数）
                    "tool_trace_json TEXT," +     // 工具执行追踪 JSON（结果/耗时）
                    "elapsed_ms INTEGER," +
                    "ok INTEGER," +               // 是否成功：1 / 0
                    "note TEXT," +
                    "mark TEXT," +
                    "created_at INTEGER," +
                    // 以下为 M3 统计看板新增列（存量库由 migrate() probe-ALTER 补齐）
                    "customer TEXT," +            // 提问时锁定的客户名
                    "ai_rounds INTEGER," +        // agent 工具调用轮数
                    "ai_failed INTEGER," +        // 失败轮数
                    "input_tokens INTEGER," +     // 输入 token 消耗
                    "output_tokens INTEGER)",     // 输出 token 消耗
            "CREATE INDEX IF NOT EXISTS idx_support_ask_session ON support_ask(session_id)",
            "CREATE INDEX IF NOT EXISTS idx_support_ask_created ON support_ask(created_at)",

            // M3 统计看板：提问命中产品线逐行落表，供 SQL GROUP BY 分布聚合
            "CREATE TABLE IF NOT EXISTS support_ask_product (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "ask_id INTEGER NOT NULL," +  // 关联 support_ask.id
                    "product TEXT)",              // 产品线名称
            "CREATE INDEX IF NOT EXISTS idx_support_ask_product ON support_ask_product(ask_id)",
            "CREATE INDEX IF NOT EXISTS idx_support_ask_product_name ON support_ask_product(product)",

            // M3 统计看板：热门问题主题（AI 聚类）结果（spec-smart-support-m3 task 5）。
            // 每次重跑插新行（历史留痕），读取取最新一行；clusters_json 为
            // [{"topic":"主题","count":N,"askIds":[...]}]（askId 均已校验真实存在）
            "CREATE TABLE IF NOT EXISTS support_topic_cluster (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "days INTEGER," +               // 语料时间窗口（天）
                    "corpus_count INTEGER," +       // 参与聚类的语料行数（上限 1500）
                    "clusters_json TEXT," +         // 聚类结果 JSON
                    "updated_by TEXT," +            // 触发人账号
                    "updated_at INTEGER)",          // 落库时间（Unix 毫秒）
            "CREATE INDEX IF NOT EXISTS idx_support_topic_cluster_updated ON support_topic_cluster(updated_at)",

            // 智能支持知识手册（按 scope 维度存储的运维手册/排查指引内容）
            "CREATE TABLE IF NOT EXISTS playbook (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "scope_type TEXT," +
                    "scope_key TEXT," +
                    "content TEXT," +
                    "updated_by TEXT," +
                    "updated_at INTEGER)",

            // 排查知识库（智能支持 m2）：问答终态 AI 提炼（source=session）与手动增编
            // （source=manual）共用的知识条目；updated_at 供列表排序
            "CREATE TABLE IF NOT EXISTS knowledge (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER," +         // 来源支持会话 id（手动新增可不关联，存 NULL）
                    "title TEXT," +
                    "content_md TEXT," +
                    "source TEXT," +                // session = AI 提炼 / manual = 手动增编
                    "created_by TEXT," +
                    "created_at INTEGER," +
                    "updated_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_knowledge_session ON knowledge(session_id)",

            // 排查中间证据缓存（智能支持优化轮 task 3）：agent 中断时暂存的中间记录，
            // 会话维度取最新一条，TTL 24 小时（created_at 判过期），收口成功后删除
            "CREATE TABLE IF NOT EXISTS ask_evidence (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER NOT NULL," +
                    "content_md TEXT," +
                    "created_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_ask_evidence_session ON ask_evidence(session_id)",

            // 登录账号 → 姓名映射（智能支持优化轮 task 5）：AuthService 登录成功后 upsert，
            // 各端展示点（sessions/messages/knowledge 等）凭账号查姓名输出 *_name 字段
            "CREATE TABLE IF NOT EXISTS user_name (" +
                    "user TEXT PRIMARY KEY," +
                    "name TEXT," +
                    "updated_at INTEGER)",

            // ========== 用户体系（三期 Task 1）==========
            // 本地用户表：account 为主键；password_hash 为 BCrypt 哈希，NULL 表示
            // 不可本地登录（Jenkins 同源账号，登录走 Jenkins 认证自动建号通道）；
            // role_key 关联 role.role_key（逻辑外键）；jenkins_bound=1 表示 Jenkins
            // 认证通道自动建号的账号；disabled=1 表示禁用（登录与权限一律拦截）
            "CREATE TABLE IF NOT EXISTS odyssey_user (" +
                    "account TEXT PRIMARY KEY," +
                    "password_hash TEXT," +
                    "name TEXT," +
                    "role_key TEXT NOT NULL DEFAULT 'member'," +
                    "jenkins_bound INTEGER DEFAULT 0," +
                    "disabled INTEGER DEFAULT 0," +
                    "created_at INTEGER)",

            // 角色表：三内置角色（built_in=1）启动时初始化，业务自建角色 built_in=0 可删
            "CREATE TABLE IF NOT EXISTS role (" +
                    "role_key TEXT PRIMARY KEY," +
                    "name TEXT," +
                    "built_in INTEGER DEFAULT 0)",

            // 角色 × 权限点（页面级 key，清单见 security/PermissionRegistry）：
            // super_admin 的权限集恒为全部（代码写死），不落库不参与本表
            "CREATE TABLE IF NOT EXISTS role_permission (" +
                    "role_key TEXT," +
                    "permission_key TEXT," +
                    "PRIMARY KEY (role_key, permission_key))",

            // ========== 转派追踪（三期 forward-trace Task 1）==========
            // 转派链日志：每次成功转派一条（含转给个人、转给项目组、转回提交者）。
            // from_user = 发起转派的当前归属人；to_user = 实际接管账号（组转派记优先接收人，
            // 与 to_group_id 同时存）；to_group_id = 组转派的组 id（个人转派为 NULL）。
            // 可见性口径：canRead = owner ∪ created_by ∪ 本表出现过的账号（转派链历史参与人）
            "CREATE TABLE IF NOT EXISTS session_forward_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "session_id INTEGER NOT NULL," +
                    "from_user TEXT NOT NULL," +
                    "to_user TEXT," +
                    "to_group_id INTEGER," +
                    "created_at INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_forward_log_session ON session_forward_log(session_id)"
    };
}
