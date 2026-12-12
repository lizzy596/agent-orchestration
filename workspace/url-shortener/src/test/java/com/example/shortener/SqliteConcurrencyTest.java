package com.example.shortener;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqliteConcurrencyTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void concurrentAtomicIncrementsAreNotLost() throws Exception {
        Path database = temporaryDirectory.resolve("clicks.db");
        String jdbcUrl = "jdbc:sqlite:" + database;
        int workers = 8;
        int incrementsPerWorker = 50;

        try (Connection connection = DriverManager.getConnection(jdbcUrl);
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("CREATE TABLE short_urls ("
                    + "short_code TEXT PRIMARY KEY NOT NULL, "
                    + "destination_url TEXT NOT NULL, "
                    + "total_clicks INTEGER NOT NULL DEFAULT 0 CHECK (total_clicks >= 0))");
            statement.execute("INSERT INTO short_urls(short_code, destination_url) "
                    + "VALUES ('Abc123xYz9', 'https://example.com/')");
        }

        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int worker = 0; worker < workers; worker++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try (Connection connection = DriverManager.getConnection(jdbcUrl);
                         PreparedStatement increment = connection.prepareStatement(
                                 "UPDATE short_urls SET total_clicks = total_clicks + 1 WHERE short_code = ?")) {
                        connection.setAutoCommit(false);
                        increment.setString(1, "Abc123xYz9");
                        for (int i = 0; i < incrementsPerWorker; i++) {
                            increment.executeUpdate();
                            connection.commit();
                        }
                    }
                    return null;
                }));
            }

            ready.await();
            start.countDown();
            for (Future<?> task : tasks) {
                task.get();
            }
        } finally {
            executor.shutdownNow();
        }

        try (Connection connection = DriverManager.getConnection(jdbcUrl);
             PreparedStatement query = connection.prepareStatement(
                     "SELECT total_clicks FROM short_urls WHERE short_code = ?")) {
            query.setString(1, "Abc123xYz9");
            try (ResultSet result = query.executeQuery()) {
                result.next();
                assertEquals((long) workers * incrementsPerWorker, result.getLong(1));
            }
        }
    }
}
