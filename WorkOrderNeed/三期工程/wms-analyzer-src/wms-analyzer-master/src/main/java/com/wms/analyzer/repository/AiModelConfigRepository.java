package com.wms.analyzer.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.AiModelConfig;

public interface AiModelConfigRepository extends JpaRepository<AiModelConfig, Long> {

    List<AiModelConfig> findAllByOrderByIdAsc();

    List<AiModelConfig> findByEnabledTrueOrderByIdAsc();

    Optional<AiModelConfig> findFirstByIsDefaultTrueAndEnabledTrue();

    Optional<AiModelConfig> findFirstByIsDefaultTrue();
}
