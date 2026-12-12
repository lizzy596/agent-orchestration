package org.example.db;

import org.example.model.OrchestratorModels.ApprovalDecision;
import org.example.model.OrchestratorModels.GateType;
import org.example.model.OrchestratorModels.GovernanceApproval;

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

public final class ApprovalRepository {
    private final SqliteConnectionFactory connectionFactory;

    public ApprovalRepository(SqliteConnectionFactory connectionFactory) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory must not be null");
    }

    public GovernanceApproval insert(GovernanceApproval approval) {
        String sql = """
                INSERT INTO governance_approvals (
                    id, run_id, node_id, gate_type, decision,
                    reviewer_note, payload_snapshot_json, created_at, decided_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, approval.id().toString());
            ps.setString(2, approval.runId().toString());
            ps.setString(3, approval.nodeId().toString());
            ps.setString(4, approval.gateType().name());
            ps.setString(5, approval.decision().name());
            ps.setString(6, approval.reviewerNote());
            ps.setString(7, approval.payloadSnapshotJson());
            ps.setString(8, approval.createdAt().toString());
            ps.setString(9, approval.decidedAt() == null ? null : approval.decidedAt().toString());
            ps.executeUpdate();
            return approval;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to insert governance_approval " + approval.id(), ex);
        }
    }

    public Optional<GovernanceApproval> findById(UUID approvalId) {
        String sql = """
                SELECT id, run_id, node_id, gate_type, decision,
                       reviewer_note, payload_snapshot_json, created_at, decided_at
                FROM governance_approvals
                WHERE id = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, approvalId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find governance_approval " + approvalId, ex);
        }
    }

    public List<GovernanceApproval> findPendingByRun(UUID runId) {
        String sql = """
                SELECT id, run_id, node_id, gate_type, decision,
                       reviewer_note, payload_snapshot_json, created_at, decided_at
                FROM governance_approvals
                WHERE run_id = ? AND decision = 'PENDING'
                ORDER BY created_at ASC
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                List<GovernanceApproval> pending = new ArrayList<>();
                while (rs.next()) {
                    pending.add(mapRow(rs));
                }
                return pending;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to find pending approvals for run " + runId, ex);
        }
    }

    public void recordDecision(UUID approvalId, ApprovalDecision decision, String reviewerNote, Instant decidedAt) {
        String sql = """
                UPDATE governance_approvals
                SET decision = ?, reviewer_note = ?, decided_at = ?
                WHERE id = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, decision.name());
            ps.setString(2, reviewerNote);
            ps.setString(3, decidedAt.toString());
            ps.setString(4, approvalId.toString());
            int updated = ps.executeUpdate();
            if (updated == 0) {
                throw new IllegalStateException("No governance_approval found with id " + approvalId);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record decision for governance_approval " + approvalId, ex);
        }
    }

    private static GovernanceApproval mapRow(ResultSet rs) throws SQLException {
        String decidedRaw = rs.getString("decided_at");
        return new GovernanceApproval(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("run_id")),
                UUID.fromString(rs.getString("node_id")),
                GateType.valueOf(rs.getString("gate_type")),
                ApprovalDecision.valueOf(rs.getString("decision")),
                rs.getString("reviewer_note"),
                rs.getString("payload_snapshot_json"),
                Instant.parse(rs.getString("created_at")),
                decidedRaw == null ? null : Instant.parse(decidedRaw)
        );
    }
}
