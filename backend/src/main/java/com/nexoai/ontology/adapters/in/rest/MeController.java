package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.gdpr.GdprErasureService;
import com.nexoai.ontology.core.identity.UserService;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.TokenService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** What concerns only the caller: identity, password, WebSocket ticket, erasure of own data. */
@RestController
@RequestMapping("/api/v1/me")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class MeController {

    static final String REQUIRED_CONFIRMATION = "DELETE MY DATA";

    private final GdprErasureService erasureService;
    private final UserService users;
    private final TokenService tokens;

    public record Me(CurrentUser user, Set<String> permissions) {}

    public record ChangePassword(@NotBlank String currentPassword, @NotBlank String newPassword) {}

    public record EraseRequest(String confirm) {}

    @GetMapping
    public Me me() {
        return new Me(CurrentUser.require(), new TreeSet<>(CurrentUser.permissions()));
    }

    @PostMapping("/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(@Valid @RequestBody ChangePassword body) {
        users.changeOwnPassword(body.currentPassword(), body.newPassword());
    }

    @PostMapping("/ws-ticket")
    public Map<String, String> webSocketTicket() {
        CurrentUser me = CurrentUser.require();
        return Map.of("ticket", tokens.webSocketTicket(me.id(), me.name(), me.tenantId()));
    }

    @GetMapping("/erase/dry-run")
    public GdprErasureService.Report dryRun() {
        return erasureService.preview(own(CurrentUser.requirePerson()));
    }

    /** Erases the caller's personal data and account. The phrase prevents doing it by a stray click. */
    @PostMapping("/erase")
    public GdprErasureService.Report eraseMe(@RequestBody(required = false) EraseRequest body) {
        if (body == null || !REQUIRED_CONFIRMATION.equals(body.confirm())) {
            throw new OntologyException("Confirm with {\"confirm\": \"" + REQUIRED_CONFIRMATION + "\"}");
        }
        CurrentUser me = CurrentUser.requirePerson();
        return erasureService.eraseSelf(me.id(), me.name());
    }

    private static GdprErasureService.Request own(CurrentUser me) {
        return new GdprErasureService.Request(List.of(me.name()), GdprErasureService.Mode.EXACT, null);
    }
}
