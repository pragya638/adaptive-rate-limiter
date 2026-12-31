package com.example.ratelimiter.gateway.adaptive;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface GatewayDecisionLogRepository extends JpaRepository<GatewayDecisionLogEntity, Long> {

    List<GatewayDecisionLogEntity> findTop200ByOrderByIdDesc();

    List<GatewayDecisionLogEntity> findTop200ByTargetIdOrderByIdDesc(long targetId);

    List<GatewayDecisionLogEntity> findAllByOrderByIdAsc();
}
