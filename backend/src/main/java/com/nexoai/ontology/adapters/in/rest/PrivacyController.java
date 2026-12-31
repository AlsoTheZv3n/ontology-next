package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.gdpr.GdprErasureService;
import com.nexoai.ontology.core.gdpr.GdprErasureService.Mode;
import com.nexoai.ontology.core.gdpr.GdprErasureService.Report;
import com.nexoai.ontology.core.gdpr.GdprErasureService.Request;
import com.nexoai.ontology.core.vault.ResealJob;
import com.nexoai.ontology.core.vault.TenantKeys;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Requests of data subjects, and the keys with which their data is encrypted. For the owner of the workspace. */
@RestController
@RequestMapping("/api/v1/privacy")
@PreAuthorize("hasAuthority('privacy:manage')")
@RequiredArgsConstructor
public class PrivacyController {

    private final GdprErasureService erasure;
    private final TenantKeys keys;
    private final ResealJob reseal;

    /** @param mode EXACT (default) or PARTIAL */
    public record ErasureRequest(@NotEmpty List<String> identifiers, Mode mode, @Size(max = 500) String reason) {
        Request toRequest() {
            return new Request(identifiers, mode == null ? Mode.EXACT : mode, reason);
        }
    }

    /** Shows which objects and properties would be affected, without changing them. */
    @PostMapping("/erasure/preview")
    public Report preview(@Valid @RequestBody ErasureRequest body) {
        return erasure.preview(body.toRequest());
    }

    @PostMapping("/erasure")
    public Report erase(@Valid @RequestBody ErasureRequest body) {
        return erasure.erase(body.toRequest());
    }

    /** The keys of the workspace, newest first. The data is under the active one as soon as that has a {@code sweptAt}. */
    @GetMapping("/keys")
    public List<TenantKeys.Info> keys() {
        return keys.all();
    }

    /** Gives the workspace a new key. The data is encrypted again in the background and stays usable meanwhile. */
    @PostMapping("/keys")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public List<TenantKeys.Info> rotate() {
        reseal.rotate();
        return keys.all();
    }
}
