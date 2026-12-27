package com.nexoai.ontology.core.transfer;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.files.DownloadLinks;
import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.transfer.Transfer.Kind;
import com.nexoai.ontology.core.transfer.Transfer.Part;
import com.nexoai.ontology.core.transfer.Transfer.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Exports and imports of a tenant's data. Both run in the background. */
@Service
@RequiredArgsConstructor
@Transactional
public class TransferService {

    private final TransferStore store;
    private final JobQueue jobs;
    private final FileStorage files;
    private final DownloadLinks links;
    private final AuditEventService audit;

    /** @param parts null for everything */
    public Transfer export(List<Part> parts) {
        List<Part> chosen = parts == null || parts.isEmpty() ? List.of(Part.values()) : List.copyOf(parts);
        UUID id = store.create(Kind.EXPORT, chosen, null);
        jobs.enqueue(ExportJob.TYPE, Map.of("transferId", id));
        audit.record("DATA", "EXPORT_STARTED", "transfer", id, Map.of("parts", chosen));
        return store.get(id);
    }

    /** @param fileId an uploaded export */
    public Transfer importFile(UUID fileId) {
        files.get(fileId);
        UUID id = store.create(Kind.IMPORT, List.of(), fileId);
        jobs.enqueue(ImportJob.TYPE, Map.of("transferId", id));
        audit.record("DATA", "IMPORT_STARTED", "transfer", id, Map.of("file", fileId));
        return store.get(id);
    }

    @Transactional(readOnly = true)
    public Transfer get(UUID id) {
        return store.get(id);
    }

    @Transactional(readOnly = true)
    public List<Transfer> recent() {
        return store.recent();
    }

    /** An address for the browser. Every one is recorded, since it gives access to all data. */
    public DownloadLinks.Link downloadLink(UUID id) {
        Transfer transfer = store.get(id);
        if (transfer.kind() != Kind.EXPORT || transfer.status() != Status.COMPLETED) {
            throw new OntologyException(ErrorCode.CONFLICT, "The export is not finished");
        }
        if (transfer.fileId() == null) throw new OntologyException(ErrorCode.NOT_FOUND, "The file of this export was deleted after its retention period");
        audit.record("DATA", "EXPORT_DOWNLOADED", "transfer", id, Map.of());
        return links.create(transfer.fileId());
    }
}
