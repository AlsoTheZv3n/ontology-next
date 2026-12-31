package com.nexoai.ontology.core.cdc;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

/**
 * @param channels     {@code topic.prefix} of a Debezium connector → name of the tenant that owns its events.
 *                     The operator decides this, so no tenant can subscribe to the database of another one.
 * @param reclaimAfter when entries that a stopped instance had read are handed out again
 */
@ConfigurationProperties("nexo.cdc")
public record CdcProperties(@DefaultValue("false") boolean enabled, @DefaultValue("ontology:cdc") String stream,
                            @DefaultValue Map<String, String> channels, @DefaultValue("30s") Duration reclaimAfter) {

    @Configuration
    @EnableConfigurationProperties(CdcProperties.class)
    static class Registration {}
}
