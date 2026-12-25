package com.example.ratelimiter.api;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ApiTargetRepository extends JpaRepository<ApiTarget, Long> {

    List<ApiTarget> findAllByOrderByCreatedAtDesc();
}
