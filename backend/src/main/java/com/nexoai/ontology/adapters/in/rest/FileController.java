package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.files.FileStorage.StoredFile;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** Uploads for CSV data sources. */
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
public class FileController {

    private final FileStorage files;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public StoredFile upload(@RequestPart("file") MultipartFile file) throws IOException {
        try (var content = file.getInputStream()) {
            return files.upload(file.getOriginalFilename(), file.getContentType(), content);
        }
    }

    @GetMapping
    @PreAuthorize("hasAuthority('connectors:manage')")
    public List<StoredFile> list() {
        return files.list(FileStorage.Purpose.UPLOAD);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public StoredFile get(@PathVariable UUID id) {
        return files.get(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public void delete(@PathVariable UUID id) {
        files.delete(id);
    }
}
