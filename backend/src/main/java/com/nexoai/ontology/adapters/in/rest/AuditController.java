package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.audit.AuditEvent;
import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.audit.AuditEventService.Filter;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Who did what in the workspace. For the next page, {@code to} is the time of the last event. */
@RestController
@RequestMapping("/api/v1/audit")
@RequiredArgsConstructor
public class AuditController {

    private final AuditEventService events;

    @GetMapping
    @PreAuthorize("hasAuthority('audit:read')")
    public List<AuditEvent> query(@RequestParam(required = false) String category, @RequestParam(required = false) String actor,
                                  @RequestParam(required = false) UUID resourceId, @RequestParam(required = false) OffsetDateTime from,
                                  @RequestParam(required = false) OffsetDateTime to, @RequestParam(defaultValue = "100") int limit) {
        return events.query(new Filter(category, actor, resourceId, from, to), limit);
    }

    @GetMapping("/export")
    @PreAuthorize("hasAuthority('audit:read')")
    public void export(@RequestParam(required = false) OffsetDateTime from, @RequestParam(required = false) OffsetDateTime to,
                       HttpServletResponse response) throws IOException {
        response.setContentType("text/csv");
        response.setCharacterEncoding(StandardCharsets.UTF_8);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"audit-events.csv\"");
        events.exportCsv(new Filter(null, null, null, from, to), response.getWriter());
    }
}
