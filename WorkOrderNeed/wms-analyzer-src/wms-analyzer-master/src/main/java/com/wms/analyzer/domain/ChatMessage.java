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
 * 会话中的一条消息。toolTrace 里保存 Agent 调用过的只读工具轨迹，用于事后核查结论依据。
 *
 * <p>这里不用 {@code @Lob}：H2 下 {@code @Lob String} 会映射成 CLOB，
 * 脱离事务后再读容易踩到懒加载问题，直接用大 VARCHAR 更省心。
 *
 * <p>{@code session_id} 上必须有索引：这是库里最大的一张表，而读取几乎全是
 * "按会话取最近 N 条"，没有索引就是每次提问扫全表（{@code ddl-auto: update} 会在启动时建上）。
 */
@Getter
@Setter
@Entity
@Table(name = "t_chat_message", indexes = {
        @Index(name = "idx_chat_message_session", columnList = "sessionId")
})
public class ChatMessage extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false)
    private Long sessionId;

    /** user / assistant */
    @Column(nullable = false, length = 16)
    private String role;

    @Column(length = 4000000)
    private String content;

    /**
     * 干净回答：{@link #content} 里从第一个 Markdown 标题开始的那一段，过程叙述不在里面。
     *
     * <p>老数据没有这一列（为 null），页面与导出按 {@code content} 整段显示 —— 那是这次改造之前的
     * 唯一一份正文。新数据两列都写：{@code content} 留全文供折叠过程用，这一列给首屏回答、
     * 审计快照与导出。
     */
    @Column(length = 4000000)
    private String answer;

    /**
     * 用户点了停止、而且这一轮还没形成结论（模型一个字都没写出来）。
     *
     * <p>不用它表示"工作副本被切走"那类失败：失败有自己的说明消息，取消只是"人叫停了、
     * 这次没有回答"，两者在页面上要不要挂标注按钮不一样（取消的那次不挂）。
     */
    private Boolean cancelled;

    @Column(length = 1000000)
    private String reasoning;

    /** JSON 数组：本次回答调用过的工具与命令摘要。 */
    @Column(length = 1000000)
    private String toolTrace;

    @Column(length = 1024)
    private String branchSelection;

    private Long modelConfigId;

    @Column(length = 128)
    private String modelName;

    @Column(length = 32)
    private String thinkingLevel;

    private Integer promptTokens;

    private Integer completionTokens;

    private Long elapsedMs;

    /**
     * 非空表示这条回答是被检索预算"暂停"的，值是到点的那个上限（轮数 / 时长 / 检索次数）。
     *
     * <p>落库是为了刷新会话之后仍然点得到「继续查」：只记在内存里的话，用户一刷新按钮就没了，
     * 而预算到点通常意味着他已经等了十几分钟、多半离开过页面。
     */
    @Column(length = 32)
    private String pausedReason;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;
}
