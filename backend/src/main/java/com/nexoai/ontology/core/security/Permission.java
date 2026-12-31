package com.nexoai.ontology.core.security;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Everything a credential can be allowed to do. The value is used as authority in
 * {@code @PreAuthorize}, as scope of an API key, and in the user interface.
 */
public enum Permission {
    SCHEMA_READ("schema:read"),
    SCHEMA_WRITE("schema:write"),
    OBJECTS_READ("objects:read"),
    OBJECTS_WRITE("objects:write"),
    OBJECTS_DELETE("objects:delete"),
    ACTIONS_READ("actions:read"),
    ACTIONS_EXECUTE("actions:execute"),
    ACTIONS_APPROVE("actions:approve"),
    ACTIONS_MANAGE("actions:manage"),
    AGENT_USE("agent:use"),
    COMMENTS_WRITE("comments:write"),
    REPORTS_READ("reports:read"),
    REPORTS_WRITE("reports:write"),
    WORKFLOWS_READ("workflows:read"),
    WORKFLOWS_MANAGE("workflows:manage"),
    CONNECTORS_READ("connectors:read"),
    CONNECTORS_MANAGE("connectors:manage"),
    QUALITY_READ("quality:read"),
    QUALITY_MANAGE("quality:manage"),
    AUDIT_READ("audit:read"),
    COHORTS_RUN("cohorts:run"),
    COHORTS_MEMBERS("cohorts:members"),
    EXPORT_RUN("export:run"),
    API_KEYS_MANAGE("api-keys:manage"),
    USERS_MANAGE("users:manage"),
    PRIVACY_MANAGE("privacy:manage"),
    ACCESS_LOG_READ("access-log:read"),
    TENANT_MANAGE("tenant:manage");

    /** Authority of platform operators. Not a tenant permission: no role and no key can have it. */
    public static final String PLATFORM_ADMIN = "platform:admin";

    /** Authority of the metrics scraper. */
    public static final String METRICS_READ = "metrics:read";

    private static final Map<String, Permission> BY_VALUE =
            Arrays.stream(values()).collect(Collectors.toMap(Permission::value, Function.identity()));

    private final String value;

    Permission(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static Optional<Permission> of(String value) {
        return Optional.ofNullable(BY_VALUE.get(value));
    }
}
