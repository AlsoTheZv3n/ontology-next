package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.adapters.in.graphql.OntologyQueryResolver.ActionTypeView;
import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.action.ActionEngine;
import com.nexoai.ontology.core.action.ActionResult;
import com.nexoai.ontology.core.action.ActionType;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.ObjectWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Changes objects and links directly, or through actions. */
@Controller
@RequiredArgsConstructor
public class OntologyMutationResolver {

    record ActionResultView(boolean success, String status, UUID objectId, String message, UUID auditLogId) {
        static ActionResultView of(ActionResult r) {
            return new ActionResultView(r.success(), r.status().name(), r.objectId(), r.message(), r.recordId());
        }
    }

    private final ActionEngine actions;
    private final ObjectWriter writer;
    private final ObjectReader reader;
    private final LinkService links;
    private final InputMapper input;

    @MutationMapping
    @PreAuthorize("hasAuthority('objects:write')")
    public ObjectView createObject(@Argument String objectType, @Argument Map<String, Object> properties) {
        reader.requireWrite(objectType, null, properties.keySet());
        return ObjectView.of(reader.shown("create", writer.create(objectType, input.json(properties), ChangeSource.USER)));
    }

    @MutationMapping
    @PreAuthorize("hasAuthority('objects:write')")
    public ObjectView updateObject(@Argument UUID objectId, @Argument Map<String, Object> properties,
                                   @Argument Integer expectedVersion) {
        reader.requireWrite(null, objectId, properties.keySet());
        return ObjectView.of(reader.shown("change", writer.update(objectId, input.json(properties),
                expectedVersion == null ? null : expectedVersion.longValue(), ChangeSource.USER)));
    }

    @MutationMapping
    @PreAuthorize("hasAuthority('objects:delete')")
    public boolean deleteObject(@Argument UUID objectId, @Argument Integer expectedVersion) {
        reader.requireWrite(null, objectId, List.of());
        writer.delete(objectId, expectedVersion == null ? null : expectedVersion.longValue(), ChangeSource.USER);
        return true;
    }

    @MutationMapping
    @PreAuthorize("hasAuthority('objects:write')")
    public LinkService.Link createLink(@Argument String linkType, @Argument UUID sourceId, @Argument UUID targetId, @Argument Map<String, Object> properties) {
        reader.requireWrite(null, sourceId, List.of());
        reader.requireVisible(targetId);
        return links.create(linkType, sourceId, targetId, properties == null ? null : input.json(properties), ChangeSource.USER);
    }

    @MutationMapping
    @PreAuthorize("hasAuthority('objects:write')")
    public boolean deleteLink(@Argument String linkType, @Argument UUID sourceId, @Argument UUID targetId) {
        reader.requireWrite(null, sourceId, List.of());
        reader.requireVisible(targetId);
        links.delete(linkType, sourceId, targetId, ChangeSource.USER);
        return true;
    }

    @MutationMapping
    @PreAuthorize("hasAuthority('actions:execute')")
    public ActionResultView executeAction(@Argument String actionType, @Argument UUID objectId,
                                          @Argument Map<String, Object> params) {
        reader.requireWrite(actions.targetOf(actionType), objectId, params.keySet());
        return ActionResultView.of(actions.execute(actionType, objectId, input.json(params)));
    }

    /** Whether an approval is needed from somebody else is decided by the engine. */
    @MutationMapping
    @PreAuthorize("hasAuthority('actions:execute')")
    public ActionResultView decideAction(@Argument UUID id, @Argument boolean approved, @Argument String comment) {
        return ActionResultView.of(actions.decide(id, approved, comment, null));
    }

    record RegisterActionTypeInput(String apiName, String displayName, String description, String targetObjectType,
                                   ActionType.Operation operation, Boolean requiresApproval, Boolean allowSelfApproval,
                                   List<ActionType.Rule> validationRules, List<Map<String, Object>> sideEffects) {}

    @MutationMapping
    @PreAuthorize("hasAuthority('actions:manage')")
    public ActionTypeView registerActionType(@Argument RegisterActionTypeInput input) {
        List<ActionType.SideEffectConfig> effects = input.sideEffects() == null ? List.of() : input.sideEffects().stream()
                .map(e -> new ActionType.SideEffectConfig((String) e.get("type"), this.input.json(e.get("config")))).toList();
        return ActionTypeView.of(actions.register(new ActionEngine.Definition(input.apiName(), input.displayName(),
                input.description(), input.targetObjectType(), input.operation(),
                Boolean.TRUE.equals(input.requiresApproval()), Boolean.TRUE.equals(input.allowSelfApproval()),
                input.validationRules(), effects)));
    }
}
