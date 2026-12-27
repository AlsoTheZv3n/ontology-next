package com.nexoai.ontology.core.connector;

import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

@Component
public class ConnectorRegistry {

    private final Map<ConnectorType, DataSourceConnector> connectors = new EnumMap<>(ConnectorType.class);

    public ConnectorRegistry(List<DataSourceConnector> connectors) {
        connectors.forEach(c -> this.connectors.put(c.type(), c));
    }

    public DataSourceConnector get(ConnectorType type) {
        DataSourceConnector connector = connectors.get(type);
        if (connector == null) throw ConnectorConfig.invalid("A source of type " + type + " cannot be loaded; its records arrive by themselves");
        return connector;
    }
}
