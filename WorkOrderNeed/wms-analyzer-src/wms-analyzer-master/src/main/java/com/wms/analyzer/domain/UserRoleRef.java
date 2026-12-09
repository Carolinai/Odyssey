package com.wms.analyzer.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Table;
import javax.persistence.UniqueConstraint;

import lombok.Getter;
import lombok.Setter;

/** 用户 ↔ 角色。一个用户可以同时是系统管理员和项目经理（取权限并集）。 */
@Getter
@Setter
@Entity
@Table(name = "t_user_role", uniqueConstraints = @UniqueConstraint(
        name = "uk_user_role", columnNames = {"userId", "roleId"}))
public class UserRoleRef extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private Long roleId;
}
