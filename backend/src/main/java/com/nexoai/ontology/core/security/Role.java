package com.nexoai.ontology.core.security;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import static com.nexoai.ontology.core.security.Permission.*;

/** Roles of a tenant. Each one includes the permissions of the role below it. See docs/permissions.md. */
public enum Role {
    VIEWER(null, SCHEMA_READ, OBJECTS_READ, ACTIONS_READ, REPORTS_READ, WORKFLOWS_READ, CONNECTORS_READ, QUALITY_READ),
    MEMBER(VIEWER, OBJECTS_WRITE, ACTIONS_EXECUTE, AGENT_USE, COMMENTS_WRITE, REPORTS_WRITE, COHORTS_RUN),
    ADMIN(MEMBER, SCHEMA_WRITE, OBJECTS_DELETE, ACTIONS_APPROVE, ACTIONS_MANAGE, WORKFLOWS_MANAGE,
            CONNECTORS_MANAGE, QUALITY_MANAGE, AUDIT_READ, EXPORT_RUN, COHORTS_MEMBERS, API_KEYS_MANAGE, USERS_MANAGE),
    OWNER(ADMIN, PRIVACY_MANAGE, ACCESS_LOG_READ, TENANT_MANAGE);

    private final Set<Permission> permissions;

    Role(Role base, Permission... own) {
        EnumSet<Permission> all = EnumSet.noneOf(Permission.class);
        if (base != null) all.addAll(base.permissions);
        Collections.addAll(all, own);
        this.permissions = Collections.unmodifiableSet(all);
    }

    public Set<Permission> permissions() {
        return permissions;
    }
}
