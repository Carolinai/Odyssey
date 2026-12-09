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
 * 使用者账号。登录需要用户名 + 口令，口令只存散列。
 *
 * <p>账号的权限来自角色（{@link UserRoleRef}），能进哪个项目来自绑定（{@link UserProjectRef}），
 * 这里只保存身份本身。新建账号由管理员设置初始口令并置 {@link #mustChangePassword}，
 * 本人首次登录必须先改掉它。
 */
@Getter
@Setter
@Entity
@Table(name = "t_app_user")
public class AppUser extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false, unique = true, length = 64)
    private String username;

    @Column(length = 64)
    private String displayName;

    /** 口令散列，格式见 {@code PasswordUtil}。 */
    @Column(length = 255)
    private String passwordHash;

    /** true 表示口令是管理员给的初始值，本人必须先改口令才能用其他功能。 */
    @Column(nullable = false)
    private Boolean mustChangePassword = Boolean.FALSE;

    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;

    @Temporal(TemporalType.TIMESTAMP)
    private Date lastLoginAt;

    @Temporal(TemporalType.TIMESTAMP)
    private Date lastPasswordChangeAt;

    private Long loginCount = 0L;
}
