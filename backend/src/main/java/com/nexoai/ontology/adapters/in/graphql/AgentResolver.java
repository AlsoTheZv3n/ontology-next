package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.adapters.in.graphql.OntologyMutationResolver.ActionResultView;
import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.agent.AgentService;
import com.nexoai.ontology.core.agent.AgentStore;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.List;
import java.util.UUID;

@Controller
@RequiredArgsConstructor
public class AgentResolver {

    private final AgentService agent;
    private final ObjectReader reader;

    @MutationMapping
    @PreAuthorize("hasAuthority('agent:use')")
    public AgentStore.Session startAgentSession() {
        return agent.startSession();
    }

    @MutationMapping
    @PreAuthorize("hasAuthority('agent:use')")
    public AgentService.Answer agentChat(@Argument UUID sessionId, @Argument String message) {
        return agent.chat(sessionId, message);
    }

    /** Actions that need a second person are decided with {@code decideAction}. */
    @MutationMapping
    @PreAuthorize("hasAuthority('actions:execute')")
    public ActionResultView confirmAgentAction(@Argument UUID sessionId, @Argument UUID approvalId,
                                               @Argument boolean approved) {
        return ActionResultView.of(agent.confirm(sessionId, approvalId, approved));
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('audit:read')")
    public List<AgentStore.AuditEntry> getAgentAuditLog(@Argument Integer limit) {
        return reader.raw("agent conversations", agent.auditLog(limit), AgentStore.AuditEntry::sessionId);
    }
}
