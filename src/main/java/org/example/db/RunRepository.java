package org.example.db;

import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.RunStatus;
import org.example.model.OrchestratorModels.ScenarioType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class RunRepository {
    private final SqliteConnectionFactory connectionFactory;

    public RunRepository(SqliteConnectionFactory connectionFactory) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory must not be null");
    }

    public OrchestratorRun insert(OrchestratorRun run) {
        String sql = """
                INSERT INTO orchestrator_runs (
                    id, scenario_type, raw_prompt, status,
                    active_plan_version, git_baseline_sha, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, run.id().toString());
            ps.setString(2, run.scenarioType().name());
            ps.setString(3, run.rawPrompt());
            ps.setString(4, run.status().name());
            ps.setInt(5, run.activePlanVersion());
            ps.setString(6, run.gitBaselineSha());
            ps.setString(7, run.createdAt().toString());
            ps.setString(8, run.updatedAt().toString());
            ps.executeUpdate();
            return run;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert orchestrator_run " + run.id(), ex);
        }
    }

    public Optional<OrchestratorRun> findById(UUID runId) {
        String sql = """
                SELECT id, scenario_type, raw_prompt, status,
                       active_plan_version, git_baseline_sha, created_at, updated_at
                FROM orchestrator_runs
                WHERE id = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load orchestrator_run " + runId, ex);
        }
    }

    public List<OrchestratorRun> findAll() {
        String sql = """
                SELECT id, scenario_type, raw_prompt, status,
                       active_plan_version, git_baseline_sha, created_at, updated_at
                FROM orchestrator_runs
                ORDER BY created_at DESC
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<OrchestratorRun> runs = new ArrayList<>();
            while (rs.next()) {
                runs.add(mapRow(rs));
            }
            return runs;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list orchestrator_runs", ex);
        }
    }

    public void updateStatusAndVersion(UUID runId, RunStatus status, int activePlanVersion, Instant updatedAt) {
        String sql = """
                UPDATE orchestrator_runs
                SET status = ?, active_plan_version = ?, updated_at = ?
                WHERE id = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setInt(2, activePlanVersion);
            ps.setString(3, updatedAt.toString());
            ps.setString(4, runId.toString());
            int updated = ps.executeUpdate();
            if (updated == 0) {
                throw new IllegalStateException("No orchestrator_run found with id " + runId);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update status for run " + runId, ex);
        }
    }

    private static OrchestratorRun mapRow(ResultSet rs) throws SQLException {
        return new OrchestratorRun(
                UUID.fromString(rs.getString("id")),
                ScenarioType.valueOf(rs.getString("scenario_type")),
                rs.getString("raw_prompt"),
                RunStatus.valueOf(rs.getString("status")),
                rs.getInt("active_plan_version"),
                rs.getString("git_baseline_sha"),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at"))
        );
    }
}
