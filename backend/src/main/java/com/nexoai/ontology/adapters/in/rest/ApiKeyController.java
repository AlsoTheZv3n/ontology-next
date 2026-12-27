package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.apikey.ApiKeyService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/api-keys")
@PreAuthorize("hasAuthority('api-keys:manage')")
@RequiredArgsConstructor
public class ApiKeyController {

    private final ApiKeyService apiKeys;

    public record CreateRequest(@NotBlank @Size(max = 255) String name, @NotEmpty List<String> scopes,
                                OffsetDateTime expiresAt) {}

    /** The secret is returned once and cannot be read again. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyService.CreatedKey create(@Valid @RequestBody CreateRequest body) {
        return apiKeys.create(body.name(), body.scopes(), body.expiresAt());
    }

    @GetMapping
    public List<ApiKeyService.ApiKey> list() {
        return apiKeys.list();
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable UUID id) {
        apiKeys.revoke(id);
    }
}
