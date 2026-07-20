package com.codelearn.repository;

import com.codelearn.domain.FileSummary;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FileSummaryRepository extends JpaRepository<FileSummary, Long> {
}
