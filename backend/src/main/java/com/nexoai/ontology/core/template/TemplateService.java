package com.nexoai.ontology.core.template;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.SchemaBundleService;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Lists and installs templates. */
@Service
public class TemplateService {

    /** @param installedVersion null if the template is not installed */
    public record Overview(String id, int version, String name, String description, String category, String icon, int objectTypes, int linkTypes,
                           int metrics, Integer installedVersion) {}

    /** @param created names of types, properties and link types; empty if everything was there */
    public record Installation(String id, int version, List<String> created) {}

    private final Map<String, Template> templates = new TreeMap<>();
    private final SchemaBundleService bundles;
    private final AuditEventService audit;
    private final JdbcTemplate jdbc;

    TemplateService(ObjectMapper mapper, ResourcePatternResolver resources, SchemaBundleService bundles, AuditEventService audit, JdbcTemplate jdbc) throws IOException {
        this.bundles = bundles;
        this.audit = audit;
        this.jdbc = jdbc;
        var reader = mapper.readerFor(Template.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);   // a typing mistake stops the start
        for (Resource file : resources.getResources("classpath:templates/*.json")) {
            try (InputStream in = file.getInputStream()) {
                Template template = reader.readValue(in);
                templates.put(template.id(), template);
            }
        }
    }

    @Transactional(readOnly = true)
    public List<Overview> all() {
        Map<String, Integer> installed = new HashMap<>();
        jdbc.query("SELECT template_id, version FROM installed_templates", rs -> {
            installed.put(rs.getString(1), rs.getInt(2));
        });
        return templates.values().stream().map(t -> new Overview(t.id(), t.version(), t.name(), t.description(), t.category(), t.icon(),
                t.schema().objectTypes().size(), t.schema().linkTypes().size(), t.schema().metrics().size(), installed.get(t.id()))).toList();
    }

    public Template get(String id) {
        Template template = templates.get(id);
        if (template == null) throw OntologyException.notFound("Template", id);
        return template;
    }

    /** Creates what is missing. Installing a template again changes nothing. */
    @Transactional
    public Installation install(String id) {
        Template template = get(id);
        List<String> created = bundles.install(template.schema()).created();
        jdbc.update("""
                INSERT INTO installed_templates (template_id, version, installed_by) VALUES (?, ?, ?)
                ON CONFLICT (tenant_id, template_id) DO UPDATE SET version = EXCLUDED.version, installed_by = EXCLUDED.installed_by, installed_at = now()
                 WHERE installed_templates.version <> EXCLUDED.version
                """, id, template.version(), TenantContext.getCurrentUser());
        if (!created.isEmpty()) audit.record("CONFIG", "TEMPLATE_INSTALLED", "template", null, Map.of("template", id, "version", template.version()));
        return new Installation(id, template.version(), created);
    }
}
