package com.nexoai.ontology.config;

import com.nexoai.ontology.core.exception.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Answers with the same error format as the controllers, for filters that end a request. */
@Component
@RequiredArgsConstructor
class ProblemWriter {

    private final ObjectMapper mapper;

    void write(HttpServletResponse response, ErrorCode code, String detail) throws IOException {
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
}
