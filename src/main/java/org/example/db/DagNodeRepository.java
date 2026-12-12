package org.example.db;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.NodeStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class DagNodeRepository {
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final SqliteConnectionFactory connectionFactory;
    private final ObjectMapper objectMapper;

    public DagNodeRepository(SqliteConnectionFactory connectionFactory, ObjectMapper objectMapper) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public void insertAll(List<DagNode> nodes) {
        String sql = """
                INSERT INTO dag_nodes (
                    id, run_id, plan_version, node_key, depends_on_json,
                    parallel_group, status, attempt_count, max_retries,
                    input_lineage_json, output_artifact_json, error_summary
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = connectionFactory.getConnection()) {
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (DagNode node : nodes) {
                    ps.setString(1, node.id().toString());
                    ps.setString(2, node.runId().toString());
                    ps.setInt(3, node.planVersion());
                    ps.setString(4, node.nodeKey());
                    ps.setString(5, toJson(node.dependsOn()));
                    ps.setString(6, node.parallelGroup());
                    ps.setString(7, node.status().name());
                    ps.setInt(8, node.attemptCount());
                    ps.setInt(9, node.maxRetries());
                    ps.setString(10, node.inputLineageJson());
                    ps.setString(11, node.outputArtifactJson());
                    ps.setString(12, node.errorSummary());
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("Failed to insert batch of dag_nodes", ex);
            } finally {
                conn.setAutoCommit(prevAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to open connection while inserting dag_nodes", ex);
        }
    }

    public List<DagNode> findByRunAndPlanVersion(UUID runId, int planVersion) {
        String sql = """
                SELECT id, run_id, plan_version, node_key, depends_on_json,
                       parallel_group, status, attempt_count, max_retries,
                       input_lineage_json, output_artifact_json, error_summary
                FROM dag_nodes
                WHERE run_id = ? AND plan_version = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId.toString());
            ps.setInt(2, planVersion);
            try (ResultSet rs = ps.executeQuery()) {
                List<DagNode> nodes = new ArrayList<>();
                while (rs.next()) {
                    nodes.add(mapRow(rs));
                }
                return nodes;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load dag_nodes for run " + runId + " plan " + planVersion, ex);
        }
    }

    public Optional<DagNode> findNode(UUID runId, int planVersion, String nodeKey) {
        String sql = """
                SELECT id, run_id, plan_version, node_key, depends_on_json,
                       parallel_group, status, attempt_count, max_retries,
                       input_lineage_json, output_artifact_json, error_summary
                FROM dag_nodes
                WHERE run_id = ? AND plan_version = ? AND node_key = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId.toString());
            ps.setInt(2, planVersion);
            ps.setString(3, nodeKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load dag_node " + nodeKey + " for run " + runId, ex);
        }
    }

    public void updateExecutionState(
            UUID nodeId,
            NodeStatus status,
            int attemptCount,
            String inputLineageJson,
            String outputArtifactJson,
            String errorSummary
    ) {
        String sql = """
                UPDATE dag_nodes
                SET status = ?, attempt_count = ?, input_lineage_json = ?,
                    output_artifact_json = ?, error_summary = ?
                WHERE id = ?
                """;
        try (Connection conn = connectionFactory.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setInt(2, attemptCount);
            ps.setString(3, inputLineageJson);
            ps.setString(4, outputArtifactJson);
            ps.setString(5, errorSummary);
            ps.setString(6, nodeId.toString());
            int updated = ps.executeUpdate();
            if (updated == 0) {
                throw new IllegalStateException("No dag_node found with id " + nodeId);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update dag_node " + nodeId, ex);
        }
    }

    private DagNode mapRow(ResultSet rs) throws SQLException {
        return new DagNode(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("run_id")),
                rs.getInt("plan_version"),
                rs.getString("node_key"),
                fromJsonStringList(rs.getString("depends_on_json")),
                rs.getString("parallel_group"),
                NodeStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"),
                rs.getInt("max_retries"),
                rs.getString("input_lineage_json"),
                rs.getString("output_artifact_json"),
                rs.getString("error_summary")
        );
    }

    private String toJson(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize dependency list to JSON", ex);
        }
    }

    private List<String> fromJsonStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize dependency list from JSON: " + json, ex);
        }
    }
}
