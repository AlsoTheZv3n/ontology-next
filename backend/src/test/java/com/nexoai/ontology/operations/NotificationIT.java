package com.nexoai.ontology.operations;

import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.StubServer;
import com.nexoai.ontology.support.Workspace;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class NotificationIT extends IntegrationTest {

    private TestTenant tenant;
    private Workspace w;
    private Api ann;
    private String annMail, object;

    @BeforeEach
    void people() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        w.type("Customer", "name:STRING");
        object = w.object("Customer", Map.of("name", "Alpha"));
        ann = newUser(tenant, Role.MEMBER);
        annMail = ann.get("/api/v1/me").json().at("/user/name").asString();
    }

    private void settings(Api user, String language, List<Map<String, ?>> channels) {
        user.put("/api/v1/notifications/settings", Map.of("language", language, "channels", channels)).expect(200);
    }

    private void comment(String text) {
        tenant.api().post("/api/v1/objects/" + object + "/comments", Map.of("content", text)).expect(201);
    }

    private List<MimeMessage> mails(String recipient) {
        return Arrays.stream(MAIL.getReceivedMessages()).filter(m -> {
            try {
                return m.getAllRecipients()[0].toString().equals(recipient);
            } catch (jakarta.mail.MessagingException e) {
                throw new IllegalStateException(e);
            }
        }).toList();
    }

    private List<String> deliveries(String status) {
        return ownerJdbc.queryForList("SELECT channel FROM notification_deliveries WHERE tenant_id = ? AND status = ? ORDER BY channel", String.class, tenant.id(), status);
    }

    @Test
    void mail_in_the_language_of_the_reader_and_only_for_chosen_events() throws Exception {
        settings(ann, "de", List.of(Map.of("channel", "EMAIL", "events", List.of("MENTION"))));
        ann.put("/api/v1/objects/" + object + "/watch", null).expect(204);
        comment("plain comment");
        comment("Look, @" + annMail.toUpperCase() + "!");
        eventually(() -> mails(annMail).size() == 1);
        MimeMessage mail = mails(annMail).getFirst();
        assertThat(mail.getSubject()).isEqualTo(tenant.email() + " hat Sie erwähnt");
        assertThat(mail.getContent().toString()).contains("Look, @").contains("https://app.nexo.example/objects/" + object).contains("In Ihren Einstellungen");
        JsonNode feed = ann.get("/api/v1/notifications?unreadOnly=true").expect(200).json();
        assertThat(feed.size()).isEqualTo(2);   // the watched comment appears in the application only
        assertThat(feed.at("/0/link").asString()).isEqualTo("/objects/" + object);

        tenant.api().post("/api/v1/notifications/" + feed.at("/0/id").asString() + "/read", null).expect(404);   // someone else's
        ann.post("/api/v1/notifications/" + feed.at("/0/id").asString() + "/read", null).expect(204);
        ann.post("/api/v1/notifications/read-all", null).expect(204);
        assertThat(ann.get("/api/v1/notifications?unreadOnly=true").json().size()).isZero();
        assertThat(tenant.api().get("/api/v1/notifications").json().size()).isZero();   // nobody is told about their own comment
    }

    @Test
    void a_digest_collects_a_day() throws Exception {
        settings(ann, "en", List.of(Map.of("channel", "EMAIL", "digest", true)));
        comment("one @" + annMail);
        comment("two @" + annMail);
        assertThat(deliveries("DIGEST")).hasSize(2);
        assertThat(ownerJdbc.update("UPDATE jobs SET run_at = now() WHERE tenant_id = ? AND type = 'NOTIFY_DIGEST'", tenant.id())).isEqualTo(1);
        eventually(() -> mails(annMail).size() == 1);
        assertThat(mails(annMail).getFirst().getSubject()).isEqualTo("2 new notifications");
        assertThat(mails(annMail).getFirst().getContent().toString()).contains("one @").contains("two @");
        eventually(() -> deliveries("DELIVERED").size() == 2);
    }

    @Test
    void failed_deliveries_are_repeated_and_then_marked() {
        try (StubServer slack = new StubServer()) {
            slack.enqueue(500, "");
            slack.otherwise(200, "ok");
            settings(ann, "en", List.of(Map.of("channel", "SLACK", "config", Map.of("webhookUrl", slack.url("/services/SECRET-PATH")))));
            assertThat(ann.get("/api/v1/notifications/settings").json().toString()).doesNotContain("SECRET-PATH").contains("\"available\":[\"EMAIL\",\"SLACK\",\"TEAMS\"]");
            assertThat(ownerJdbc.queryForObject("SELECT config::text FROM notification_preferences WHERE user_email = ?", String.class, annMail)).doesNotContain("SECRET-PATH");
            comment("@" + annMail + " <!channel> hi");
            eventually(() -> slack.requests().size() == 1);
            ownerJdbc.update("UPDATE jobs SET run_at = now() WHERE tenant_id = ? AND type = 'NOTIFY'", tenant.id());
            eventually(() -> deliveries("DELIVERED").equals(List.of("SLACK")));
            assertThat(slack.requests().getLast().body()).contains("mentioned you").contains("plain_text");

            slack.otherwise(404, "no_service");
            comment("again @" + annMail);
            for (int i = 0; i < 6; i++) {
                int expected = 3 + i;
                eventually(() -> slack.requests().size() >= expected);
                eventually(() -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND type = 'NOTIFY' AND status = 'RUNNING'", Integer.class, tenant.id()) == 0);
                ownerJdbc.update("UPDATE jobs SET run_at = now() WHERE tenant_id = ? AND type = 'NOTIFY' AND status = 'PENDING'", tenant.id());
            }
            eventually(() -> deliveries("FAILED").equals(List.of("SLACK")));
            assertThat(ownerJdbc.queryForObject("SELECT last_error FROM notification_deliveries WHERE tenant_id = ? AND status = 'FAILED'", String.class, tenant.id()))
                    .isEqualTo("Slack answered with HTTP 404");
            assertThat(ownerJdbc.queryForObject("SELECT status FROM jobs WHERE tenant_id = ? AND type = 'NOTIFY'", String.class, tenant.id())).isEqualTo(JobQueue.DEAD);
        }
    }

    @Test
    void those_who_can_act_are_informed() {
        Api admin = newUser(tenant, Role.ADMIN);
        tenant.api().graphql("""
                mutation { registerActionType(input: {apiName: "close", displayName: "Close customer", targetObjectType: "Customer", operation: UPDATE, requiresApproval: true}) { apiName } }
                """, Map.of()).data("registerActionType");
        ann.graphql("mutation { executeAction(actionType: \"close\", objectId: \"" + object + "\", params: {name: \"x\"}) { status } }", Map.of()).data("executeAction");
        assertThat(types(admin)).containsExactly("APPROVAL_PENDING");
        assertThat(types(tenant.api())).containsExactly("APPROVAL_PENDING");
        assertThat(types(ann)).isEmpty();

        w.type("Person", "name:STRING", "email:STRING");
        for (int i = 0; i < 4; i++) w.object("Person", Map.of("name", "P" + i, "email", "same@x.ch"));
        eventually(() -> types(admin).contains("REVIEW_QUEUE"));
        eventually(() -> tenant.api().get("/api/v1/resolution/pending").json().size() >= 3);
        assertThat(types(admin).stream().filter("REVIEW_QUEUE"::equals)).hasSize(1);

        String source = tenant.api().post("/api/v1/connectors", Map.of("apiName", "crm", "displayName", "CRM", "connectorType", "REST_API", "targetObjectType", "Customer",
                "config", Map.of("url", "http://localhost:1/x", "idField", "id"))).expect(201).json().path("id").asString();
        tenant.api().post("/api/v1/connectors/" + source + "/sync", null).expect(202);
        eventually(() -> types(admin).contains("SYNC_FAILED"));
        assertThat(types(ann)).isEmpty();
    }

    private static List<String> types(Api user) {
        return user.get("/api/v1/notifications?unreadOnly=true").expect(200).json().valueStream().map(n -> n.path("type").asString()).toList();
    }

    @Test
    void settings_are_checked() {
        ann.put("/api/v1/notifications/settings", Map.of("language", "fr", "channels", List.of())).expect(422);
        ann.put("/api/v1/notifications/settings", Map.of("language", "en", "channels", List.of(Map.of("channel", "SLACK")))).expect(422);
        ann.put("/api/v1/notifications/settings", Map.of("language", "en", "channels", List.of(Map.of("channel", "SMS")))).expect(400);
    }
}
