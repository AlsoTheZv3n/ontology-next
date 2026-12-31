package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.security.Role;

import java.time.OffsetDateTime;
import java.util.UUID;

public record UserAccount(UUID id, String email, Role role, boolean active,
                          OffsetDateTime createdAt, OffsetDateTime lastLoginAt) {}
