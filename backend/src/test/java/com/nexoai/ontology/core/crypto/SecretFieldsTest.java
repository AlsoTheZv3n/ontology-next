package com.nexoai.ontology.core.crypto;

import com.nexoai.ontology.core.exception.OntologyException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretFieldsTest {

    private static final byte[] OLD = new byte[32], NEW = new byte[32];

    static {
        NEW[0] = 1;
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final SecretFields before = new SecretFields(new CryptoService(OLD));
    private final SecretFields after = new SecretFields(new CryptoService(NEW, List.of(OLD)));
    private final SecretFields later = new SecretFields(new CryptoService(NEW));

    private ObjectNode json(String text) {
        return (ObjectNode) mapper.readTree(text.replace('\'', '"'));
    }

    @Test
    void only_the_named_values_are_encrypted_and_come_back() {
        ObjectNode config = json("{'url': 'u', 'password': 'p', 'headers': {'A': '1', 'B': '2'}, 'steps': [{'config': {'slack': {'webhookUrl': 's'}}}]}");
        List<String> paths = List.of("password", "headers.*", "steps.*.config.*.webhookUrl");
        ObjectNode sealed = before.seal(config, paths);
        assertThat(sealed.path("url").asString()).isEqualTo("u");
        assertThat(sealed.toString()).doesNotContain("\"p\"").doesNotContain("\"1\"").doesNotContain("\"s\"");
        assertThat(before.open(sealed, paths)).isEqualTo(config);
        assertThat(before.mask(sealed, paths).toString()).doesNotContain("enc:").contains(SecretFields.MASK);
    }

    @Test
    void a_new_key_takes_over() {
        ObjectNode plain = json("{'password': 'p', 'user': 'u'}");
        ObjectNode old = before.seal(plain, List.of("password"));
        ObjectNode renewed = after.reseal(old, List.of("password"));
        assertThat(renewed).isNotEqualTo(old);
        assertThat(later.open(renewed, List.of("password"))).isEqualTo(plain);
        assertThat(after.reseal(renewed, List.of("password"))).isEqualTo(renewed);
        assertThat(later.open(after.reseal(plain, List.of("password")), List.of("password"))).isEqualTo(plain);
        assertThatThrownBy(() -> later.open(old, List.of("password"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void changes_keep_what_was_not_entered_again() {
        List<String> paths = List.of("password", "headers.*");
        ObjectNode stored = before.seal(json("{'password': 'p', 'headers': {'A': '1', 'B': '2'}}"), paths);
        assertThat(before.open(before.sealChanged(json("{'url': 'x'}"), stored, paths), paths)).isEqualTo(json("{'url': 'x', 'password': 'p', 'headers': {'A': '1', 'B': '2'}}"));
        assertThat(before.open(before.sealChanged(json("{'password': '', 'headers': {'A': '********', 'C': '3'}}"), stored, paths), paths))
                .isEqualTo(json("{'headers': {'A': '1', 'C': '3'}}"));
        assertThat(before.keepsSecret(json("{'password': 'n', 'headers': {}}"), stored, paths)).isFalse();
        assertThat(before.keepsSecret(json("{'password': 'n', 'headers': {'A': '********'}}"), stored, paths)).isTrue();
        assertThatThrownBy(() -> before.sealChanged(json("{'headers': {'C': '********'}}"), stored, paths)).isInstanceOf(OntologyException.class);
        assertThatThrownBy(() -> before.sealChanged(json("{'password': 'enc:v1:AAAA'}"), stored, paths)).isInstanceOf(OntologyException.class);
        assertThatThrownBy(() -> before.seal(json("{'password': '********'}"), paths)).isInstanceOf(OntologyException.class);
    }
}
