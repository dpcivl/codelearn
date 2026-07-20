package com.codelearn.repository;

import com.codelearn.domain.LlmCallLog;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LlmCallLogRepository extends JpaRepository<LlmCallLog, Long> {
}
