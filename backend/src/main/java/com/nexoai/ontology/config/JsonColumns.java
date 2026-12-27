package com.nexoai.ontology.config;

import org.postgresql.util.PGobject;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.StdSerializer;

/** Writes jsonb columns of query results as JSON, instead of as an object of the JDBC driver. */
@Configuration
class JsonColumns {

    @Bean
    JacksonModule postgresJson() {
        return new SimpleModule("postgres-json").addSerializer(PGobject.class, new PGobjectSerializer());
    }

    private static final class PGobjectSerializer extends StdSerializer<PGobject> {

        PGobjectSerializer() {
            super(PGobject.class);
        }

        @Override
        public void serialize(PGobject value, JsonGenerator out, SerializationContext context) {
            if (value.getValue() == null) {
                out.writeNull();
            } else if (value.getType().startsWith("json")) {
                out.writeRawValue(value.getValue());
            } else {
                out.writeString(value.getValue());
            }
        }
    }
}
