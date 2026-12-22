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
 * 提问时上传的日志文件。只作为分析素材落盘，不参与任何代码仓库操作。
 */
@Getter
@Setter
@Entity
@Table(name = "t_attachment")
public class Attachment extends BaseEntity {

    private static final long serialVersionUID = 1L;

    @Column(nullable = false)
    private Long sessionId;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 512)
    private String fileName;

    @Column(nullable = false, length = 1024)
    private String storedPath;

    private Long sizeBytes = 0L;

    /** 解析出的字符数（超长会被截断后再交给模型）。 */
    private Long chars = 0L;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;

    /**
     * 这份日志是否已被审计记录引用（真的跟着某次提问进过模型的上下文）。
     *
     * <p>置位之后不再参与任何自动清理，也不随会话 / 项目删除：审计行是永久保留的底账，
     * 而审计详情里挂着它的下载入口（见 {@code AuditController}），文件被清掉那条记录就永远补不回来。
     * 旧记录的这一列是 {@code NULL}，一律当 {@code false} 处理（{@code Boolean.TRUE.equals}）。
     */
    private Boolean pinned = Boolean.FALSE;
}
