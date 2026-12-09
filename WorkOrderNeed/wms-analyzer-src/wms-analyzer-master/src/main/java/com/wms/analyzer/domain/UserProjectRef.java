package com.wms.analyzer.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Table;
import javax.persistence.UniqueConstraint;

import lombok.Getter;
import lombok.Setter;

/**
 * 用户 ↔ 业务项目。只有被绑定到某个项目的账号才能进入该项目提问。
 *
 * <p>系统管理员不受这张表限制，可以进入任意项目。
 */
@Getter
@Setter
@Entity
@Table(name = "t_user_project", uniqueConstraints = @UniqueConstraint(
        name = "uk_user_project", columnNames = {"userId", "projectId"}))
public class UserProjectRef extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private Long projectId;
}
