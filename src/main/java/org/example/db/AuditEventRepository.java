package org.example.db;

import org.example.model.OrchestratorModels.AuditEvent;
import org.example.model.OrchestratorModels.AuditEventType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class AuditEventRepository {
    private final SqliteConnectionFactory connectionFactory;

    public AuditEventRepository(SqliteConnectionFactory connectionFactory) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory must not be null");
    }

    public void append(AuditEvent event) {
        String sql = """
                INSERT INTO audit_events (
                    run_id, node_key, plan_version, event_type, model_name,
                    prompt_tokens, completion_tokens, duration_ms,
                    artifact_hash, details_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, event.runId().toString());
            ps.setString(2, event.nodeKey());
            ps.setInt(3, event.planVersion());
            ps.setString(4, event.eventType().name());
            ps.setString(5, event.modelName());
            setNullableInt(ps, 6, event.promptTokens());
            setNullableInt(ps, 7, event.completionTokens());
            setNullableLong(ps, 8, event.durationMs());
            ps.setString(9, event.artifactHash());
            ps.setString(10, event.detailsJson());
            ps.setString(11, event.createdAt().toString());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to append audit_event for run " + event.runId(), ex);
        }
    }

    public List<AuditEvent> findByRun(UUID runId) {
        String sql = """
                SELECT id, run_id, node_key, plan_version, event_type, model_name,
                       prompt_tokens, completion_tokens, duration_ms,
                       artifact_hash, details_json, created_at
                FROM audit_events
                WHERE run_id = ?
                ORDER BY id ASC
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                List<AuditEvent> events = new ArrayList<>();
                while (rs.next()) {
                    events.add(mapRow(rs));
                }
                return events;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load audit_events for run " + runId, ex);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setLong(index, value);
        }
    }

    private static Integer getNullableInt(ResultSet rs, String column) throws SQLException {
        int val = rs.getInt(column);
        return rs.wasNull() ? null : val;
    }

    private static Long getNullableLong(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : val;
    }

    private static AuditEvent mapRow(ResultSet rs) throws SQLException {
        return new AuditEvent(
                rs.getLong("id"),
                UUID.fromString(rs.getString("run_id")),
                rs.getString("node_key"),
                rs.getInt("plan_version"),
                AuditEventType.valueOf(rs.getString("event_type")),
                rs.getString("model_name"),
                getNullableInt(rs, "prompt_tokens"),
                getNullableInt(rs, "completion_tokens"),
                getNullableLong(rs, "duration_ms"),
                rs.getString("artifact_hash"),
                rs.getString("details_json"),
                Instant.parse(rs.getString("created_at"))
        );
    }
}
