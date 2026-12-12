package org.example.db;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

public final class SchemaInitializer {
    private static final String DEFAULT_SCHEMA_RESOURCE = "/schema.sql";

    private final SqliteConnectionFactory connectionFactory;
    private final String schemaResourcePath;

    public SchemaInitializer(SqliteConnectionFactory connectionFactory) {
        this(connectionFactory, DEFAULT_SCHEMA_RESOURCE);
    }

    public SchemaInitializer(SqliteConnectionFactory connectionFactory, String schemaResourcePath) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory must not be null");
        this.schemaResourcePath = Objects.requireNonNull(schemaResourcePath, "schemaResourcePath must not be null");
    }

    public void initialize() {
        String sql = loadSchemaSql(schemaResourcePath);
        try (Connection conn = connectionFactory.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                for (String statement : splitSqlStatements(sql)) {
                    stmt.execute(statement);
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to initialize SQLite schema from " + schemaResourcePath, ex);
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to open SQLite connection during schema initialization", ex);
        }
    }

    private static String loadSchemaSql(String resourcePath) {
        try (InputStream in = SchemaInitializer.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalArgumentException("Schema resource not found on classpath: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to read schema resource: " + resourcePath, ex);
        }
    }

    private static String[] splitSqlStatements(String sql) {
        // Strip single-line `--` comments first so semicolons inside comments don't split statements
        String withoutComments = sql.lines()
                .map(line -> {
                    int commentIdx = line.indexOf("--");
                    return commentIdx >= 0 ? line.substring(0, commentIdx) : line;
                })
                .reduce("", (a, b) -> a + "\n" + b);

        return java.util.Arrays.stream(withoutComments.split(";"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }
}
