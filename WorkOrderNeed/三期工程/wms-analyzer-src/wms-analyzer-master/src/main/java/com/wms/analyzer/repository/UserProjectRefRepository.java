package com.wms.analyzer.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.wms.analyzer.domain.UserProjectRef;

public interface UserProjectRefRepository extends JpaRepository<UserProjectRef, Long> {

    List<UserProjectRef> findByUserId(Long userId);

    List<UserProjectRef> findByProjectId(Long projectId);

    List<UserProjectRef> findByUserIdIn(Collection<Long> userIds);

    void deleteByUserId(Long userId);

    void deleteByProjectId(Long projectId);

    /** 只解除「某个用户 ↔ 某个项目」这一条绑定，其他项目的绑定不受影响。 */
    void deleteByUserIdAndProjectId(Long userId, Long projectId);
}
