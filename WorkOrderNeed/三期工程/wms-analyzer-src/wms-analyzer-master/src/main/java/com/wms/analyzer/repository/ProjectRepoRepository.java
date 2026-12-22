package com.wms.analyzer.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.ProjectRepo;

public interface ProjectRepoRepository extends JpaRepository<ProjectRepo, Long> {

    List<ProjectRepo> findByProjectIdOrderBySortOrderAscIdAsc(Long projectId);

    Optional<ProjectRepo> findByProjectIdAndRepoKey(Long projectId, String repoKey);

    List<ProjectRepo> findByRepoKey(String repoKey);

    void deleteByProjectId(Long projectId);
}
