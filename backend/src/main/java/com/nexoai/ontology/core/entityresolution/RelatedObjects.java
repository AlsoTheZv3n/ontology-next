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

    private static final int MAX_CHECKED = 500;

    private record Rule(String within, UUID typeId) {}

    private final SchemaCatalog schema;
    private final JobQueue jobs;
    private final JdbcTemplate jdbc;

    @Override
    public void linksChanged(List<LinkChange> changes) {
        String[] names = changes.stream().filter(LinkChange::created).map(LinkChange::linkType).distinct().toArray(String[]::new);
        if (names.length == 0) return;
        for (Rule rule : rules("= ANY(?)", (Object) names)) {
            LinkDefinition link = schema.link(rule.within());
            List<UUID> ids = changes.stream().filter(c -> c.created() && c.linkType().equals(rule.within()))
                    .map(c -> link.sourceTypeId().equals(rule.typeId()) ? c.sourceId() : c.targetId()).distinct().toList();
            jobs.enqueue(JobQueue.RESOLVE, Map.of("ids", ids));
        }
    }

    /** After a merge, objects that led to two companies lead to the same one, without a new link. */
    void merged(UUID winner) {
        for (Rule rule : rules("IS NOT NULL")) {
            LinkDefinition link = schema.link(rule.within());
            boolean outgoing = link.sourceTypeId().equals(rule.typeId());
            List<UUID> ids = jdbc.queryForList("SELECT DISTINCT " + (outgoing ? "source_id" : "target_id") + " FROM object_links WHERE link_type_id = ? AND "
                    + (outgoing ? "target_id" : "source_id") + " = ? LIMIT " + MAX_CHECKED, UUID.class, link.id(), winner);
            if (ids.size() > 1) jobs.enqueue(JobQueue.RESOLVE, Map.of("ids", ids));
        }
    }

    private List<Rule> rules(String condition, Object... arguments) {
        return jdbc.query("SELECT match_rules -> 'similarity' ->> 'within', id FROM object_types WHERE is_active AND match_rules -> 'similarity' ->> 'within' " + condition,
                (rs, i) -> new Rule(rs.getString(1), rs.getObject(2, UUID.class)), arguments);
    }
}
