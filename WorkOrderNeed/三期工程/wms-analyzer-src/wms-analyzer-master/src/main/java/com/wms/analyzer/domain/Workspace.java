package com.wms.analyzer.domain;

import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Table;
import javax.persistence.Temporal;
import javax.persistence.TemporalType;
import javax.persistence.UniqueConstraint;

import lombok.Getter;
import lombok.Setter;

/**
 * 项目共享空间中的某一个仓库的代码副本登记信息。
 *
 * <p>空间是<b>按项目复用</b>的：目录名由 {@link BizProject#getSpaceKey()} 派生
 * （{@code data/workspaces/{spaceKey}/{repoKey}}），绑定到这个项目的所有同事共用同一份代码，
 * 因此空间数量上界 = 项目数 × 该项目绑定的仓库数，不再随人数增长。
 *
 * <p>并发：同一项目里可以多人同时提问（只读）；只有会改写这份副本的动作（切分支 / 拉取代码 / 清理删目录）
 * 才需要独占并给提问让路，见 {@code docs/adr/0003-concurrent-readonly-asks.md}。
 */
@Getter
@Setter
@Entity
@Table(name = "t_workspace", uniqueConstraints = @UniqueConstraint(
        name = "uk_workspace_project_repo", columnNames = {"projectId", "repoKey"}))
public class Workspace extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 所属业务项目。 */
    @Column(nullable = false)
    private Long projectId;

    /** 项目共享空间的目录名，等于 {@link BizProject#getSpaceKey()}。 */
    @Column(nullable = false, length = 96)
    private String workspaceKey;

    /** 仓库标识，等于 {@link GitProject#getProjectKey()}。 */
    @Column(nullable = false, length = 32)
    private String repoKey;

    /** 工作副本的绝对路径。 */
    @Column(nullable = false, length = 1024)
    private String path;

    /** 当前检出的分支。 */
    @Column(length = 255)
    private String branch;

    /** READY / SYNCING / ERROR。 */
    @Column(length = 32)
    private String status = "READY";

    @Column(length = 1024)
    private String statusMessage;

    /** 磁盘占用（字节），用于配额与 LRU 淘汰。 */
    private Long sizeBytes = 0L;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;

    @Temporal(TemporalType.TIMESTAMP)
    private Date updatedAt;

    /** 最近一次被访问时间 —— TTL 与 LRU 都依据它。 */
    @Temporal(TemporalType.TIMESTAMP)
    private Date lastAccessAt;

    private Long accessCount = 0L;
}
