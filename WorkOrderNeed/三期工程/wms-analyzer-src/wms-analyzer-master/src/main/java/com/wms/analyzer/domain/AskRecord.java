package com.wms.analyzer.domain;

import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Index;
import javax.persistence.Table;
import javax.persistence.Temporal;
import javax.persistence.TemporalType;

import lombok.Getter;
import lombok.Setter;

/**
 * 一次提问的统计记录（数据库里的结构化副本）。
 *
 * <p>为什么不直接从审计日志文件统计：文件是<b>追责用的原始底账</b>（一行一条、只有文本），
 * 按项目/按人做聚合要整目录扫描 + 逐行解析，查一年的量会慢到不能用。所以每次提问另外往这张表落一行，
 * 聚合走 SQL 索引；两者的字段口径一致，历史数据可以用「从审计日志导入」补进来（见 {@code AskStatsService}）。
 *
 * <p>写入必须"绝不失败"：统计写得再准，也不能因为它把用户的一次提问搞崩
 * （见 {@code AskStatsService#record} 的兜底）。
 */
@Getter
@Setter
@Entity
@Table(name = "t_ask_record", indexes = {
        // columnList 写的是**逻辑列名**：没写 @Column(name=...) 的属性，逻辑名就是属性名本身。
        // 踩过的两个坑（都是启动时抛 AnnotationException，整个 EntityManagerFactory 起不来）：
        //   columnList = "project_id"  → database column 'project_id' not found（物理名不认）
        //   columnList = "day"         → database column 'day' not found（该属性当时被 @Column(name="stat_day") 改了逻辑名）
        // 所以这里统一用属性名；物理列名由命名策略（camelCase → snake_case）从属性名推出来。
        @Index(name = "idx_ask_day", columnList = "askDay"),
        @Index(name = "idx_ask_project_day", columnList = "projectId,askDay"),
        @Index(name = "idx_ask_user_day", columnList = "userId,askDay"),
        // 页面上的标注按"这一问的回答消息"找回来（见 AskMarkService），这是唯一一次按它查
        @Index(name = "idx_ask_answer_msg", columnList = "answerMessageId")
})
public class AskRecord extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 提问时刻（精确到秒；从审计日志导入时也用它）。 */
    @Column(nullable = false)
    private Date createdAt;

    /**
     * 提问日期 {@code yyyy-MM-dd}（落库列名 {@code ask_day}）。
     *
     * <p>两处讲究：<br>
     * 1. 故意冗余出这一列：报表都是"按天/按范围"聚合，用它做等值比较和索引最省事，不用去数据库函数里转换时间。<br>
     * 2. 属性名不叫 {@code day}：那样物理列名就是 {@code day}，而 {@code DAY} 是 H2 2.x 的保留字，
     * 不加引号的 {@code day varchar(10)} 会让建表语句直接语法报错。叫 {@code askDay} 之后
     * 物理列名自然变成 {@code ask_day}，既不撞保留字，也不用再写 @Column(name=...) 去改逻辑名
     * （改了逻辑名就会和上面 @Index 的列名对不上）。
     */
    @Column(nullable = false, length = 10)
    private String askDay;

    private Long userId;

    /** 提问人显示名（快照：用户后来改名或停用，历史统计仍然对得上）。 */
    @Column(length = 64)
    private String userName;

    private Long projectId;

    @Column(length = 64)
    private String projectKey;

    @Column(length = 128)
    private String projectName;

    @Column(length = 64)
    private String sessionKey;

    /** 模型名 + 思考级别：用来回答"换模型/提档位之后用量怎么变"。 */
    @Column(length = 64)
    private String modelName;

    @Column(length = 16)
    private String thinkingLevel;

    /** 这次提问用的分支选择（JSON，形如 {"backend":"master"}）。 */
    @Column(length = 300)
    private String branches;

    /** 只读工具调用次数。 */
    private int toolCalls;

    /** 答案正文字符数。 */
    private int answerChars;

    /** 端到端耗时（毫秒）。 */
    private long elapsedMs;

    /** 是否拿到结论（失败也算一次提问，要能统计失败率）。 */
    private boolean ok;

    /** 失败原因 / 中止原因等补充说明。 */
    @Column(length = 300)
    private String note;

    /**
     * 提问原文（审计里那份永久底账的题面）。
     *
     * <p>存的是**用户框里那段字**，没有「（继续查）」前缀、也没有「[附件] xxx.log」尾巴 ——
     * 前缀与尾巴属于这一轮提问的上下文（在 {@code t_chat_message} 里那条用户消息上），
     * 不属于他问的那句话。所以这里比会话里那份短一点，这是有意的：下载出去的是"他问了什么"。
     *
     * <p>长度给到 2 万字（会话消息没有这个限制，审计文件那一格只留 4000 字）：
     * 它同时是**审计详情里下载问答的题面**。原先只有 500 字，是从"报表明细里能认出他问了什么"
     * 这个用途倒推的；但现场的问题里经常粘一大段报错日志或操作步骤，500 字会把后半段
     * （常常才是关键信息）切掉，下载出来就是一段断掉的问题。
     *
     * <p>放宽它**不影响历史导入判重**：{@code AskStatsService.dedupeKey} 用的是
     * 「分钟 + 人 + 会话 + 工具次数 + 耗时」，不含这一列；列表页那边自己会截断显示。
     */
    @Column(length = 20000)
    private String question;

    /**
     * 这一问的**干净回答**（审计里那份永久底账的答面）：有标题时从第一个 Markdown 标题开始
     * （没有标题时整段都是回答）；
     * 用户中止但已经写出结论的那次，前面会多一行「用户中止：以下是按已获得的证据收口的结论」。
     *
     * <p>为什么不回 {@code t_chat_message} 取：会话与消息按 {@code app.attachment.ttl-days}
     * （默认 7 天）被 {@code CleanupJob.purgeSessions} 连带删掉，而审计账与这张统计表是**永久保留**的 ——
     * 只存引用的话，"从审计里下载问答"在最需要它的那些历史记录上恰好什么都拿不到。
     * 所以这里存的是**快照**：提问收尾时那一份原文，与 {@code t_chat_message} 里那份从此各活各的
     * （用户后来删会话也不影响审计这一份）。取的是 {@code ChatMessage.answer}，
     * **不是整段 {@code content}**：审计里要能直接看结论，过程叙述（"我先查了…"）不该混进问答文件。
     *
     * <p>代价是同一份回答在库里存两遍（磁盘换"审计查得到"）。**只存回答、不存别的**：
     * 过程叙述、思考过程、工具轨迹那几份体积大、又不是"提问与回答"，不往这里搬。
     *
     * <p>失败 / 中止 / 空中止的提问这一列是空的（那时本来就没有回答），所以它同时是
     * "这一次有没有问答可下载"的判据 —— 页面据此决定给不给按钮。
     */
    @Column(length = 2000000)
    private String answerSnapshot;

    /**
     * 这一问的**回答消息** id（{@code t_chat_message.id}）。
     *
     * <p>页面上那排「已解决 / 未解决 / 不算问题」挂在回答下面，点的时候手上只有消息 id，
     * 靠这一列才找得回这次提问。<b>null = 标不了</b>：从审计日志导入的历史提问没有对应的消息，
     * 所以老数据只能看（按默认值算），不能改。
     */
    private Long answerMessageId;

    /**
     * 人工标注：{@link AskMark} 的 code，**null = 还没人标过**（报表按默认值兜底，见那边）。
     *
     * <p>列名刻意写成 {@code mark_status}：避开 {@code status} 这种"各处理解不同"的词 ——
     * 这里说的不是"这次提问成功还是失败"（那是 {@code ok} 列），而是"这件事解决了没有"。
     */
    @Column(name = "mark_status", length = 16)
    private String markStatus;

    /** 谁标的（显示名快照）：标注挂在"这一问"上，默认是发起提问的那个人自己标的。 */
    @Column(length = 64)
    private String markedByName;

    @Temporal(TemporalType.TIMESTAMP)
    private Date markedAt;

    /**
     * 这一轮实际读到的代码版本（形如 {@code backend=abc1234,pc=def5678}）。
     *
     * <p>审计文件那一行不含 commit（15/16 个字段的格式不动），只在这里留痕：
     * 事后复盘"当时读的是哪一版代码"靠它。老记录与从审计日志导入的行没有这个值（null）。
     */
    @Column(length = 300)
    private String commits;
}
