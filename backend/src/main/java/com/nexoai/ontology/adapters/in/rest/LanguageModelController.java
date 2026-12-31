package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.llm.LlmGateway;
import com.nexoai.ontology.core.llm.LlmPolicy;
import com.nexoai.ontology.core.pseudonym.Pseudonymiser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Which language models may receive data of the workspace, see docs/language-models.md. */
@RestController
@RequestMapping("/api/v1/settings/language-models")
@RequiredArgsConstructor
public class LanguageModelController {

    /**
     * @param allowed     names of providers, or {@code local} for those that the operator runs; null for any
     * @param inUse       null if none of the configured ones is allowed
     * @param namesHidden whether values that name people are replaced before something is sent to {@code inUse}
     */
    public record Setting(List<String> allowed, LlmGateway.Info inUse, List<LlmGateway.Info> configured, boolean namesHidden) {}

    /** @param allowed null for the default */
    public record Choice(List<String> allowed) {}

    private final LlmPolicy policy;
    private final LlmGateway gateway;
    private final Pseudonymiser pseudonymiser;

    @GetMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public Setting get() {
        LlmGateway.Info inUse = gateway.info();
        return new Setting(policy.allowed(), inUse, gateway.configured(), inUse != null && !inUse.local() && pseudonymiser.needed());
    }

    @PutMapping
    @PreAuthorize("hasAuthority('tenant:manage')")
    public Setting allow(@RequestBody Choice body) {
        policy.allow(body.allowed());
        return get();
    }
}
