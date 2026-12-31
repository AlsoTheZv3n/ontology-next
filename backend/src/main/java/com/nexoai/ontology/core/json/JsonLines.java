package com.nexoai.ontology.core.json;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** One JSON document per line, read without keeping the whole in memory. */
public final class JsonLines {

    private static final int MAX_LINE = 20 * 1024 * 1024;

    public static final class InvalidLine extends RuntimeException {
        InvalidLine(String message) {
            super(message, null, false, false);
        }
    }

    private JsonLines() {}

    /** @throws InvalidLine for a line that is no JSON of this kind, or if there is more than {@code maxCharacters} */
    public static <T> void read(InputStream in, ObjectMapper mapper, Class<T> type, long maxCharacters, Consumer<T> consumer) throws IOException {
        // Not closed: the stream can go on, for example with the next file of an archive
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder line = new StringBuilder();
        long number = 1, total = 0;
        for (int c = reader.read(); ; c = reader.read()) {
            if (c != -1 && c != '\n') {
                line.append((char) c);
                if (line.length() > MAX_LINE) throw new InvalidLine("Line " + number + " is too long");
                if (++total > maxCharacters) throw new InvalidLine("The request is larger than " + maxCharacters + " characters");
                continue;
            }
            if (!line.toString().isBlank()) {
                T value;
                try {
                    value = mapper.readValue(line.toString(), type);
                } catch (JacksonException e) {
                    throw new InvalidLine("Line " + number + " is not valid: " + e.getOriginalMessage());
                }
                if (value == null) throw new InvalidLine("Line " + number + " is empty");
                consumer.accept(value);
            }
            if (c == -1) return;
            line.setLength(0);
            number++;
        }
    }
}
