package com.wms.analyzer.repository;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.ChatSession;

public interface ChatSessionRepository extends JpaRepository<ChatSession, Long> {

    Optional<ChatSession> findBySessionKey(String sessionKey);

    List<ChatSession> findByUserIdAndProjectIdOrderByUpdatedAtDesc(Long userId, Long projectId);

    List<ChatSession> findByProjectId(Long projectId);

    List<ChatSession> findByUpdatedAtBefore(Date time);

    void deleteByProjectId(Long projectId);
}
