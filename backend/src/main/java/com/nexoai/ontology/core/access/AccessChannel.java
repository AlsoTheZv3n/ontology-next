package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.tenant.TenantContext;

import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** The way on which data leaves the application. */
public enum AccessChannel {
    /** A person in the user interface, or a program with a person's login. */
    UI,
    API_KEY,
    /** The agent, and through it the language model. */
    AGENT,
    /** A file. */
    EXPORT,
    SYSTEM;

    /** @param seen receives the type and the properties of every object that is read; null if nobody asks */
    record Current(AccessChannel channel, UUID session, BiConsumer<UUID, JsonNode> seen) {}

    private static final ThreadLocal<Current> CURRENT = new ThreadLocal<>();

    /**
     * Everything that {@code work} reads is read by the agent, on behalf of the current user.
     *
     * @param seen receives the type and the properties of every object that it reads
     */
    public static <T> T asAgent(UUID session, BiConsumer<UUID, JsonNode> seen, Supplier<T> work) {
        return as(new Current(AGENT, session, seen), work);
    }

    static void seen(UUID type, JsonNode properties) {
        Current current = CURRENT.get();
        if (current != null && current.seen() != null) current.seen().accept(type, properties);
    }

    /** Everything that {@code work} records goes into a file. */
    public static void asExport(Runnable work) {
        as(new Current(EXPORT, null, null), () -> {
            work.run();
            return null;
        });
    }

    private static <T> T as(Current current, Supplier<T> work) {
        Current before = CURRENT.get();
        CURRENT.set(current);
        try {
            return work.get();
        } finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    static Current current() {
        Current current = CURRENT.get();
        if (current != null) return current;
        String actor = TenantContext.getCurrentUser();
        return new Current(actor.startsWith("apikey:") ? API_KEY : actor.startsWith("system:") ? SYSTEM : UI, null, null);
    }
}
