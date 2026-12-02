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

import java.util.List;
import java.util.Set;

@Service
public class AppUserService implements UserDetailsService {

    static final String USERNAME_TAKEN = "Username already taken";

    private final AppUserRepository userRepository;

    private final PasswordEncoder passwordEncoder;

    private final AuditService auditService;

    private final PasswordChangeAttemptLimiter attemptLimiter;

    public AppUserService(AppUserRepository userRepository, PasswordEncoder passwordEncoder, AuditService auditService,
                          PasswordChangeAttemptLimiter attemptLimiter) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.attemptLimiter = attemptLimiter;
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

    @Transactional
    public AppUser updateUser(String username, UserUpdateDto updates, String actingUser, boolean isAdmin) {
        // Ownership is enforced here, not only in the controller (threat #10).
        if (!isAdmin && !actingUser.equals(username)) {
            throw new AccessDeniedException("Only the user or an admin can update this account");
        }
        AppUser existingUser = userRepository.findByUsername(username)
                .orElseThrow(() -> new AppUserNotFoundException("Username doesn't exist"));

        // Only the password is updatable; roles are never bound from the body, so a user
        // can't grant themselves ROLE_ADMIN.
        if (updates.password() != null) {
            // A stolen token alone must not be enough to take the account over (threat #12),
            // nor to guess the current password: misses are counted, locked out and audited.
            if (actingUser.equals(username)) {
                attemptLimiter.checkNotLocked(username);
                if (updates.currentPassword() == null
                        || !passwordEncoder.matches(updates.currentPassword(), existingUser.getPassword())) {
                    attemptLimiter.recordFailure(username);
                    auditService.recordIndependently(AuditAction.PASSWORD_CHANGE_REJECTED, "user", username);
                    throw new CurrentPasswordMismatchException();
                }
                attemptLimiter.reset(username);
            }
            existingUser.setPassword(passwordEncoder.encode(updates.password()));
            // Audit only the cross-user case: an admin resetting someone else's password.
            if (!actingUser.equals(username)) {
                auditService.record(AuditAction.PASSWORD_RESET, "user", username);
            }
        }
        return userRepository.save(existingUser);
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