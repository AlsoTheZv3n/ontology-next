package com.nexoai.ontology.security;

import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.support.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Calls every REST and GraphQL handler as every role. A handler has to refuse the call if and only
 * if the role lacks the permission; what it does with the empty arguments does not matter here.
 */
class PermissionEnforcementIT extends IntegrationTest {

    private static final Pattern AUTHORITY = Pattern.compile("hasAuthority\\('([^']+)'\\)");

    @Autowired
    ApplicationContext context;

    private UUID tenantId;

    @BeforeEach
    void tenant() {
        tenantId = newTenant().id();
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void handlers_refuse_exactly_what_the_role_may_not_do(Role role) {
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (Object bean : context.getBeansWithAnnotation(Controller.class).values()) {
            Class<?> type = AopUtils.getTargetClass(bean);
            if (!type.getPackageName().startsWith("com.nexoai")) continue;
            for (Method handler : type.getDeclaredMethods()) {
                if (!AnnotatedElementUtils.hasAnnotation(handler, RequestMapping.class)
                        && !AnnotatedElementUtils.hasAnnotation(handler, SchemaMapping.class)) continue;
                PreAuthorize rule = AnnotatedElementUtils.findMergedAnnotation(handler, PreAuthorize.class);
                if (rule == null) rule = type.getAnnotation(PreAuthorize.class);
                var matcher = rule == null ? null : AUTHORITY.matcher(rule.value());
                if (matcher == null || !matcher.find()) continue;
                boolean allowed = Permission.of(matcher.group(1)).map(role.permissions()::contains).orElse(false);
                if (denied(bean, handler, role) == allowed) {
                    wrong.add(type.getSimpleName() + "." + handler.getName() + " as " + role);
                }
                checked++;
            }
        }
        assertThat(checked).isGreaterThan(80);
        assertThat(wrong).isEmpty();
    }

    private boolean denied(Object bean, Method handler, Role role) {
        TenantContext.set(tenantId, "someone@example.com", role.name());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new CurrentUser(UUID.randomUUID(), tenantId, "someone@example.com", CurrentUser.Kind.USER), null,
                AuthorityUtils.createAuthorityList(role.permissions().stream().map(Permission::value).toList())));
        Object[] arguments = new Object[handler.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            Class<?> type = handler.getParameterTypes()[i];
            if (type == int.class) arguments[i] = 1;
            if (type == boolean.class) arguments[i] = false;
            if (type == double.class) arguments[i] = 0.0;
        }
        try {
            handler.setAccessible(true);
            handler.invoke(bean, arguments);
            return false;
        } catch (InvocationTargetException e) {
            return e.getCause() instanceof AccessDeniedException;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
