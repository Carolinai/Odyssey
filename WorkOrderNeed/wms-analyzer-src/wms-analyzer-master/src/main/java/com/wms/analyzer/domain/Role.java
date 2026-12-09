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
 * 角色。内置六个：系统管理员 / 项目经理 / 交付顾问 / 测试 / 产品经理 / 售后；管理员可以再自定义角色。
 *
 * <p>权限按 {@link #code} 推导，不引入可编辑的权限位矩阵：
 * <ul>
 *   <li>{@code SYSTEM_ADMIN} —— 系统管理员，用户 / 项目 / 角色 / 绑定全部可管；</li>
 *   <li>{@code PROJECT_MANAGER} —— 项目经理，可维护自己名下项目的允许分支；</li>
 *   <li>{@code TESTER} / {@code PRODUCT_MANAGER} / {@code AFTER_SALES} —— 测试 / 产品经理 / 售后：
 *       权限与交付顾问完全一致（不能建项目、不能管成员与分支），区别只在项目可见范围 ——
 *       这三类人负责所有项目，所以能进入<b>全部启用项目</b>，不需要逐个绑定
 *       （见 {@code AccountService.seesAllProjects}）；</li>
 *   <li>其他（含自定义角色）—— 普通使用者，只能提问、看自己的会话。</li>
 * </ul>
 */
@Getter
@Setter
@Entity
@Table(name = "t_role")
public class Role extends BaseEntity {

    private static final long serialVersionUID = 1L;

    public static final String SYSTEM_ADMIN = "SYSTEM_ADMIN";
    public static final String PROJECT_MANAGER = "PROJECT_MANAGER";
    public static final String DELIVERY_CONSULTANT = "DELIVERY_CONSULTANT";

    /** 测试：权限同交付顾问，但负责全部项目，可见/可进全部项目。 */
    public static final String TESTER = "TESTER";

    /** 产品经理：权限同交付顾问，但负责全部项目，可见/可进全部项目。 */
    public static final String PRODUCT_MANAGER = "PRODUCT_MANAGER";

    /** 售后：权限同交付顾问，但负责全部项目，可见/可进全部项目。 */
    public static final String AFTER_SALES = "AFTER_SALES";

    @Column(nullable = false, unique = true, length = 64)
    private String code;

    @Column(nullable = false, length = 64)
    private String name;

    /** 内置角色不允许删除、不允许改 code。 */
    @Column(nullable = false)
    private Boolean builtin = Boolean.FALSE;

    @Column(length = 255)
    private String description;

    @Column(nullable = false)
    private Integer sortOrder = 0;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;
}
