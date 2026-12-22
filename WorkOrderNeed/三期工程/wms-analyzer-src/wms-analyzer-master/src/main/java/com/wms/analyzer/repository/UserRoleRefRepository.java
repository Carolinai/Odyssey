package com.wms.analyzer.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.UserRoleRef;

public interface UserRoleRefRepository extends JpaRepository<UserRoleRef, Long> {

    List<UserRoleRef> findByUserId(Long userId);

    List<UserRoleRef> findByUserIdIn(Collection<Long> userIds);

    List<UserRoleRef> findByRoleId(Long roleId);

    void deleteByUserId(Long userId);
}
