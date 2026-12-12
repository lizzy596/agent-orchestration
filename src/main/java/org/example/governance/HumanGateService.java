package org.example.governance;

import org.example.db.ApprovalRepository;
import org.example.db.AuditEventRepository;
import org.example.db.DagNodeRepository;
import org.example.db.RunRepository;
import org.example.model.OrchestratorModels.ApprovalDecision;
import org.example.model.OrchestratorModels.AuditEvent;
import org.example.model.OrchestratorModels.AuditEventType;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.GateType;
import org.example.model.OrchestratorModels.GovernanceApproval;
import org.example.model.OrchestratorModels.NodeStatus;
import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.RunStatus;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class HumanGateService {

    private final RunRepository runRepository;
    private final DagNodeRepository dagNodeRepository;
    private final ApprovalRepository approvalRepository;
    private final AuditEventRepository auditEventRepository;

    public HumanGateService(
            RunRepository runRepository,
            DagNodeRepository dagNodeRepository,
            ApprovalRepository approvalRepository,
            AuditEventRepository auditEventRepository
    ) {
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.dagNodeRepository = Objects.requireNonNull(dagNodeRepository, "dagNodeRepository must not be null");
        this.approvalRepository = Objects.requireNonNull(approvalRepository, "approvalRepository must not be null");
        this.auditEventRepository = Objects.requireNonNull(auditEventRepository, "auditEventRepository must not be null");
    }

    /**
     * Opens a pending human approval checkpoint for a node currently in AWAITING_HUMAN.
     */
    public GovernanceApproval openGate(
            UUID runId,
            int planVersion,
            String nodeKey,
            GateType gateType,
            String payloadSnapshotJson
    ) {
        DagNode node = dagNodeRepository.findNode(runId, planVersion, nodeKey)
                .orElseThrow(() -> new IllegalArgumentException("Node not found: " + nodeKey));

        Instant now = Instant.now();
        GovernanceApproval approval = new GovernanceApproval(
                UUID.randomUUID(),
                runId,
                node.id(),
                gateType,
                ApprovalDecision.PENDING,
                null,
                payloadSnapshotJson == null ? "{}" : payloadSnapshotJson,
                now,
                null
        );
        approvalRepository.insert(approval);

        if (node.status() != NodeStatus.AWAITING_HUMAN) {
            dagNodeRepository.updateExecutionState(
                    node.id(),
                    NodeStatus.AWAITING_HUMAN,
                    node.attemptCount(),
                    node.inputLineageJson(),
                    node.outputArtifactJson(),
                    node.errorSummary()
            );
        }
        runRepository.updateStatusAndVersion(runId, RunStatus.AWAITING_APPROVAL, planVersion, now);

        auditEventRepository.append(new AuditEvent(
                null, runId, nodeKey, planVersion,
                AuditEventType.GATE_WAITING, null, null, null, null, null,
                "{\"approvalId\":\"" + approval.id() + "\",\"gateType\":\"" + gateType.name() + "\"}",
                now
        ));

        return approval;
    }

    public List<GovernanceApproval> listPendingApprovals(UUID runId) {
        return approvalRepository.findPendingByRun(runId);
    }

    /**
     * Records a human decision on a pending approval gate:
     * - APPROVED / MODIFIED: marks the gate node PASSED, optionally appends reviewerNote into downstream lineage,
     *   and resumes the run to RUNNING if no other approvals are pending.
     * - REJECTED: marks the gate node FAILED with the reviewer note so ReplanAndRecoveryController can handle it.
     */
    public RunStatus decide(UUID approvalId, ApprovalDecision decision, String reviewerNote) {
        if (decision == null || decision == ApprovalDecision.PENDING) {
            throw new IllegalArgumentException("Decision must be APPROVED, MODIFIED, or REJECTED");
        }

        GovernanceApproval approval = approvalRepository.findById(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("Approval not found: " + approvalId));

        OrchestratorRun run = runRepository.findById(approval.runId())
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + approval.runId()));

        Instant now = Instant.now();
        approvalRepository.recordDecision(approvalId, decision, reviewerNote, now);

        List<DagNode> planNodes = dagNodeRepository.findByRunAndPlanVersion(run.id(), run.activePlanVersion());
        DagNode gateNode = planNodes.stream()
                .filter(n -> n.id().equals(approval.nodeId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Gate DAG node missing: " + approval.nodeId()));

        String updatedArtifactJson = mergeReviewerNoteIntoArtifact(gateNode.outputArtifactJson(), decision, reviewerNote);

        if (decision == ApprovalDecision.REJECTED) {
            dagNodeRepository.updateExecutionState(
                    gateNode.id(),
                    NodeStatus.FAILED,
                    gateNode.attemptCount(),
                    gateNode.inputLineageJson(),
                    updatedArtifactJson,
                    "REJECTED_AT_GATE:" + (reviewerNote == null ? "Rejected by human reviewer" : reviewerNote)
            );
        } else {
            dagNodeRepository.updateExecutionState(
                    gateNode.id(),
                    NodeStatus.PASSED,
                    gateNode.attemptCount(),
                    gateNode.inputLineageJson(),
                    updatedArtifactJson,
                    null
            );

            // Propagate human guidance/clarifications into immediate downstream nodes' inputLineageJson
            if (reviewerNote != null && !reviewerNote.isBlank()) {
                for (DagNode candidate : planNodes) {
                    if (candidate.dependsOn().contains(gateNode.nodeKey())) {
                        String enrichedLineage = appendHumanGuidance(candidate.inputLineageJson(), gateNode.nodeKey(), reviewerNote);
                        dagNodeRepository.updateExecutionState(
                                candidate.id(),
                                candidate.status(),
                                candidate.attemptCount(),
                                enrichedLineage,
                                candidate.outputArtifactJson(),
                                candidate.errorSummary()
                        );
                    }
                }
            }
        }

        auditEventRepository.append(new AuditEvent(
                null, run.id(), gateNode.nodeKey(), run.activePlanVersion(),
                AuditEventType.GATE_DECIDED, null, null, null, null, null,
                "{\"approvalId\":\"" + approval.id() + "\",\"decision\":\"" + decision.name()
                        + "\",\"note\":" + jsonEscape(reviewerNote) + "}",
                now
        ));

        boolean stillPending = !approvalRepository.findPendingByRun(run.id()).isEmpty();
        RunStatus nextRunStatus = stillPending ? RunStatus.AWAITING_APPROVAL : RunStatus.RUNNING;
        runRepository.updateStatusAndVersion(run.id(), nextRunStatus, run.activePlanVersion(), now);
        return nextRunStatus;
    }

    private static String mergeReviewerNoteIntoArtifact(String existingJson, ApprovalDecision decision, String note) {
        String base = (existingJson == null || existingJson.isBlank()) ? "{}" : existingJson.trim();
        String extra = "\"humanDecision\":\"" + decision.name() + "\",\"reviewerNote\":" + jsonEscape(note);
        if (base.endsWith("}")) {
            String inner = base.substring(0, base.length() - 1).trim();
            String sep = inner.endsWith("{") ? "" : ",";
            return inner + sep + extra + "}";
        }
        return "{" + extra + "}";
    }

    private static String appendHumanGuidance(String existingLineage, String gateKey, String note) {
        String base = (existingLineage == null || existingLineage.isBlank()) ? "{}" : existingLineage.trim();
        String extra = "\"humanGuidanceFrom_" + gateKey + "\":" + jsonEscape(note);
        if (base.endsWith("}")) {
            String inner = base.substring(0, base.length() - 1).trim();
            String sep = inner.endsWith("{") ? "" : ",";
            return inner + sep + extra + "}";
        }
        return "{" + extra + "}";
    }

    private static String jsonEscape(String raw) {
        if (raw == null) {
            return "null";
        }
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
