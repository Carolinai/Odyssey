package com.wms.analyzer.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Table;

import lombok.Getter;
import lombok.Setter;

/**
 * 系统级键值配置（例如是否允许上传日志、分析风格偏好等）。
 */
@Getter
@Setter
@Entity
@Table(name = "t_sys_config")
public class SysConfig extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false, unique = true, length = 128)
    private String configKey;

    @Column(length = 4000)
    private String configValue;

    @Column(length = 512)
    private String remark;
}
