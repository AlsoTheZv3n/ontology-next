package com.nexoai.ontology.core.security;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Principal of an authenticated request.
 *
 * @param id       user, API key or platform user
 * @param tenantId null for platform users
 * @param name     e-mail address, or {@code apikey:<name>}; this is what audit records show
 */
public record CurrentUser(UUID id, UUID tenantId, String name, Kind kind) {

    public enum Kind { USER, API_KEY, PLATFORM }

    public static CurrentUser require() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof CurrentUser user) return user;
        throw new AccessDeniedException("No authenticated user");
    }

    /** The user, when a person is acting. API keys have no profile, password or mailbox. */
    public static CurrentUser requirePerson() {
        CurrentUser user = require();
        if (user.kind() != Kind.USER) throw new AccessDeniedException("Only available to users");
        return user;
    }

    public static Set<String> permissions() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? Set.of()
                : auth.getAuthorities().stream().map(a -> a.getAuthority()).collect(Collectors.toSet());
    }

    public static boolean has(Permission permission) {
        return permissions().contains(permission.value());
    }

    public static void requirePermission(Permission permission) {
        if (!has(permission)) throw new AccessDeniedException("Missing permission " + permission.value());
    }
}
