package com.nexoai.ontology.core.notification.channels;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.notification.Channel;
import com.nexoai.ontology.core.notification.NotificationChannel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/** Sends plain text by SMTP. Available when {@code spring.mail.host} is set. */
@Component
public class EmailChannel implements NotificationChannel {

    private final JavaMailSender mail;
    private final String from;

    EmailChannel(ObjectProvider<JavaMailSender> mail, @Value("${nexo.mail.from:}") String from) {
        this.mail = mail.getIfAvailable();
        this.from = from;
    }

    @Override
    public Channel channel() {
        return Channel.EMAIL;
    }

    @Override
    public boolean available() {
        return mail != null && !from.isBlank();
    }

    @Override
    public void send(Message message, ObjectNode config) {
        if (!available()) throw new OntologyException(ErrorCode.UNAVAILABLE, "The operator has not set up e-mail");
        SimpleMailMessage email = new SimpleMailMessage();
        email.setFrom(from);
        email.setTo(message.recipient());
        email.setSubject(message.title().replaceAll("[\\r\\n]+", " "));
        email.setText(message.body() + (message.link() == null ? "" : "\n\n" + message.link())
                + (message.footer() == null ? "" : "\n\n-- \n" + message.footer()));
        try {
            mail.send(email);
        } catch (MailException e) {
            throw new OntologyException(ErrorCode.UPSTREAM_FAILED, "The mail server did not accept the message: " + e.getMostSpecificCause().getMessage(), e);
        }
    }
}
