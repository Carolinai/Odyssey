package com.wms.analyzer.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.BizProject;

public interface BizProjectRepository extends JpaRepository<BizProject, Long> {

    Optional<BizProject> findByProjectKey(String projectKey);

    Optional<BizProject> findBySpaceKey(String spaceKey);

    List<BizProject> findAllByOrderBySortOrderAscIdAsc();

    List<BizProject> findByEnabledTrueOrderBySortOrderAscIdAsc();
}
