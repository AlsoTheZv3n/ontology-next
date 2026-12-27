package com.nexoai.ontology.config;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.security.BearerTokenFilter;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.SecurityProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Who may reach which area. What a user may do inside the API is decided by {@code @PreAuthorize}
 * on each handler method; see docs/permissions.md.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(SecurityProperties.class)
@RequiredArgsConstructor
public class SecurityConfig {

    private final BearerTokenFilter bearerTokenFilter;
    private final SecurityProperties properties;
    private final ObjectMapper mapper;
    private final Environment environment;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        boolean dev = environment.acceptsProfiles(Profiles.of("dev"));
        http
            // Requests are authenticated by a header, never by a cookie alone
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .authorizeHttpRequests(auth -> {
                // The original request was authorised already; without this, every error becomes a 403
                auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                auth.requestMatchers("/api/auth/**", "/api/platform/auth/**").permitAll();
                auth.requestMatchers("/actuator/health/**", "/actuator/info").permitAll();
                // The handshake is authenticated with a ticket (WebSocketTicketInterceptor)
                auth.requestMatchers("/ws/**").permitAll();
                if (dev) auth.requestMatchers("/graphiql/**").permitAll();
                auth.requestMatchers("/actuator/prometheus")
                        .hasAnyAuthority(Permission.METRICS_READ, Permission.PLATFORM_ADMIN);
                auth.requestMatchers("/actuator/**", "/api/admin/**").hasAuthority(Permission.PLATFORM_ADMIN);
                auth.anyRequest().authenticated();
            })
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, e) ->
                        writeProblem(response, ErrorCode.UNAUTHENTICATED, "Authentication required"))
                .accessDeniedHandler((request, response, e) ->
                        writeProblem(response, ErrorCode.FORBIDDEN, "You do not have permission to do this")))
            .addFilterBefore(bearerTokenFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private void writeProblem(HttpServletResponse response, ErrorCode code, String detail) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", code.status());
        body.put("detail", detail);
        body.put("code", code.name());
        body.put("requestId", MDC.get("requestId"));
        response.setStatus(code.status());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
    }

    /** The filter belongs to the security chain only, not to the servlet container as well. */
    @Bean
    public FilterRegistrationBean<BearerTokenFilter> bearerTokenFilterRegistration() {
        var registration = new FilterRegistrationBean<>(bearerTokenFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public static PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    /** Replaces the generated in-memory user of Spring Boot. Logins go through AuthService. */
    @Bean
    public static UserDetailsService noUserDetails() {
        return username -> {
            throw new UsernameNotFoundException("Not supported");
        };
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(properties.allowedOrigins());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-Requested-With", "X-Request-Id"));
        config.setExposedHeaders(List.of("X-Request-Id", "Retry-After"));
        config.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
