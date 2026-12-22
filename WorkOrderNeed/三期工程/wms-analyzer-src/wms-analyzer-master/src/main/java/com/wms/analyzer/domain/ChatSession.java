package com.wms.analyzer.domain;

import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Table;
import javax.persistence.Temporal;
import javax.persistence.TemporalType;

import lombok.Getter;
import lombok.Setter;

/**
 * 一次咨询会话。会话里记录了当时三端各自选中的分支，保证跨天/跨浏览器都能复现同一份代码上下文。
 */
@Getter
@Setter
@Entity
@Table(name = "t_chat_session")
public class ChatSession extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false, unique = true, length = 64)
    private String sessionKey;

    @Column(nullable = false)
    private Long userId;

    /** 会话归属的业务项目：同一个人的会话按项目分开列，不会串台。 */
    private Long projectId;

    @Column(length = 255)
    private String title;

    /** JSON: {"backend":"master","pc":"dev","pda":"release/1.0"} */
    @Column(length = 1024)
    private String branchSelection;

    private Long modelConfigId;

    @Column(length = 32)
    private String thinkingLevel;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;

    @Temporal(TemporalType.TIMESTAMP)
    private Date updatedAt;

    @Column(length = 1000000)
    private String lastAnswer;
}
