package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.cdc.DeadLetters;
import com.nexoai.ontology.core.cdc.DeadLetters.DeadLetter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Change events that could not be applied: look at them, apply them again, or give them up. */
@RestController
@RequestMapping("/api/v1/cdc/dlq")
@RequiredArgsConstructor
public class CdcDlqController {

    private final DeadLetters deadLetters;
    private final ObjectReader reader;

    @GetMapping
    @PreAuthorize("hasAuthority('connectors:manage')")
    public List<DeadLetter> list(@RequestParam(defaultValue = "100") int limit) {
        return reader.raw("failed events", deadLetters.list(limit), DeadLetter::id);
    }

    @PostMapping("/{id}/replay")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public void replay(@PathVariable UUID id) {
        deadLetters.replay(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public void discard(@PathVariable UUID id) {
        deadLetters.discard(id);
    }
}
