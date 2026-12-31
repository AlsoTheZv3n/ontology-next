package com.nexoai.ontology.core.collab;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MentionsTest {

    @Test
    void addresses_are_found_once_and_in_lower_case() {
        assertThat(CollaborationService.mentions("Hi @Ann@Example.com, ask @bob@x.co.uk. cc @ann@example.com")).containsExactly("ann@example.com", "bob@x.co.uk");
        assertThat(CollaborationService.mentions("mail me: ann@example.com or @nobody")).isEmpty();
        assertThat(CollaborationService.mentions("@a@x.ch ".repeat(5) + "@b1@x.ch @b2@x.ch @b3@x.ch @b4@x.ch @b5@x.ch @b6@x.ch @b7@x.ch @b8@x.ch @b9@x.ch @c@x.ch")).hasSize(10);
    }
}
