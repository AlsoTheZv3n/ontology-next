package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.identity.UserStore.Purpose;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.Role;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * User management inside a tenant. Only owners can create, change or remove owners, and the last
 * active owner stays.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class UserService {

    private static final Duration INVITATION_LIFETIME = Duration.ofDays(7);
    private static final Duration RESET_LIFETIME = Duration.ofHours(24);

    private final UserStore users;
    private final RefreshTokens refreshTokens;
    private final PasswordEncoder passwords;
    private final AuditEventService audit;

    /** A one-time token to hand to the person; the server only keeps its hash. */
    public record IssuedToken(String email, String token, OffsetDateTime expiresAt) {}

    public record OpenInvitation(UUID id, String email, Role role, String invitedBy, OffsetDateTime expiresAt) {}

    @Transactional(readOnly = true)
    public List<UserAccount> list() {
        return users.all();
    }

    @Transactional(readOnly = true)
    public UserAccount get(UUID id) {
        return users.byId(id);
    }

    @Transactional(readOnly = true)
    public List<OpenInvitation> invitations() {
        return users.openInvitations().stream()
                .map(i -> new OpenInvitation(i.id(), i.email(), i.role(), i.createdBy(), i.expiresAt())).toList();
    }

    public IssuedToken invite(String email, Role role) {
        requireOwnerFor(role);
        return issueInvitation(email, role);
    }

    /** First owner of a workspace that a platform administrator created. */
    public IssuedToken inviteFirstOwner(String email) {
        return issueInvitation(email, Role.OWNER);
    }

    private IssuedToken issueInvitation(String email, Role role) {
        String address = AuthService.normalize(email);
        if (users.byEmail(address).isPresent()) {
            throw new OntologyException(ErrorCode.CONFLICT, "This user already exists");
        }
        OffsetDateTime expires = OffsetDateTime.now().plus(INVITATION_LIFETIME);
        String token = users.issue(Purpose.INVITATION, address, role, expires);
        audit.record("SECURITY", "USER_INVITED", "user", null, Map.of("email", address, "role", role));
        return new IssuedToken(address, token, expires);
    }

    public void withdrawInvitation(UUID id) {
        if (!users.withdrawInvitation(id)) throw OntologyException.notFound("Invitation", id);
        audit.record("SECURITY", "INVITATION_WITHDRAWN", "invitation", id, Map.of());
    }

    public UserAccount changeRole(UUID id, Role role) {
        UserAccount user = users.byId(id);
        if (user.role() == role) return user;
        requireOwnerFor(role);
        requireOwnerFor(user.role());
        keepAnOwner(user);
        users.updateRole(id, role);
        audit.record("SECURITY", "ROLE_CHANGED", "user", id, Map.of("from", user.role(), "to", role));
        return users.byId(id);
    }

    public UserAccount setActive(UUID id, boolean active) {
        UserAccount user = users.byId(id);
        if (user.active() == active) return user;
        requireOwnerFor(user.role());
        if (!active) {
            keepAnOwner(user);
            refreshTokens.revokeAll(id);
        }
        users.updateActive(id, active);
        audit.record("SECURITY", active ? "USER_ACTIVATED" : "USER_DEACTIVATED", "user", id, Map.of());
        return users.byId(id);
    }

    public IssuedToken startPasswordReset(UUID id) {
        UserAccount user = users.byId(id);
        requireOwnerFor(user.role());
        OffsetDateTime expires = OffsetDateTime.now().plus(RESET_LIFETIME);
        String token = users.issue(Purpose.PASSWORD_RESET, user.email(), null, expires);
        audit.record("SECURITY", "PASSWORD_RESET_ISSUED", "user", id, Map.of());
        return new IssuedToken(user.email(), token, expires);
    }

    /** Changes the caller's own password and ends all of their sessions. */
    public void changeOwnPassword(String current, String replacement) {
        CurrentUser me = CurrentUser.requirePerson();
        String hash = users.passwordHash(me.id()).orElseThrow(() -> OntologyException.notFound("User", me.id()));
        if (!passwords.matches(current, hash)) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The current password is wrong");
        }
        PasswordPolicy.check(replacement, me.name());
        users.updatePassword(me.id(), passwords.encode(replacement));
        refreshTokens.revokeAll(me.id());
        audit.record("SECURITY", "PASSWORD_CHANGED", "user", me.id(), Map.of());
    }

    /** Deletes the account and its sessions, as opposed to deactivating it. */
    public void removeAccount(UUID id) {
        UserAccount user = users.byId(id);
        keepAnOwner(user);
        users.delete(id);
    }

    private static void requireOwnerFor(Role role) {
        if (role == Role.OWNER) CurrentUser.requirePermission(Permission.TENANT_MANAGE);
    }

    private void keepAnOwner(UserAccount user) {
        if (user.role() == Role.OWNER && user.active() && users.activeOwnersForUpdate() <= 1) {
            throw new OntologyException(ErrorCode.CONFLICT, "The workspace needs at least one active owner");
        }
    }
}
