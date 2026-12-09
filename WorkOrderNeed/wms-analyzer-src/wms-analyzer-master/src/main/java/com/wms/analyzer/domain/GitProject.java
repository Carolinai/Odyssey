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
 * 一个被纳管的 GitLab 项目（后端 / PC / PDA）。仓库地址与拉取账号在界面上可配置。
 */
@Getter
@Setter
@Entity
@Table(name = "t_git_project")
public class GitProject extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 稳定标识：backend / pc / pda。前端与工具调用都用它来指代项目。 */
    @Column(nullable = false, unique = true, length = 32)
    private String projectKey;

    @Column(nullable = false, length = 64)
    private String displayName;

    /** GitLab 仓库地址，例如 https://gitlab.example.com/group/wms-backend.git */
    @Column(length = 512)
    private String repoUrl;

    /** 统一虚拟拉取账号，例如 lihua。 */
    @Column(length = 128)
    private String username;

    /** 密码或 Personal Access Token（AES 加密存储）。 */
    @Column(length = 1024)
    private String passwordEnc;

    /** 默认分支，仅在仓库还没有本地镜像时使用。 */
    @Column(length = 255)
    private String defaultBranch;

    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    @Column(nullable = false)
    private Integer sortOrder = 0;

    @Temporal(TemporalType.TIMESTAMP)
    private Date lastSyncTime;

    @Column(length = 512)
    private String lastSyncMessage;

    /** 可选：只把这些目录纳入代码检索，逗号分隔；留空表示全仓库。 */
    @Column(length = 1024)
    private String includePaths;
}
