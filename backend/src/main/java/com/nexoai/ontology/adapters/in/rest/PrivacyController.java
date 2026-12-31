package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.gdpr.GdprErasureService;
import com.nexoai.ontology.core.gdpr.GdprErasureService.Mode;
import com.nexoai.ontology.core.gdpr.GdprErasureService.Report;
import com.nexoai.ontology.core.gdpr.GdprErasureService.Request;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Requests of data subjects, answered by the owner of the workspace. */
@RestController
@RequestMapping("/api/v1/privacy/erasure")
@PreAuthorize("hasAuthority('privacy:manage')")
@RequiredArgsConstructor
public class PrivacyController {

    private final GdprErasureService erasure;

    /** @param mode EXACT (default) or PARTIAL */
    public record ErasureRequest(@NotEmpty List<String> identifiers, Mode mode, @Size(max = 500) String reason) {
        Request toRequest() {
            return new Request(identifiers, mode == null ? Mode.EXACT : mode, reason);
        }
    }

    /** Shows which objects and properties would be affected, without changing them. */
    @PostMapping("/preview")
    public Report preview(@Valid @RequestBody ErasureRequest body) {
        return erasure.preview(body.toRequest());
    }

    @PostMapping
    public Report erase(@Valid @RequestBody ErasureRequest body) {
        return erasure.erase(body.toRequest());
    }
}
