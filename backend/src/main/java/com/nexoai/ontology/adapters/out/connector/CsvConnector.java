package com.nexoai.ontology.adapters.out.connector;

import com.nexoai.ontology.core.connector.ConnectorConfig;
import com.nexoai.ontology.core.connector.ConnectorException;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSourceConnector;
import com.nexoai.ontology.core.connector.SourceRow;
import com.nexoai.ontology.core.files.FileStorage;
import com.opencsv.CSVReader;
import com.opencsv.CSVReaderBuilder;
import com.opencsv.RFC4180ParserBuilder;
import com.opencsv.exceptions.CsvValidationException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Reads an uploaded CSV file (RFC 4180) with a header line.
 *
 * <pre>{"fileId": "…", "idColumn": "id", "delimiter": ";", "encoding": "windows-1252"}</pre>
 */
@Component
@RequiredArgsConstructor
class CsvConnector implements DataSourceConnector {

    private static final Set<String> ENCODINGS = Set.of("UTF-8", "ISO-8859-1", "WINDOWS-1252", "UTF-16");
    private static final int SAMPLE = 200;

    private final FileStorage files;

    @Override
    public ConnectorType type() {
        return ConnectorType.CSV;
    }

    @Override
    public Set<String> secrets() {
        return Set.of();
    }

    @Override
    public void validate(ConnectorConfig config) {
        file(config);
        if (config.names("idColumn").isEmpty()) throw ConnectorConfig.invalid("idColumn is required: a column with a stable id");
        delimiter(config);
        encoding(config);
    }

    @Override
    public String target(ConnectorConfig config) {
        return "";
    }

    @Override
    public String test(ConnectorConfig config) {
        var file = files.get(file(config));
        try (CSVReader reader = open(config)) {
            return file.name() + ", " + header(reader, config).length + " columns";
        } catch (IOException e) {
            throw unreadable(e);
        }
    }

    @Override
    public SourceSchema inspect(ConnectorConfig config) {
        ColumnTypes types = new ColumnTypes();
        try (CSVReader reader = open(config)) {
            String[] header = header(reader, config);
            String[] line;
            int rows = 0;
            while (rows++ < SAMPLE && (line = reader.readNextSilently()) != null) {
                if (line.length == header.length) types.add(row(header, line));
            }
            if (types.columns().isEmpty()) types.add(row(header, new String[header.length]));
        } catch (IOException e) {
            throw unreadable(e);
        }
        return new SourceSchema(types.columns(), List.of());
    }

    @Override
    public Fetched fetch(ConnectorConfig config, String cursor, Sink sink) {
        List<String> id = config.names("idColumn");
        try (CSVReader reader = open(config)) {
            String[] header = header(reader, config);
            for (String column : id) {
                if (!List.of(header).contains(column)) throw new ConnectorException("The file has no column " + column);
            }
            String[] line;
            while ((line = reader.readNext()) != null) {
                if (line.length == 1 && line[0].isBlank()) continue;
                if (line.length == header.length) sink.accept(SourceRow.of(row(header, line), id));
                else sink.reject(new SourceRow(null, raw(line)), "Line " + reader.getLinesRead() + " has " + line.length + " values instead of " + header.length);
            }
        } catch (IOException | CsvValidationException e) {
            throw unreadable(e);
        }
        return new Fetched(null, true);
    }

    private CSVReader open(ConnectorConfig config) throws IOException {
        InputStream in = new BufferedInputStream(files.open(file(config)), 1 << 16);
        if (encoding(config).equals(StandardCharsets.UTF_8)) skipByteOrderMark(in);
        // A wrong encoding is an error, not a file full of replacement characters
        var decoder = encoding(config).newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        return new CSVReaderBuilder(new InputStreamReader(in, decoder))
                .withCSVParser(new RFC4180ParserBuilder().withSeparator(delimiter(config)).build()).build();
    }

    private static void skipByteOrderMark(InputStream in) throws IOException {
        in.mark(3);
        if (in.read() != 0xEF || in.read() != 0xBB || in.read() != 0xBF) in.reset();
    }

    private static String[] header(CSVReader reader, ConnectorConfig config) throws IOException {
        String[] header;
        try {
            header = reader.readNext();
        } catch (CsvValidationException e) {
            throw unreadable(e);
        }
        if (header == null) throw new ConnectorException("The file is empty");
        Set<String> names = new HashSet<>();
        for (int i = 0; i < header.length; i++) {
            header[i] = header[i].trim();
            if (header[i].isEmpty()) header[i] = "column_" + (i + 1);
            if (!names.add(header[i])) throw new ConnectorException("The column " + header[i] + " occurs twice");
        }
        return header;
    }

    /** An empty value means that there is none. */
    private static ObjectNode row(String[] header, String[] line) {
        ObjectNode row = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i < header.length; i++) {
            if (line[i] == null || line[i].isBlank()) row.putNull(header[i]);
            else row.put(header[i], line[i]);
        }
        return row;
    }

    private static ObjectNode raw(String[] line) {
        ObjectNode row = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i < line.length; i++) row.put("column_" + (i + 1), line[i]);
        return row;
    }

    private static UUID file(ConnectorConfig config) {
        try {
            return UUID.fromString(config.required("fileId"));
        } catch (IllegalArgumentException e) {
            throw ConnectorConfig.invalid("fileId has to be the id of an uploaded file");
        }
    }

    private static char delimiter(ConnectorConfig config) {
        String delimiter = config.values().path("delimiter").asString(",");
        if (delimiter.equals("\\t")) return '\t';
        if (delimiter.length() != 1 || "\"\r\n".contains(delimiter)) throw ConnectorConfig.invalid("delimiter has to be one character");
        return delimiter.charAt(0);
    }

    private static Charset encoding(ConnectorConfig config) {
        String name = config.text("encoding", "UTF-8").toUpperCase();
        if (!ENCODINGS.contains(name)) throw ConnectorConfig.invalid("encoding has to be one of " + ENCODINGS);
        return Charset.forName(name);
    }

    private static ConnectorException unreadable(Exception e) {
        return new ConnectorException(e instanceof java.nio.charset.CharacterCodingException
                ? "The file has another encoding than the data source says" : "The file cannot be read: " + e.getMessage(), e);
    }
}
