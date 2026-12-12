package org.example.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrchestratorModels {

    public enum ScenarioType { GREENFIELD, BROWNFIELD, AMBIGUOUS }

    public enum RunStatus {
        RUNNING, AWAITING_APPROVAL, REPLANNING, ROLLED_BACK, SAFE_STOPPED, COMPLETED, FAILED
    }

    public enum NodeStatus {
        PENDING, BLOCKED, READY, RUNNING, AWAITING_HUMAN, RETRYING, INVALIDATED, PASSED, FAILED, ROLLED_BACK
    }

    public enum GateType {
        AMBIGUITY_CLARIFICATION, DESIGN_REVIEW, HIGH_RISK_OVERRIDE, RELEASE_APPROVAL
    }

    public enum ApprovalDecision {
        PENDING, APPROVED, REJECTED, MODIFIED
    }

    public enum AuditEventType {
        NODE_STARTED, NODE_COMPLETED, NODE_FAILED, RETRY_SCHEDULED, REPLAN_TRIGGERED,
        POLICY_VIOLATION, GATE_WAITING, GATE_DECIDED, ROLLBACK_EXECUTED, SAFE_STOP
    }

    public record OrchestratorRun(
            UUID id,
            ScenarioType scenarioType,
            String rawPrompt,
            RunStatus status,
            int activePlanVersion,
            String gitBaselineSha,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record DagNode(
            UUID id,
            UUID runId,
            int planVersion,
            String nodeKey,
            List<String> dependsOn,
            String parallelGroup,
            NodeStatus status,
            int attemptCount,
            int maxRetries,
            String inputLineageJson,
            String outputArtifactJson,
            String errorSummary
    ) {}

    public record GovernanceApproval(
            UUID id,
            UUID runId,
            UUID nodeId,
            GateType gateType,
            ApprovalDecision decision,
            String reviewerNote,
            String payloadSnapshotJson,
            Instant createdAt,
            Instant decidedAt
    ) {}

    public record AuditEvent(
            Long id,
            UUID runId,
            String nodeKey,
            int planVersion,
            AuditEventType eventType,
            String modelName,
            Integer promptTokens,
            Integer completionTokens,
            Long durationMs,
            String artifactHash,
            String detailsJson,
            Instant createdAt
    ) {}
}
