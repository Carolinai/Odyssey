package com.wms.analyzer.repository;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.Workspace;

public interface WorkspaceRepository extends JpaRepository<Workspace, Long> {

    Optional<Workspace> findByProjectIdAndRepoKey(Long projectId, String repoKey);

    List<Workspace> findByProjectId(Long projectId);

    List<Workspace> findByLastAccessAtBefore(Date time);

    List<Workspace> findAllByOrderByLastAccessAtAsc();

    void deleteByProjectId(Long projectId);
}
