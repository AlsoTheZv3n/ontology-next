package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.files.DownloadLinks;
import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.files.FileStorage.StoredFile;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.charset.StandardCharsets;

/** Files behind a signed link. Needs no login, the link is the permission. */
@RestController
@RequiredArgsConstructor
public class DownloadController {

    private final DownloadLinks links;
    private final FileStorage files;

    @GetMapping("/api/v1/downloads/{token}")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable String token) {
        DownloadLinks.Target target = links.verify(token);
        return TenantContext.callAs(target.tenantId(), "system:download", () -> {
            StoredFile file = files.get(target.fileId());
            var content = files.open(target.fileId());
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(file.size())
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.name(), StandardCharsets.UTF_8).build().toString())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(content::transferTo);
        });
    }
}
