package com.nexoai.ontology.adapters.out.connector;

import com.nexoai.ontology.core.connector.ConnectorConfig;
import com.nexoai.ontology.core.connector.ConnectorException;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSourceConnector;
import com.nexoai.ontology.core.connector.SourceRow;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.net.CheckedSocketFactory;
import com.nexoai.ontology.core.net.OutboundPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a table or a query of a PostgreSQL database.
 *
 * <pre>{"url": "jdbc:postgresql://host:5432/shop?sslmode=require", "username": "reader", "password": "…",
 *  "table": "public.customers", "idColumn": "id", "cursorColumn": "updated_at"}</pre>
 *
 * The connection is read-only, limited in time, and goes only to hosts that {@link OutboundPolicy} allows.
 * With {@code cursorColumn}, later loads read only rows whose value is at least the highest one so far.
 */
@Component
class JdbcConnector implements DataSourceConnector {

    private static final Pattern URL = Pattern.compile("jdbc:postgresql://([^/:?,@\\[\\]]+)(?::(\\d{1,5}))?/([^/?&]+)(?:\\?(.*))?");
    private static final Set<String> PARAMETERS = Set.of("sslmode", "currentSchema", "ApplicationName");
    private static final Set<String> SSL_MODES = Set.of("disable", "prefer", "require", "verify-ca", "verify-full");
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$]{0,62}(\\.[\\p{L}_][\\p{L}\\p{N}_$]{0,62})?");
    private static final int FETCH_SIZE = 1000;

    private record Address(String host, int port, String database, Map<String, String> parameters) {}

    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final ObjectMapper mapper;
    private final OutboundPolicy policy;
    private final Address platform;

    JdbcConnector(ObjectMapper mapper, OutboundPolicy policy, @Value("${spring.datasource.url}") String platformUrl) {
        this.mapper = mapper;
        this.policy = policy;
        Matcher matcher = URL.matcher(platformUrl);
        this.platform = matcher.matches() ? new Address(matcher.group(1), port(matcher.group(2)), matcher.group(3), Map.of()) : null;
    }

    @Override
    public ConnectorType type() {
        return ConnectorType.JDBC;
    }

    @Override
    public Set<String> secrets() {
        return Set.of("password");
    }

    @Override
    public void validate(ConnectorConfig config) {
        Address address = address(config);
        policy.check(address.host());
        refusePlatform(address);
        config.required("username");
        source(config);
        if (config.names("idColumn").isEmpty()) throw ConnectorConfig.invalid("idColumn is required: a column with a stable id, or several");
        config.number("timeoutSeconds", 300, 1, 3600);
    }

    @Override
    public String target(ConnectorConfig config) {
        Address address = address(config);
        return address.host().toLowerCase(Locale.ROOT) + ":" + address.port() + "/" + address.database();
    }

    @Override
    public String test(ConnectorConfig config) {
        validate(config);
        return with(config, connection -> {
            DatabaseMetaData meta = connection.getMetaData();
            return meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion() + ", " + columns(connection, config).size() + " columns";
        });
    }

    @Override
    public SourceSchema inspect(ConnectorConfig config) {
        address(config);
        return with(config, connection -> new SourceSchema(columns(connection, config), references(connection, config)));
    }

    private List<Column> columns(Connection connection, ConnectorConfig config) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + source(config) + " LIMIT 0");
             ResultSet rs = statement.executeQuery()) {
            ResultSetMetaData meta = rs.getMetaData();
            List<Column> columns = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                columns.add(new Column(meta.getColumnLabel(i), propertyType(meta.getColumnType(i), meta.getColumnTypeName(i), meta.getScale(i)),
                        meta.isNullable(i) != ResultSetMetaData.columnNoNulls));
            }
            return columns;
        }
    }

    private static String propertyType(int sqlType, String name, int scale) {
        return switch (sqlType) {
            case Types.SMALLINT, Types.INTEGER, Types.BIGINT -> "INTEGER";
            case Types.NUMERIC, Types.DECIMAL -> "DECIMAL";
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> "FLOAT";
            case Types.BIT, Types.BOOLEAN -> "BOOLEAN";
            case Types.DATE -> "DATE";
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> "DATETIME";
            case Types.ARRAY -> "ARRAY";
            default -> name.startsWith("json") ? "JSON" : "STRING";
        };
    }

    private static List<Reference> references(Connection connection, ConnectorConfig config) throws SQLException {
        String table = config.text("table");
        if (table == null) return List.of();
        String[] parts = table.split("\\.");
        List<Reference> references = new ArrayList<>();
        Map<String, Integer> size = new LinkedHashMap<>();
        try (ResultSet keys = connection.getMetaData().getImportedKeys(null, parts.length == 2 ? parts[0] : connection.getSchema(), parts[parts.length - 1])) {
            while (keys.next()) {
                references.add(new Reference(keys.getString("FKCOLUMN_NAME"), keys.getString("PKTABLE_SCHEM") + "." + keys.getString("PKTABLE_NAME"),
                        keys.getString("PKCOLUMN_NAME")));
                size.merge(keys.getString("FK_NAME"), 1, Integer::sum);
            }
        }
        // Keys over several columns cannot be followed through one field
        return size.values().stream().anyMatch(n -> n > 1) ? references.stream().filter(r -> references.stream()
                .filter(o -> o.table().equals(r.table())).count() == 1).toList() : references;
    }

    @Override
    public Fetched fetch(ConnectorConfig config, String cursor, Sink sink) {
        String cursorColumn = config.text("cursorColumn");
        List<String> id = config.names("idColumn");
        String sql = "SELECT * FROM " + source(config);
        if (cursorColumn != null) {
            String column = quoted(cursorColumn);
            sql += (cursor == null ? "" : " WHERE " + column + " >= ?") + " ORDER BY " + column + " NULLS FIRST";
        }
        String query = sql;
        return with(config, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(query)) {
                statement.setFetchSize(FETCH_SIZE);
                if (cursorColumn != null && cursor != null) statement.setObject(1, cursor, Types.OTHER);
                try (ResultSet rs = statement.executeQuery()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    List<String> names = names(meta);
                    for (String column : id) if (!names.contains(column)) throw new ConnectorException("There is no column " + column);
                    String last = cursor;
                    while (rs.next()) {
                        ObjectNode fields = JsonNodeFactory.instance.objectNode();
                        for (int i = 1; i <= names.size(); i++) fields.set(names.get(i - 1), json(rs, i));
                        if (cursorColumn != null) {
                            String value = rs.getString(names.indexOf(cursorColumn) + 1);
                            if (value != null) last = value;
                        }
                        sink.accept(SourceRow.of(fields, id));
                    }
                    return new Fetched(last, cursorColumn == null || cursor == null);
                }
            }
        });
    }

    private static List<String> names(ResultSetMetaData meta) throws SQLException {
        List<String> names = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            if (!seen.add(meta.getColumnLabel(i))) throw new ConnectorException("The query returns two columns with the name " + meta.getColumnLabel(i));
            names.add(meta.getColumnLabel(i));
        }
        return names;
    }

    /** Numbers keep all digits, times become ISO text. */
    private JsonNode json(ResultSet rs, int column) throws SQLException {
        JsonNodeFactory json = JsonNodeFactory.instance;
        String typeName = rs.getMetaData().getColumnTypeName(column);
        if (typeName.equals("timestamptz")) {
            OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
            return value == null ? json.nullNode() : json.stringNode(value.toInstant().toString());
        }
        if (typeName.equals("json") || typeName.equals("jsonb")) {
            String text = rs.getString(column);
            return text == null ? json.nullNode() : mapper.readTree(text);
        }
        return json(rs.getObject(column));
    }

    private JsonNode json(Object value) throws SQLException {
        JsonNodeFactory json = JsonNodeFactory.instance;
        return switch (value) {
            case null -> json.nullNode();
            case BigDecimal number -> json.numberNode(number);
            case Double number -> Double.isFinite(number) ? json.numberNode(BigDecimal.valueOf(number)) : json.nullNode();
            case Float number -> Float.isFinite(number) ? json.numberNode(new BigDecimal(number.toString())) : json.nullNode();
            case Long number -> json.numberNode(number);
            case Integer number -> json.numberNode(number);
            case Short number -> json.numberNode(number.intValue());
            case Boolean bool -> json.booleanNode(bool);
            case java.sql.Date date -> json.stringNode(date.toLocalDate().toString());
            case java.sql.Timestamp time -> json.stringNode(time.toLocalDateTime().toString());
            case Instant instant -> json.stringNode(instant.toString());
            case byte[] bytes -> json.stringNode(java.util.Base64.getEncoder().encodeToString(bytes));
            case Array array -> {
                ArrayNode list = json.arrayNode();
                for (Object element : (Object[]) array.getArray()) list.add(json(element));
                yield list;
            }
            case Object[] nested -> {
                ArrayNode list = json.arrayNode();
                for (Object element : nested) list.add(json(element));
                yield list;
            }
            default -> json.stringNode(value.toString());
        };
    }

    // Connection -----------------------------------------------------------------------------------

    private <T> T with(ConnectorConfig config, Work<T> work) {
        Address address = address(config);
        refusePlatform(address);
        int timeout = config.number("timeoutSeconds", 300, 1, 3600);
        Properties properties = new Properties();
        properties.setProperty("user", config.required("username"));
        if (config.text("password") != null) properties.setProperty("password", config.text("password"));
        properties.setProperty("socketFactory", CheckedSocketFactory.class.getName());
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("loginTimeout", "15");
        properties.setProperty("socketTimeout", String.valueOf(timeout + 10));
        properties.setProperty("gssEncMode", "disable");
        properties.setProperty("readOnly", "true");
        properties.setProperty("ApplicationName", "nexo-ontology");
        properties.putAll(address.parameters());
        // Certificates are checked against the trust store of the server
        if (address.parameters().getOrDefault("sslmode", "").startsWith("verify")) {
            properties.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        }
        String url = "jdbc:postgresql://" + address.host() + ":" + address.port() + "/" + address.database();
        try (Connection connection = new org.postgresql.Driver().connect(url, properties)) {
            connection.setAutoCommit(false);   // needed for reading in portions
            try (var statement = connection.createStatement()) {
                statement.execute("SET statement_timeout = " + timeout * 1000L);
            }
            T result = work.run(connection);
            connection.rollback();
            return result;
        } catch (SQLException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof OntologyException expected) throw expected;
            }
            throw new ConnectorException("Database " + address.host() + ": " + e.getMessage(), e);
        }
    }

    private void refusePlatform(Address address) {
        if (platform == null || address.port() != platform.port()) return;
        try {
            Set<InetAddress> own = Set.copyOf(Arrays.asList(InetAddress.getAllByName(platform.host())));
            for (InetAddress target : InetAddress.getAllByName(address.host())) {
                if (own.contains(target)) throw ConnectorConfig.invalid("This is the database of the platform itself");
            }
        } catch (UnknownHostException e) {
            throw ConnectorConfig.invalid("Unknown host: " + address.host());
        }
    }

    private static Address address(ConnectorConfig config) {
        Matcher matcher = URL.matcher(config.required("url"));
        if (!matcher.matches()) {
            throw ConnectorConfig.invalid("url has to look like jdbc:postgresql://host:5432/database. Only PostgreSQL is supported.");
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        if (matcher.group(4) != null) {
            for (String pair : matcher.group(4).split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length != 2 || !PARAMETERS.contains(parts[0])) {
                    throw ConnectorConfig.invalid("The url parameter " + parts[0] + " is not allowed. Possible are " + PARAMETERS);
                }
                parameters.put(parts[0], parts[1]);
            }
        }
        if (!SSL_MODES.contains(parameters.getOrDefault("sslmode", "prefer"))) throw ConnectorConfig.invalid("sslmode has to be one of " + SSL_MODES);
        return new Address(matcher.group(1), port(matcher.group(2)), matcher.group(3), parameters);
    }

    private static int port(String text) {
        int port = text == null ? 5432 : Integer.parseInt(text);
        if (port < 1 || port > 65535) throw ConnectorConfig.invalid("The port has to be between 1 and 65535");
        return port;
    }

    /** What stands after FROM: a table or the query as a subquery. */
    private static String source(ConnectorConfig config) {
        String table = config.text("table"), query = config.text("query");
        if ((table == null) == (query == null)) throw ConnectorConfig.invalid("Give either a table or a query");
        if (table != null) {
            if (!IDENTIFIER.matcher(table).matches()) throw ConnectorConfig.invalid("table has to be a name such as public.customers");
            return String.join(".", Arrays.stream(table.split("\\.")).map(JdbcConnector::quoted).toList());
        }
        String single = query.replaceFirst(";\\s*$", "");
        if (single.contains(";") || !single.toLowerCase(Locale.ROOT).matches("(?s)\\s*(select|with)\\b.*")) {
            throw ConnectorConfig.invalid("query has to be one SELECT statement");
        }
        return "(" + single + "\n) AS source_query";
    }

    private static String quoted(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }
}
