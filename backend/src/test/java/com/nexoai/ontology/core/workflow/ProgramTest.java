package com.nexoai.ontology.core.workflow;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProgramTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static String log(String name) {
        return "{\"type\": \"LOG\", \"name\": \"" + name + "\"}";
    }

    private static String condition(String name, String branches) {
        return "{\"type\": \"CONDITION\", \"name\": \"" + name + "\"" + branches + "}";
    }

    /** Names of the steps that run if exactly the given conditions are true. */
    private List<String> path(String steps, String... trueConditions) {
        Program program = Program.compile((ArrayNode) mapper.readTree("[" + steps + "]"));
        List<String> names = new ArrayList<>();
        for (int i = 0; i < program.size(); ) {
            Program.Instruction in = program.get(i);
            names.add(in.name());
            boolean refused = in.type().equals("CONDITION") && !Set.of(trueConditions).contains(in.name());
            i = refused ? in.otherwise() : in.next();
        }
        return names;
    }

    @Test
    void branches() {
        String steps = log("a") + "," + condition("c", ", \"then\": [" + log("t1") + "," + log("t2") + "], \"else\": [" + log("e") + "]") + "," + log("z");
        assertThat(path(steps, "c")).containsExactly("a", "c", "t1", "t2", "z");
        assertThat(path(steps)).containsExactly("a", "c", "e", "z");
    }

    @Test
    void one_branch_only() {
        assertThat(path(condition("c", ", \"then\": [" + log("t") + "]") + "," + log("z"))).containsExactly("c", "z");
        assertThat(path(condition("c", ", \"then\": [" + log("t") + "]") + "," + log("z"), "c")).containsExactly("c", "t", "z");
        assertThat(path(condition("c", ", \"else\": [" + log("e") + "]") + "," + log("z"), "c")).containsExactly("c", "z");
        assertThat(path(condition("c", ", \"else\": [" + log("e") + "]") + "," + log("z"))).containsExactly("c", "e", "z");
    }

    @Test
    void without_branches_a_false_condition_ends_the_run() {
        assertThat(path(condition("c", "") + "," + log("z"))).containsExactly("c");
        assertThat(path(condition("c", "") + "," + log("z"), "c")).containsExactly("c", "z");
    }

    @Test
    void nested() {
        String inner = condition("i", ", \"then\": [" + log("it") + "], \"else\": [" + log("ie") + "]");
        String steps = condition("o", ", \"then\": [" + inner + "], \"else\": [" + log("oe") + "]") + "," + log("z");
        assertThat(path(steps, "o", "i")).containsExactly("o", "i", "it", "z");
        assertThat(path(steps, "o")).containsExactly("o", "i", "ie", "z");
        assertThat(path(steps)).containsExactly("o", "oe", "z");
    }

    @Test
    void limits() {
        String steps = String.join(",", java.util.Collections.nCopies(101, log("a")));
        assertThatThrownBy(() -> path(steps)).hasMessageContaining("up to 100");
        String deep = log("a");
        for (int i = 0; i < 10; i++) deep = condition("c", ", \"then\": [" + deep + "]");
        String nested = deep;
        assertThatThrownBy(() -> path(nested)).hasMessageContaining("too deeply");
    }
}
