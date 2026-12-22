package com.wms.analyzer.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.GitProject;

public interface GitProjectRepository extends JpaRepository<GitProject, Long> {

    Optional<GitProject> findByProjectKey(String projectKey);

    List<GitProject> findAllByOrderBySortOrderAscIdAsc();
}
