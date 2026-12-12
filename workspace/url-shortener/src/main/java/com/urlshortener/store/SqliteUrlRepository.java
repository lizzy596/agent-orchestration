package com.urlshortener.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

/** Plain JDBC repository. Every operation owns a short-lived SQLite connection. */
public final class SqliteUrlRepository {
    public static final int BUSY_TIMEOUT_MILLIS = 5_000;

    public record UrlRecord(String shortCode, String destinationUrl, long totalClicks) { }

    public static class StorageException extends RuntimeException {
        public StorageException(String message, Throwable cause) { super(message, cause); }
    }

    public static final class DuplicateCodeException extends StorageException {
        public DuplicateCodeException(String message, Throwable cause) { super(message, cause); }
    }

    private final Path databasePath;

    public SqliteUrlRepository(Path databasePath) {
        this.databasePath = databasePath.toAbsolutePath().normalize();
    }

    public void initialize() {
        try {
            Path parent = databasePath.getParent();
            if (parent != null) Files.createDirectories(parent);
            try (Connection connection = open(); Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                String schema;
                try (InputStream stream = getClass().getResourceAsStream("/db/schema.sql")) {
                    if (stream == null) throw new IOException("Database schema resource is missing");
                    schema = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
                for (String sql : schema.split(";")) {
                    if (!sql.isBlank()) statement.execute(sql.trim());
                }
            }
        } catch (IOException | SQLException ex) {
            throw new StorageException("Unable to initialize SQLite database", ex);
        }
    }

    public void insert(String shortCode, String destinationUrl) {
        String sql = "INSERT INTO urls(short_code, destination_url, total_clicks) VALUES (?, ?, 0)";
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, shortCode);
            statement.setString(2, destinationUrl);
            statement.executeUpdate();
        } catch (SQLException ex) {
            if (isUniqueConstraint(ex)) throw new DuplicateCodeException("Short-code collision", ex);
            throw new StorageException("Unable to persist URL mapping", ex);
        }
    }

    public Optional<String> findDestination(String shortCode) {
        String sql = "SELECT destination_url FROM urls WHERE short_code = ?";
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, shortCode);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(result.getString(1)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new StorageException("Unable to read URL mapping", ex);
        }
    }

    /** Returns false only when the mapping was deleted or absent between lookup and update. */
    public boolean incrementClicks(String shortCode) {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE urls SET total_clicks = total_clicks + 1 WHERE short_code = ?")) {
            statement.setString(1, shortCode);
            return statement.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new StorageException("Unable to increment click count", ex);
        }
    }

    public Optional<UrlRecord> findStats(String shortCode) {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT short_code, destination_url, total_clicks FROM urls WHERE short_code = ?")) {
            statement.setString(1, shortCode);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new UrlRecord(result.getString(1), result.getString(2), result.getLong(3)));
            }
        } catch (SQLException ex) {
            throw new StorageException("Unable to read URL statistics", ex);
        }
    }

    private Connection open() throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MILLIS);
        } catch (SQLException ex) {
            connection.close();
            throw ex;
        }
        return connection;
    }

    private static boolean isUniqueConstraint(SQLException ex) {
        for (SQLException current = ex; current != null; current = current.getNextException()) {
            if (current.getErrorCode() == 19 || (current.getMessage() != null
                    && current.getMessage().toLowerCase(java.util.Locale.ROOT).contains("unique constraint"))) return true;
        }
        return false;
    }
}
