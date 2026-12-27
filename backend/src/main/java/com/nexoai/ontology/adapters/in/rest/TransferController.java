package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.files.DownloadLinks;
import com.nexoai.ontology.core.transfer.Transfer;
import com.nexoai.ontology.core.transfer.TransferService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Exports and imports of the workspace's data. */
@RestController
@RequestMapping("/api/v1/data")
@RequiredArgsConstructor
public class TransferController {

    /** @param parts leave out for everything */
    public record ExportRequest(List<Transfer.Part> parts) {}

    public record ImportRequest(@NotNull UUID fileId) {}

    private final TransferService transfers;

    @PostMapping("/exports")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('export:run')")
    public Transfer export(@RequestBody(required = false) ExportRequest r) {
        return transfers.export(r == null ? null : r.parts());
    }

    /** The file has to be uploaded to /api/v1/files before. */
    @PostMapping("/imports")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('tenant:manage')")
    public Transfer importFile(@Valid @RequestBody ImportRequest r) {
        return transfers.importFile(r.fileId());
    }

    @GetMapping("/transfers")
    @PreAuthorize("hasAuthority('export:run')")
    public List<Transfer> list() {
        return transfers.recent();
    }

    @GetMapping("/transfers/{id}")
    @PreAuthorize("hasAuthority('export:run')")
    public Transfer get(@PathVariable UUID id) {
        return transfers.get(id);
    }

    /** An address that works without login for ten minutes. */
    @PostMapping("/transfers/{id}/download-link")
    @PreAuthorize("hasAuthority('export:run')")
    public DownloadLinks.Link downloadLink(@PathVariable UUID id) {
        return transfers.downloadLink(id);
    }
}
