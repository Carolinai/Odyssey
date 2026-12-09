package com.wms.analyzer.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Table;
import javax.persistence.UniqueConstraint;

import lombok.Getter;
import lombok.Setter;

/**
 * 项目 ↔ 仓库绑定：某个业务项目用到了哪个代码仓库、允许在哪些分支上提问。
 *
 * <p>{@link #allowedBranches} 用换行或逗号分隔。用户进入项目后，分支下拉里<b>只会出现这里列出的分支</b>，
 * 避免有人在无关分支上提问得出错误结论。留空表示该项目暂未绑定任何分支，此时不允许提问。
 */
@Getter
@Setter
@Entity
@Table(name = "t_project_repo", uniqueConstraints = @UniqueConstraint(
        name = "uk_project_repo", columnNames = {"projectId", "repoKey"}))
public class ProjectRepo extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false)
    private Long projectId;

    /** 指向 {@link GitProject#getProjectKey()}（仓库注册表里的稳定标识）。 */
    @Column(nullable = false, length = 32)
    private String repoKey;

    /** 允许提问的分支清单，换行或逗号分隔。 */
    @Column(length = 4000)
    private String allowedBranches;

    /** 用户没显式选分支时默认用的那个（必须是 allowedBranches 里的一项）。 */
    @Column(length = 255)
    private String defaultBranch;

    @Column(nullable = false)
    private Integer sortOrder = 0;
}
