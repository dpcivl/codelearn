package com.codelearn.repository;

import com.codelearn.domain.Repository;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RepositoryRepository extends JpaRepository<Repository, Long> {
    Optional<Repository> findByIdentifier(String identifier);
}
