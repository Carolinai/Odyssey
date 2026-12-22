package com.wms.analyzer.domain;

import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.Table;
import javax.persistence.Temporal;
import javax.persistence.TemporalType;

import lombok.Getter;
import lombok.Setter;

/**
 * 一个可用的 AI 模型接入配置（URL / 协议格式 / APIKey / 模型名）。
 */
@Getter
@Setter
@Entity
@Table(name = "t_ai_model")
public class AiModelConfig extends BaseEntity {

    private static final long serialVersionUID = 1L;

    /** 界面上显示的名字，例如 “DeepSeek-V3 官方”。 */
    @Column(nullable = false, length = 128)
    private String name;

    /** 服务地址，例如 https://api.deepseek.com 。是否带 /v1 由客户端按协议自动补全。 */
    @Column(nullable = false, length = 512)
    private String baseUrl;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ApiFormat apiFormat = ApiFormat.OPENAI;

    /** 模型名，例如 deepseek-chat / claude-sonnet-4-20250514 / gpt-4o。 */
    @Column(nullable = false, length = 128)
    private String modelName;

    @Column(length = 2048)
    private String apiKeyEnc;

    /**
     * 单次请求的最大输出 tokens。<b>留空（null）表示不写进内核覆盖层</b>，由内核按适配器默认值
     * 决定（当前是 32,768）。这里刻意不给默认值：写死一个数字会把回答截断在半句上，
     * 而"回答突然断掉"正是这类疑难的第一嫌疑，所以默认交出去，只在网关卡上限时才填。
     */
    private Integer maxTokens;

    /** 关闭后不出现在提问页面的模型下拉框中。 */
    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    @Column(nullable = false)
    private Boolean isDefault = Boolean.FALSE;

    @Temporal(TemporalType.TIMESTAMP)
    private Date lastTestTime;

    @Column(length = 512)
    private String lastTestResult;
}
