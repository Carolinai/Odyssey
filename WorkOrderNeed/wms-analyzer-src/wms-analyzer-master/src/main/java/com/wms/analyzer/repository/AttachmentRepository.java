package com.wms.analyzer.repository;

import java.util.Date;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import com.wms.analyzer.domain.Attachment;

public interface AttachmentRepository extends JpaRepository<Attachment, Long> {

    List<Attachment> findBySessionIdOrderByIdAsc(Long sessionId);

    List<Attachment> findByCreatedAtBefore(Date time);

    /**
     * 整批删掉一个会话的附件行。
     *
     * <p><b>别在业务代码里调它</b>：它绕过 {@code AttachmentService} 里"被审计记录引用过的不删"
     * 这条判断（见 {@code AttachmentService.deleteBySession}），会把审计详情里还挂着下载入口的
     * 附件行删掉，留下一个点不动的死链。删除入口只有那两个 service 方法。
     */
    @Transactional
    void deleteBySessionId(Long sessionId);
}
