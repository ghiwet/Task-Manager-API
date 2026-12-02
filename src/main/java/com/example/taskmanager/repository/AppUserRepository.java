package com.example.taskmanager.repository;

import com.example.taskmanager.model.AppUser;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
// Declared queries get a transaction too, so the tenant is bound (TenantTransactionManager).
@Transactional(readOnly = true)
public interface AppUserRepository extends JpaRepository<AppUser, Long> {
    Optional<AppUser> findByUsername(String username);

    // Compare-and-set for password changes: applies only if the hash is still the one the caller
    // verified, so a concurrent change can't be overwritten. Returns the number of rows updated.
    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AppUser u SET u.password = :newHash WHERE u.username = :username AND u.password = :verifiedHash")
    int updatePasswordIfUnchanged(@Param("username") String username, @Param("verifiedHash") String verifiedHash,
                                  @Param("newHash") String newHash);

    // Tenant-blind (V12 SECURITY DEFINER function); findByUsername only sees the caller's tenant.
    @Query(value = "SELECT username_taken(:username)", nativeQuery = true)
    boolean isUsernameTaken(String username);
}

