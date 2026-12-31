package com.nexoai.ontology.core.notification;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Texts of notifications in the language of the reader, with values for {@code {name}}. */
@Component
class Texts {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)}");

    String get(String key, String language, Map<String, ?> values) {
        String text = ResourceBundle.getBundle("messages.notifications", Locale.of(language)).getString(key);
        return PLACEHOLDER.matcher(text).replaceAll(m -> Matcher.quoteReplacement(String.valueOf(values.get(m.group(1)))));
    }
}
