package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.notification.Notification;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.notification.Preference;
import com.nexoai.ontology.core.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Notifications of the user who is logged in. */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class NotificationController {

    public record SettingsRequest(@NotNull @Pattern(regexp = "en|de") String language, @NotNull @Size(max = 3) List<@NotNull Preference> channels) {}

    private final NotificationService notifications;

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public List<Notification> list(@RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "false") boolean unreadOnly) {
        return notifications.list(TenantContext.getCurrentUser(), unreadOnly, limit);
    }

    @PostMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("isAuthenticated()")
    public void markRead(@PathVariable UUID id) {
        notifications.markRead(TenantContext.getCurrentUser(), id);
    }

    @PostMapping("/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("isAuthenticated()")
    public void markAllRead() {
        notifications.markAllRead(TenantContext.getCurrentUser());
    }

    @GetMapping("/settings")
    @PreAuthorize("isAuthenticated()")
    public NotificationService.Settings settings() {
        return notifications.settings(TenantContext.getCurrentUser());
    }

    @PutMapping("/settings")
    @PreAuthorize("isAuthenticated()")
    public NotificationService.Settings save(@Valid @RequestBody SettingsRequest r) {
        return notifications.saveSettings(TenantContext.getCurrentUser(), r.language(), r.channels());
    }
}
