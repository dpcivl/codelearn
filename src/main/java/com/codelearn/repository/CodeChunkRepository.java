package com.codelearn.repository;

import com.codelearn.domain.CodeChunk;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CodeChunkRepository extends JpaRepository<CodeChunk, Long> {
}
