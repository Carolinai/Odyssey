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
 * 业务项目：用户登录后选择进入的那个「项目」。
 *
 * <p>一个项目下可以绑定多个代码仓库（见 {@link ProjectRepo}），每个仓库各自绑定允许的分支；
 * 项目同时对应磁盘上的<b>一份共享空间</b>（{@link #spaceKey}），绑定该项目的同事共用它，
 * 不再按人复制代码，空间数量上界从「用户×仓库」降到「项目」。
 */
@Getter
@Setter
@Entity
@Table(name = "t_biz_project")
public class BizProject extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 稳定标识，例如 wms-prod、wms-uat，用于界面展示与日志。 */
    @Column(nullable = false, unique = true, length = 64)
    private String projectKey;

    @Column(nullable = false, length = 96)
    private String displayName;

    @Column(length = 512)
    private String description;

    /** 共享空间的目录名（data/workspaces/{spaceKey}/...），创建后不再变动。 */
    @Column(nullable = false, unique = true, length = 96)
    private String spaceKey;

    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    @Column(nullable = false)
    private Integer sortOrder = 0;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;

    @Temporal(TemporalType.TIMESTAMP)
    private Date updatedAt;
}
