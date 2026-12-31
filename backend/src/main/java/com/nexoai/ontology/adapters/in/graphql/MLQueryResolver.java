package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.ml.PropertyExtractionService;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.List;
import java.util.Map;

@Controller
@RequiredArgsConstructor
public class MLQueryResolver {

    record SearchHit(ObjectView object, double similarity) {}

    private final ObjectReader reader;
    private final PropertyExtractionService extraction;

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public List<SearchHit> semanticSearch(@Argument String query, @Argument String objectType, @Argument Integer limit,
                                          @Argument Double minSimilarity) {
        return reader.similar(query, objectType, limit, minSimilarity).stream()
                .map(hit -> new SearchHit(ObjectView.of(hit.object()), hit.similarity())).toList();
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public Map<String, Object> extractProperties(@Argument String rawText, @Argument String targetObjectType) {
        return extraction.extractProperties(rawText, targetObjectType);
    }
}
