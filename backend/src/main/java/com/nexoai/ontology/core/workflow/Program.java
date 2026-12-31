package com.nexoai.ontology.core.workflow;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The steps of a workflow in one list, so that a single number says where a run stands. A CONDITION jumps
 * to its {@code else} branch, or behind it; without any branch, a false condition ends the run.
 */
final class Program {

    static final String CONDITION = "CONDITION";
    static final int MAX_STEPS = 100;
    private static final int MAX_DEPTH = 8;

    /** @param next position after this step; {@code otherwise} applies if a condition is false */
    record Instruction(ObjectNode step, String name, String type, int next, int otherwise) {}

    private final List<Instruction> instructions = new ArrayList<>();

    private Program() {}

    static Program compile(ArrayNode steps) {
        Program program = new Program();
        program.add(steps, 0);
        return program;
    }

    private void add(JsonNode steps, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("Conditions are nested too deeply");
        for (JsonNode node : steps) {
            if (!(node instanceof ObjectNode step)) throw new IllegalArgumentException("A step has to be a JSON object");
            int position = instructions.size();
            if (position >= MAX_STEPS) throw new IllegalArgumentException("A workflow can have up to " + MAX_STEPS + " steps");
            String type = step.path("type").asString("");
            String name = step.path("name").asString("step-" + (position + 1));
            instructions.add(null);
            if (!type.equals(CONDITION) || !(step.has("then") || step.has("else"))) {
                instructions.set(position, new Instruction(step, name, type, position + 1, Integer.MAX_VALUE));
                continue;
            }
            add(step.path("then"), depth + 1);
            int elseStart = instructions.size();
            add(step.path("else"), depth + 1);
            int end = instructions.size();
            // With an empty "then", the condition itself has to jump over "else"
            instructions.set(position, new Instruction(step, name, type, elseStart == position + 1 ? end : position + 1, elseStart));
            // The last steps of the first branch continue behind the second one
            for (int i = position + 1; i < elseStart; i++) {
                Instruction in = instructions.get(i);
                int next = in.next() == elseStart ? end : in.next();
                int otherwise = in.otherwise() == elseStart ? end : in.otherwise();
                instructions.set(i, new Instruction(in.step(), in.name(), in.type(), next, otherwise));
            }
        }
    }

    int size() {
        return instructions.size();
    }

    Instruction get(int position) {
        return instructions.get(position);
    }

    List<Instruction> all() {
        return List.copyOf(instructions);
    }

    /** A copy of the steps in which each step, also inside branches, was changed. */
    static ArrayNode mapped(JsonNode steps, Consumer<ObjectNode> change) {
        ArrayNode copy = JsonNodeFactory.instance.arrayNode();
        for (JsonNode node : steps) {
            if (!(node instanceof ObjectNode original)) {
                copy.add(node);
                continue;
            }
            ObjectNode step = original.deepCopy();
            for (String branch : List.of("then", "else")) {
                if (step.path(branch).isArray()) step.set(branch, mapped(step.get(branch), change));
            }
            change.accept(step);
            copy.add(step);
        }
        return copy;
    }
}
