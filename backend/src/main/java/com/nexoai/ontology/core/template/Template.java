package com.nexoai.ontology.core.template;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nexoai.ontology.core.schema.SchemaBundle;

/**
 * A ready-made part of a schema, a file under {@code resources/templates}.
 *
 * @param version increases with every change of the file; installing a newer version adds what is missing
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Template(String id, int version, String name, String description, String category, String icon, SchemaBundle schema) {}
