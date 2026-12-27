package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.medical.MedicalData;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Whether the workspace accepts clinical data, see docs/adr/0005-medical-data.md. */
@RestController
@RequestMapping("/api/v1/settings/medical-data")
@RequiredArgsConstructor
public class MedicalDataController {

    public record Setting(MedicalData.Policy policy) {}

    /** @param syntheticOnly the owner declares that no data of real people is in the workspace */
    public record Declaration(boolean syntheticOnly) {}

    private final MedicalData medical;

    @GetMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public Setting get() {
        return new Setting(medical.policy());
    }

    @PutMapping
    @PreAuthorize("hasAuthority('tenant:manage')")
    public Setting declare(@RequestBody Declaration body) {
        return new Setting(medical.declare(body.syntheticOnly()));
    }
}
