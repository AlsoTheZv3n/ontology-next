package com.nexoai.ontology.core.functions;

import com.nexoai.ontology.core.expression.Expression;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Functions of the workspace. */
@Repository
@RequiredArgsConstructor
class FunctionStore {

    private final JdbcTemplate jdbc;

    private static final RowMapper<FunctionService.Function> ROW = (rs, i) -> new FunctionService.Function(rs.getString("name"), rs.getString("description"), List.of((String[]) rs.getArray("parameters").getArray()),
            rs.getString("expression"), rs.getString("updated_by"), rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    List<FunctionService.Function> all() {
        return jdbc.query("SELECT * FROM functions ORDER BY name", ROW);
    }

    Optional<FunctionService.Function> find(String name) {
        return jdbc.query("SELECT * FROM functions WHERE name = ?", ROW, name).stream().findFirst();
    }

    /** What formulas can call. */
    Map<String, Expression.Custom> custom() {
        Map<String, Expression.Custom> custom = new HashMap<>();
        all().forEach(f -> custom.put(f.name(), new Expression.Custom(f.name(), f.parameters(), Expression.parse(f.expression()))));
        return custom;
    }

    void save(String name, String description, List<String> parameters, String expression, String user, Instant now) {
        jdbc.update("""
                INSERT INTO functions (name, description, parameters, expression, updated_by, updated_at) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, name) DO UPDATE SET description = excluded.description, parameters = excluded.parameters, expression = excluded.expression,
                                                            updated_by = excluded.updated_by, updated_at = excluded.updated_at
                """, name, description, parameters.toArray(String[]::new), expression, user, now.atOffset(java.time.ZoneOffset.UTC));
    }

    void delete(String name) {
        jdbc.update("DELETE FROM functions WHERE name = ?", name);
    }

    /** Names of workflows with a step that calls the function. */
    List<String> workflows(String function) {
        return jdbc.queryForList("SELECT name FROM workflows WHERE jsonb_path_exists(steps, '$.** ? (@.type == \"FUNCTION\" && @.function == $f)', jsonb_build_object('f', ?::text)) ORDER BY name", String.class, function);
    }
}
