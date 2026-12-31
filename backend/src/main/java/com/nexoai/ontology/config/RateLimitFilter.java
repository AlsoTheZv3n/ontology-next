package com.nexoai.ontology.config;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.ratelimit.RedisRateLimiter;
import com.nexoai.ontology.core.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Limits the requests of a tenant per minute, according to its plan. Runs after authentication. */
@Component
@RequiredArgsConstructor
class RateLimitFilter extends OncePerRequestFilter {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private record Plan(String name, int requestsPerMinute, Instant readAt) {}

    private final RedisRateLimiter limiter;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final ProblemWriter problems;
    /** Plans change rarely; reading them once a minute is enough. */
    private final Map<UUID, Plan> plans = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        UUID tenantId = TenantContext.getTenantIdOrNull();
        if (tenantId == null) {
            chain.doFilter(request, response);
            return;
        }
        Plan plan = plans.compute(tenantId, (id, known) ->
                known != null && known.readAt().plus(WINDOW).isAfter(Instant.now()) ? known : read(id));
        RedisRateLimiter.Outcome outcome = limiter.tryConsume("ratelimit:" + tenantId, plan.requestsPerMinute(), WINDOW);
        meters.counter("nexo.rate.limit.hits", "plan", plan.name(), "outcome", outcome.name().toLowerCase()).increment();
        if (outcome == RedisRateLimiter.Outcome.BLOCK) {
            response.setHeader("Retry-After", String.valueOf(WINDOW.toSeconds()));
            problems.write(response, ErrorCode.RATE_LIMITED,
                    "More than " + plan.requestsPerMinute() + " requests per minute. Try again later.");
            return;
        }
        chain.doFilter(request, response);
    }

    private Plan read(UUID tenantId) {
        return jdbc.queryForObject("SELECT p.id, p.max_requests_per_minute FROM tenants t JOIN plans p ON p.id = t.plan WHERE t.id = ?",
                (rs, i) -> new Plan(rs.getString(1), rs.getInt(2), Instant.now()), tenantId);
    }
}
