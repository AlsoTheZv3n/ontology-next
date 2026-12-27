package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.ratelimit.RedisRateLimiter;
import com.nexoai.ontology.core.security.SecurityProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Limits password attempts per account and per client address. */
@Component
@RequiredArgsConstructor
public class LoginAttempts {

    private final RedisRateLimiter limiter;
    private final SecurityProperties properties;

    /** Counts an attempt and fails with 429 once either limit is reached. */
    void count(String account, String address) {
        var limits = properties.login();
        boolean blocked = limiter.tryConsume("login:address:" + address, limits.attemptsPerAddress(), limits.window())
                == RedisRateLimiter.Outcome.BLOCK;
        blocked |= limiter.tryConsume("login:account:" + account, limits.attemptsPerAccount(), limits.window())
                == RedisRateLimiter.Outcome.BLOCK;
        if (blocked) {
            throw new OntologyException(ErrorCode.RATE_LIMITED, "Too many attempts. Try again later.");
        }
    }

    void reset(String account) {
        limiter.reset("login:account:" + account);
    }
}
