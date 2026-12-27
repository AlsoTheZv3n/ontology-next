package com.nexoai.ontology.security;

import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.Role;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.graphql.data.method.annotation.BatchMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Keeps the rule "every handler states its permission" and docs/permissions.md true. */
class PermissionMatrixTest {

    /** Handlers that are reachable without login on purpose. */
    private static final Set<String> PUBLIC = Set.of("AuthController", "OAuthCallbackController", "DownloadController");
    private static final Pattern AUTHORITY = Pattern.compile("hasAuthority\\('([^']+)'\\)");

    private static List<Method> handlers() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<Method> handlers = new ArrayList<>();
        for (var candidate : scanner.findCandidateComponents("com.nexoai.ontology")) {
            for (Method m : Class.forName(candidate.getBeanClassName()).getDeclaredMethods()) {
                if (AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class)
                        || AnnotatedElementUtils.hasAnnotation(m, SchemaMapping.class)
                        || AnnotatedElementUtils.hasAnnotation(m, BatchMapping.class)) handlers.add(m);
            }
        }
        return handlers;
    }

    private static PreAuthorize rule(Method handler) {
        PreAuthorize own = handler.getAnnotation(PreAuthorize.class);
        return own != null ? own : handler.getDeclaringClass().getAnnotation(PreAuthorize.class);
    }

    @Test
    void every_handler_states_a_known_permission() throws Exception {
        List<Method> handlers = handlers();
        assertThat(handlers).hasSizeGreaterThan(80);
        List<String> problems = new ArrayList<>();
        for (Method m : handlers) {
            String name = m.getDeclaringClass().getSimpleName() + "." + m.getName();
            if (PUBLIC.contains(m.getDeclaringClass().getSimpleName())) continue;
            PreAuthorize rule = rule(m);
            if (rule == null) {
                problems.add(name + " has no @PreAuthorize");
                continue;
            }
            var matcher = AUTHORITY.matcher(rule.value());
            while (matcher.find()) {
                String value = matcher.group(1);
                if (Permission.of(value).isEmpty() && !value.equals(Permission.PLATFORM_ADMIN)) {
                    problems.add(name + " uses the unknown permission " + value);
                }
            }
        }
        assertThat(problems).isEmpty();
    }

    @Test
    void the_documented_matrix_matches_the_roles() throws Exception {
        String doc = Files.readString(Path.of("..", "docs", "permissions.md"));
        for (Permission p : Permission.values()) {
            StringBuilder row = new StringBuilder("| `" + p.value() + "` |");
            for (Role role : Role.values()) row.append(role.permissions().contains(p) ? " ✓ |" : " |");
            assertThat(doc).contains(row);
        }
    }
}
