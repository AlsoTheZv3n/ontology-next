package com.nexoai.ontology.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Rules about the source code that no compiler checks. */
class ArchitectureTest {

    private static final Path SOURCES = Path.of("src/main/java/com/nexoai/ontology");

    private static List<String> filesMatching(String pattern, String... except) throws IOException {
        return filesMatching(SOURCES, pattern, except);
    }

    private static List<String> filesMatching(Path folder, String pattern, String... except) throws IOException {
        Pattern p = Pattern.compile(pattern);
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(f -> f.toString().endsWith(".java")).filter(f -> {
                try {
                    return p.matcher(Files.readString(f)).find();
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).map(f -> f.getFileName().toString()).filter(name -> !List.of(except).contains(name)).toList();
        }
    }

    @Test
    void objects_and_types_are_never_loaded_as_a_whole_table() throws IOException {
        // Link types and data sources of a tenant are few; objects and object types are looked up by index
        assertThat(filesMatching("\\.findAll\\(\\)", "ConnectorService.java", "LinkTypePersistenceAdapter.java",
                "OntologyRegistryService.java")).isEmpty();
        assertThat(filesMatching("findByIsActiveTrue\\(\\)\\s*\\.stream\\(\\)\\s*\\.filter")).isEmpty();
    }

    @Test
    void objects_are_written_in_one_place() throws IOException {
        assertThat(filesMatching("(INSERT INTO|UPDATE|DELETE FROM) ontology_objects"))
                .containsExactlyInAnyOrder("ObjectWriter.java", "EmbeddingJob.java", "GdprErasureService.java");
        assertThat(filesMatching("(INSERT INTO|DELETE FROM|UPDATE) object_links")).containsExactly("LinkService.java");
    }

    /** What reads around ObjectReader is not in the access log. */
    @Test
    void data_of_objects_leaves_the_application_in_one_place() throws IOException {
        String readers = "private final (ObjectQueryService|SemanticSearchService|ObjectHistoryService|LineageService|Screener) ";
        for (String part : List.of("adapters/in", "core/agent")) {
            assertThat(filesMatching(SOURCES.resolve(part), readers)).as(part).allMatch(name -> name.equals("AccessLogController.java"));   // needs ids only
        }
        assertThat(filesMatching(SOURCES.resolve("adapters/in"), "private final ObjectStore ")).as("only to look at the type").containsExactly("LifecycleController.java");
    }

    @Test
    void addresses_of_tenants_are_only_contacted_through_the_outbound_client() throws IOException {
        assertThat(filesMatching("import (org\\.springframework\\.web\\.(client|reactive)|java\\.net\\.(Http)?URLConnection|java\\.sql\\.DriverManager)"))
                .isEmpty();
        assertThat(filesMatching("java\\.net\\.http\\.HttpClient")).allMatch(name -> List.of("HttpClientConfig.java",
                "LlmHttp.java", "LlmGateway.java", "AnthropicProvider.java", "OpenAiProvider.java", "OllamaProvider.java")
                .contains(name));
    }

    @Test
    void no_exception_disappears_without_a_word() throws IOException {
        // A statement, or at least a comment that says why nothing has to be done
        assertThat(filesMatching("catch\\s*\\([^)]*\\)\\s*\\{\\s*}")).isEmpty();
    }

    @Test
    void endpoints_have_typed_requests_and_responses() throws IOException {
        Pattern untyped = Pattern.compile("(@RequestBody|public)[^;{]*Map<String, ?(Object|\\?)");
        try (Stream<Path> files = Files.walk(SOURCES.resolve("adapters/in/rest"))) {
            for (Path file : files.filter(f -> f.toString().endsWith("Controller.java")).toList()) {
                assertThat(untyped.matcher(Files.readString(file)).find()).as(file.getFileName().toString()).isFalse();
            }
        }
    }
}
