package com.example.taskmanager.repository;

import com.example.taskmanager.model.Task;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
// Declared queries get a transaction too, so the tenant is bound (TenantTransactionManager).
@Transactional(readOnly = true)
public interface TaskRepository extends JpaRepository<Task, Long> {
    Page<Task> findByOwner(String owner, Pageable pageable);
    Optional<Task> findByIdAndOwner(Long id, String owner);
}