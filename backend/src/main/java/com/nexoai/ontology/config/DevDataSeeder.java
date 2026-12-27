package com.nexoai.ontology.config;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.identity.AuthService;
import com.nexoai.ontology.core.identity.TenantService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** A workspace to log in to during local development. The credentials are documented in the README. */
@Component
@Profile("dev")
@RequiredArgsConstructor
@Slf4j
public class DevDataSeeder {

    static final String WORKSPACE = "demo";
    static final String EMAIL = "admin@demo.nexo.ai";
    static final String PASSWORD = "local-development-only";

    private final TenantService tenants;
    private final AuthService auth;

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        if (tenants.activeBySlug(WORKSPACE).isPresent()) return;
        try {
            auth.register(WORKSPACE, "Demo", EMAIL, PASSWORD);
            log.info("Created workspace '{}' with login {}", WORKSPACE, EMAIL);
        } catch (OntologyException e) {
            log.warn("Demo workspace not created: {}", e.getMessage());
        }
    }
}
