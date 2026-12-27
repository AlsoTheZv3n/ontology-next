package com.nexoai.ontology.config;

import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;

@Configuration
@EnableAsync
@EnableScheduling
public class AsyncConfig {

    /** Replaced in tests that let time pass. */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /** Hands tenant and authentication of the caller to every task on a Spring executor. */
    @Bean
    public TaskDecorator contextPropagatingTaskDecorator() {
        return task -> {
            TenantContext.Snapshot tenant = TenantContext.capture();
            SecurityContext security = SecurityContextHolder.getContext();
            return () -> {
                TenantContext.restore(tenant);
                SecurityContextHolder.setContext(security);
                try {
                    task.run();
                } finally {
                    TenantContext.clear();
                    SecurityContextHolder.clearContext();
                }
            };
        };
    }
}
