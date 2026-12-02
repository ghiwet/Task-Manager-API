package com.example.taskmanager.service;

import com.example.taskmanager.audit.AuditAction;
import com.example.taskmanager.audit.AuditService;
import com.example.taskmanager.dto.UserUpdateDto;
import com.example.taskmanager.enumration.Role;
import com.example.taskmanager.exception.AppUserNotFoundException;
import com.example.taskmanager.exception.CurrentPasswordMismatchException;
import com.example.taskmanager.model.AppUser;
import com.example.taskmanager.repository.AppUserRepository;
import com.example.taskmanager.security.PasswordChangeAttemptLimiter;
import com.example.taskmanager.tenant.TenantContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;

@Service
public class AppUserService implements UserDetailsService {

    static final String USERNAME_TAKEN = "Username already taken";

    private final AppUserRepository userRepository;

    private final PasswordEncoder passwordEncoder;

    private final AuditService auditService;

    private final PasswordChangeAttemptLimiter attemptLimiter;

    private final TransactionTemplate transactionTemplate;

    public AppUserService(AppUserRepository userRepository, PasswordEncoder passwordEncoder, AuditService auditService,
                          PasswordChangeAttemptLimiter attemptLimiter, TransactionTemplate transactionTemplate) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.attemptLimiter = attemptLimiter;
        this.transactionTemplate = transactionTemplate;
    }

    // Load user for authentication
    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        AppUser user = userRepository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));

        List<SimpleGrantedAuthority> authorities = user.getRoles().stream()
                .map(role -> new SimpleGrantedAuthority(role.name()))
                .toList();

        return new org.springframework.security.core.userdetails.User(
                user.getUsername(),
                user.getPassword(),
                authorities
        );
    }

    public AppUser findUserByUserName(String userName) {
        return userRepository.findByUsername(userName).orElse(null);
    }

    /**
     * Registers a user in the caller's tenant (taken from the token, never the request). Usernames are global, so the existence check spans all
     * tenants, and a name taken in another tenant gets the same 409 as one taken in this tenant (threat
     * #13). A concurrent registration that slips past the check hits the UNIQUE constraint and gets the
     * same 409, not a 500.
     */
    public AppUser registerNewUser(AppUser newUser, String actingUser, boolean isAdmin) {
        // Accounts come from Keycloak-provisioned identities: a member registers only themselves,
        // so no one can plant extra accounts in their tenant; admins can provision others (threat #11).
        if (!isAdmin && !newUser.getUsername().equals(actingUser)) {
            throw new AccessDeniedException("Only an admin can register another user");
        }
        // Checked before hashing, so a taken name costs no bcrypt; a race past it hits UNIQUE below.
        if (userRepository.isUsernameTaken(newUser.getUsername())) {
            throw new IllegalStateException(USERNAME_TAKEN);
        }

        newUser.setPassword(passwordEncoder.encode(newUser.getPassword()));
        newUser.setTenantId(TenantContext.getTenantId());

        // Optionally assign default roles if none provided
        if (newUser.getRoles() == null || newUser.getRoles().isEmpty()) {
            newUser.setRoles(Set.of(Role.ROLE_USER));
        }

        try {
            return userRepository.saveAndFlush(newUser);
        } catch (DataIntegrityViolationException e) {
            if (userRepository.isUsernameTaken(newUser.getUsername())) {
                throw new IllegalStateException(USERNAME_TAKEN, e);
            }
            throw e;
        }
    }

    public List<AppUser> getAllUsers() {
        return userRepository.findAll();
    }

    /**
     * Updates a user's password: the user themselves (with their current password) or an admin
     * (audited, threat #12). Ownership is enforced here, not only in the controller (threat #10).
     *
     * <p>Not {@code @Transactional}, so no slow step holds a pooled connection: a self-service change
     * counts the attempt (Redis), checks the current password and hashes the new one outside any
     * transaction, then writes only if the stored hash is still the one it verified (compare-and-set),
     * so a concurrent change, such as an admin's reset, can't be overwritten. A rejected attempt is
     * audited in its own transaction.
     */
    public AppUser updateUser(String username, UserUpdateDto updates, String actingUser, boolean isAdmin) {
        if (!isAdmin && !actingUser.equals(username)) {
            throw new AccessDeniedException("Only the user or an admin can update this account");
        }
        // Only the password is updatable; roles are never bound from the body, so a user can't
        // grant themselves ROLE_ADMIN.
        if (updates.password() != null) {
            if (actingUser.equals(username)) {
                changeOwnPassword(username, updates);
            } else {
                resetPassword(username, updates.password());
            }
        }
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new AppUserNotFoundException("Username doesn't exist"));
    }

    private void changeOwnPassword(String username, UserUpdateDto updates) {
        attemptLimiter.acquireAttempt(username);
        String verifiedHash = userRepository.findByUsername(username)
                .orElseThrow(() -> new AppUserNotFoundException("Username doesn't exist"))
                .getPassword();
        if (updates.currentPassword() == null || !passwordEncoder.matches(updates.currentPassword(), verifiedHash)) {
            auditService.recordIndependently(AuditAction.PASSWORD_CHANGE_REJECTED, "user", username);
            throw new CurrentPasswordMismatchException();
        }
        attemptLimiter.reset(username);
        String newHash = passwordEncoder.encode(updates.password());
        Integer updated = transactionTemplate.execute(status ->
                userRepository.updatePasswordIfUnchanged(username, verifiedHash, newHash));
        if (updated == null || updated == 0) {
            // Changed since it was verified: the password the caller supplied is no longer current.
            throw new CurrentPasswordMismatchException();
        }
    }

    // An admin resetting someone else's password is audited in the same transaction.
    private void resetPassword(String username, String newPassword) {
        String newHash = passwordEncoder.encode(newPassword);
        transactionTemplate.executeWithoutResult(status -> {
            AppUser user = userRepository.findByUsername(username)
                    .orElseThrow(() -> new AppUserNotFoundException("Username doesn't exist"));
            user.setPassword(newHash);
            auditService.record(AuditAction.PASSWORD_RESET, "user", username);
            userRepository.save(user);
        });
    }

    @Transactional
    public void deleteUser(String username) {
        if (userRepository.findByUsername(username).isEmpty()) {
            throw new AppUserNotFoundException("Username doesn't exist");
        }
        AppUser existingUser = userRepository.findByUsername(username).get();
        auditService.record(AuditAction.USER_DELETED, "user", username);
        userRepository.delete(existingUser);
    }

    public PasswordEncoder passwordEncoder() {
        return passwordEncoder;
    }
}