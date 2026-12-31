package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.AccessChannel;
import com.nexoai.ontology.core.access.AccessLog;
import com.nexoai.ontology.core.access.AccessLog.Entry;
import com.nexoai.ontology.core.access.AccessLog.Filter;
import com.nexoai.ontology.core.access.AccessLog.Verification;
import com.nexoai.ontology.core.object.ObjectQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Who read which data about people, see docs/access-log.md. */
@RestController
@RequestMapping("/api/v1/access-log")
@PreAuthorize("hasAuthority('access-log:read')")
@RequiredArgsConstructor
public class AccessLogController {

    private final AccessLog log;
    private final ObjectQueryService queries;

    /**
     * @param objectId only access to this object, including access to everything of its type
     * @param related  also access to what is linked to it directly, such as the diagnoses of a patient
     * @param before   the {@code seq} of the last entry of the previous page
     */
    @GetMapping
    public List<Entry> read(@RequestParam(required = false) UUID objectId, @RequestParam(defaultValue = "false") boolean related, @RequestParam(required = false) String objectType,
                            @RequestParam(required = false) String actor, @RequestParam(required = false) AccessChannel channel, @RequestParam(required = false) OffsetDateTime from,
                            @RequestParam(required = false) OffsetDateTime to, @RequestParam(required = false) Long before, @RequestParam(defaultValue = "100") int limit) {
        List<UUID> objects = objectId == null ? null : related ? queries.neighbourhood(objectId) : List.of(objectId);
        return log.read(new Filter(objects, objectType, actor, channel, from == null ? null : from.toInstant(), to == null ? null : to.toInstant(), before), limit);
    }

    /** Recalculates every hash and tells whether an entry was changed or removed. */
    @GetMapping("/verification")
    public Verification verify() {
        return log.verify();
    }
}
