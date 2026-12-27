package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.object.ChangeListener;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Looks at objects again when they get a link that the match rules refer to: two persons can turn out to be one
 * only when both are known to work at the same company.
 */
@Component
@RequiredArgsConstructor
class RelatedObjects implements ChangeListener {

    private record Rule(String within, UUID typeId) {}

    private final SchemaCatalog schema;
    private final JobQueue jobs;
    private final JdbcTemplate jdbc;

    @Override
    public void linksChanged(List<LinkChange> changes) {
        String[] names = changes.stream().filter(LinkChange::created).map(LinkChange::linkType).distinct().toArray(String[]::new);
        if (names.length == 0) return;
        List<Rule> rules = jdbc.query("SELECT match_rules -> 'similarity' ->> 'within', id FROM object_types WHERE is_active AND match_rules -> 'similarity' ->> 'within' = ANY(?)",
                (rs, i) -> new Rule(rs.getString(1), rs.getObject(2, UUID.class)), (Object) names);
        for (Rule rule : rules) {
            LinkDefinition link = schema.link(rule.within());
            List<UUID> ids = changes.stream().filter(c -> c.created() && c.linkType().equals(rule.within()))
                    .map(c -> link.sourceTypeId().equals(rule.typeId()) ? c.sourceId() : c.targetId()).distinct().toList();
            jobs.enqueue(JobQueue.RESOLVE, Map.of("ids", ids));
        }
    }
}
