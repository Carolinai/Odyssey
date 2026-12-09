package com.wms.analyzer.repository;

import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import com.wms.analyzer.domain.ChatMessage;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    List<ChatMessage> findBySessionIdOrderByIdAsc(Long sessionId);

    List<ChatMessage> findTop40BySessionIdOrderByIdDesc(Long sessionId);

    /**
     * 按会话取最近若干条（倒序）。
     *
     * <p>它替代 {@link #findBySessionIdOrderByIdAsc(Long)} 用在组装上下文的地方：
     * 那张表是库里最大的（content 上限 400 万字符），而且一次提问只需要最近几轮，
     * 把整个会话读出来再丢掉 90% 是纯浪费，并且随会话长度线性变差。
     */
    List<ChatMessage> findBySessionIdOrderByIdDesc(Long sessionId, Pageable pageable);

    @Transactional
    void deleteBySessionId(Long sessionId);
}
