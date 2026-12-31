package com.nexoai.ontology.core.tenant;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Tenant and actor of the current unit of work, bound to the thread.
 *
 * Requests get it from their credential, asynchronous tasks inherit it from the caller, and
 * scheduled jobs enter it per row with {@link #callAs}. There is no default tenant: code that
 * needs one and has none fails.
 */
public final class TenantContext {

    /** Never the id of a tenant. The database maps a missing session setting to the same value. */
    public static final UUID NO_TENANT = new UUID(0L, 0L);

    public static final String ANONYMOUS = "anonymous";

    /** Immutable state of a thread, to hand over to another one. */
    public record Snapshot(UUID tenantId, String user, String role) {
        private static final Snapshot EMPTY = new Snapshot(null, null, null);
    }

    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    private TenantContext() {}

    public static Snapshot capture() {
        Snapshot s = CURRENT.get();
        return s != null ? s : Snapshot.EMPTY;
    }

    public static void restore(Snapshot snapshot) {
        if (snapshot == null || snapshot.equals(Snapshot.EMPTY)) CURRENT.remove();
        else CURRENT.set(snapshot);
    }

    public static void set(UUID tenantId, String user, String role) {
        restore(new Snapshot(tenantId, user, role));
    }

    /** The current tenant. Fails when there is none. */
    public static UUID getTenantId() {
        UUID id = capture().tenantId();
        if (id == null) throw new IllegalStateException("No tenant in the current context");
        return id;
    }

    public static UUID getTenantIdOrNull() {
        return capture().tenantId();
    }

    public static String getCurrentUser() {
        String user = capture().user();
        return user != null ? user : ANONYMOUS;
    }

    public static String getCurrentRole() {
        return capture().role();
    }

    /** Runs work for a tenant and puts the previous context back afterwards. */
    public static <T> T callAs(UUID tenantId, String actor, Supplier<T> work) {
        Snapshot previous = capture();
        set(tenantId, actor, "SYSTEM");
        try {
            return work.get();
        } finally {
            restore(previous);
        }
    }

    public static void runAs(UUID tenantId, String actor, Runnable work) {
        callAs(tenantId, actor, () -> {
            work.run();
            return null;
        });
    }

    public static void clear() {
        CURRENT.remove();
    }
}
