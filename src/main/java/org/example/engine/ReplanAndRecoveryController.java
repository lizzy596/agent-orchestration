package org.example.engine;

import org.example.db.AuditEventRepository;
import org.example.db.DagNodeRepository;
import org.example.db.RunRepository;
import org.example.model.OrchestratorModels.AuditEvent;
import org.example.model.OrchestratorModels.AuditEventType;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.NodeStatus;
import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.RunStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class ReplanAndRecoveryController {

    private static final Set<String> DOWNSTREAM_OF_ARCHITECT = Set.of(
            "CODE_GEN",
            "TEST_GEN",
            "DOCS_GEN",
            "VALIDATION_BARRIER",
            "RELEASE_APPROVAL_GATE",
            "RELEASE_READINESS"
    );

    private final RunRepository runRepository;
    private final DagNodeRepository dagNodeRepository;
    private final AuditEventRepository auditEventRepository;
    private final Path targetRepoDir;
    private final int maxReplanVersions;

    public ReplanAndRecoveryController(
            RunRepository runRepository,
            DagNodeRepository dagNodeRepository,
            AuditEventRepository auditEventRepository,
            Path targetRepoDir,
            int maxReplanVersions
    ) {
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.dagNodeRepository = Objects.requireNonNull(dagNodeRepository, "dagNodeRepository must not be null");
        this.auditEventRepository = Objects.requireNonNull(auditEventRepository, "auditEventRepository must not be null");
        this.targetRepoDir = Objects.requireNonNull(targetRepoDir, "targetRepoDir must not be null");
        if (maxReplanVersions < 1) {
            throw new IllegalArgumentException("maxReplanVersions must be >= 1");
        }
        this.maxReplanVersions = maxReplanVersions;
    }

    /**
     * Handles failed nodes after a scheduler tick:
     * - If a node requested a dynamic re-plan, creates plan_version + 1 (up to maxReplanVersions).
     * - Otherwise, schedules bounded retries for failed nodes that still have attempts remaining.
     * - If retry limits are exceeded, rolls back the target repo to gitBaselineSha and marks ROLLED_BACK.
     */
    public RunStatus handleFailures(UUID runId) {
        OrchestratorRun run = runRepository.findById(runId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown runId: " + runId));

        int currentVersion = run.activePlanVersion();
        List<DagNode> currentNodes = dagNodeRepository.findByRunAndPlanVersion(runId, currentVersion);
        List<DagNode> failedNodes = currentNodes.stream()
                .filter(n -> n.status() == NodeStatus.FAILED)
                .toList();

        if (failedNodes.isEmpty()) {
            return run.status();
        }

        boolean anyReplanRequested = failedNodes.stream()
                .anyMatch(n -> n.errorSummary() != null && n.errorSummary().startsWith("REPLAN:"));

        if (anyReplanRequested) {
            return triggerDynamicReplan(run, currentNodes, failedNodes);
        }

        boolean anyRetryScheduled = false;
        boolean anyExhausted = false;
        Instant now = Instant.now();

        for (DagNode failed : failedNodes) {
            if (failed.attemptCount() < failed.maxRetries()) {
                dagNodeRepository.updateExecutionState(
                        failed.id(),
                        NodeStatus.RETRYING,
                        failed.attemptCount(),
                        failed.inputLineageJson(),
                        failed.outputArtifactJson(),
                        failed.errorSummary()
                );
                auditEventRepository.append(new AuditEvent(
                        null, run.id(), failed.nodeKey(), currentVersion,
                        AuditEventType.RETRY_SCHEDULED, null, null, null, null, null,
                        "{\"attempt\":" + failed.attemptCount() + ",\"maxRetries\":" + failed.maxRetries() + "}",
                        now
                ));
                anyRetryScheduled = true;
            } else {
                anyExhausted = true;
            }
        }

        if (anyRetryScheduled && !anyExhausted) {
            runRepository.updateStatusAndVersion(runId, RunStatus.RUNNING, currentVersion, now);
            return RunStatus.RUNNING;
        }

        // Retries exhausted -> rollback working tree to baseline SHA
        return rollbackAndMarkStatus(run, RunStatus.ROLLED_BACK, "Retry budget exhausted");
    }

    /**
     * Creates a new plan version (activePlanVersion + 1), marks invalidated downstream nodes,
     * re-opens ARCHITECT (and DESIGN_APPROVAL_GATE), and passes failure/conflict context forward.
     */
    public RunStatus triggerDynamicReplan(OrchestratorRun run, List<DagNode> currentNodes, List<DagNode> failedNodes) {
        int nextVersion = run.activePlanVersion() + 1;
        Instant now = Instant.now();

        if (nextVersion > maxReplanVersions) {
            return rollbackAndMarkStatus(run, RunStatus.ROLLED_BACK, "Max re-plan versions exceeded");
        }

        String replanReason = failedNodes.stream()
                .map(DagNode::errorSummary)
                .filter(s -> s != null && s.startsWith("REPLAN:"))
                .map(s -> s.substring("REPLAN:".length()))
                .findFirst()
                .orElse("Upstream contract invalidated");

        List<DagNode> nextVersionNodes = new ArrayList<>();
        for (DagNode existing : currentNodes) {
            boolean isArchitect = "ARCHITECT".equals(existing.nodeKey());
            boolean isDesignGate = "DESIGN_APPROVAL_GATE".equals(existing.nodeKey());
            boolean isDownstream = DOWNSTREAM_OF_ARCHITECT.contains(existing.nodeKey());

            NodeStatus nextStatus;
            String nextLineage = existing.inputLineageJson();
            String nextArtifact = existing.outputArtifactJson();
            String nextError = null;

            if (isArchitect) {
                nextStatus = NodeStatus.PENDING;
                nextLineage = appendReplanContext(existing.inputLineageJson(), replanReason);
                nextArtifact = null;
            } else if (isDesignGate || isDownstream) {
                nextStatus = NodeStatus.INVALIDATED;
                nextArtifact = null;
            } else {
                // Keep upstream PASSED nodes (e.g., REQUIREMENTS / CLARIFICATION_GATE)
                nextStatus = existing.status();
            }

            nextVersionNodes.add(new DagNode(
                    UUID.randomUUID(),
                    run.id(),
                    nextVersion,
                    existing.nodeKey(),
                    existing.dependsOn(),
                    existing.parallelGroup(),
                    nextStatus,
                    0,
                    existing.maxRetries(),
                    nextLineage,
                    nextArtifact,
                    nextError
            ));
        }

        // After marking INVALIDATED, transition DESIGN_APPROVAL_GATE and downstream nodes to PENDING
        // so they can execute once ARCHITECT passes and design is re-approved
        List<DagNode> normalizedNextNodes = nextVersionNodes.stream()
                .map(n -> n.status() == NodeStatus.INVALIDATED
                        ? new DagNode(
                        n.id(), n.runId(), n.planVersion(), n.nodeKey(), n.dependsOn(),
                        n.parallelGroup(), NodeStatus.PENDING, n.attemptCount(), n.maxRetries(),
                        n.inputLineageJson(), n.outputArtifactJson(), n.errorSummary()
                )
                        : n)
                .toList();

        dagNodeRepository.insertAll(normalizedNextNodes);
        runRepository.updateStatusAndVersion(run.id(), RunStatus.REPLANNING, nextVersion, now);

        auditEventRepository.append(new AuditEvent(
                null, run.id(), "ARCHITECT", nextVersion,
                AuditEventType.REPLAN_TRIGGERED, null, null, null, null, null,
                "{\"fromVersion\":" + run.activePlanVersion() + ",\"toVersion\":" + nextVersion
                        + ",\"reason\":" + jsonEscape(replanReason) + "}",
                now
        ));

        return RunStatus.REPLANNING;
    }

    /**
     * Immediately halts a run on severe policy/safety violations without destroying evidence.
     */
    public RunStatus safeStop(UUID runId, String nodeKey, String reason) {
        OrchestratorRun run = runRepository.findById(runId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown runId: " + runId));
        Instant now = Instant.now();

        runRepository.updateStatusAndVersion(runId, RunStatus.SAFE_STOPPED, run.activePlanVersion(), now);
        auditEventRepository.append(new AuditEvent(
                null, runId, nodeKey, run.activePlanVersion(),
                AuditEventType.SAFE_STOP, null, null, null, null, null,
                "{\"reason\":" + jsonEscape(reason) + "}",
                now
        ));
        return RunStatus.SAFE_STOPPED;
    }

    /**
     * Resets the target git repository to the run's baseline commit SHA and records ROLLBACK_EXECUTED.
     */
    public RunStatus rollbackAndMarkStatus(OrchestratorRun run, RunStatus targetStatus, String reason) {
        Instant now = Instant.now();
        if (run.gitBaselineSha() != null && !run.gitBaselineSha().isBlank()) {
            runGitCommand("reset", "--hard", run.gitBaselineSha());
            runGitCommand("clean", "-fd");
        }
        runRepository.updateStatusAndVersion(run.id(), targetStatus, run.activePlanVersion(), now);
        auditEventRepository.append(new AuditEvent(
                null, run.id(), null, run.activePlanVersion(),
                AuditEventType.ROLLBACK_EXECUTED, null, null, null, null, null,
                "{\"targetStatus\":\"" + targetStatus.name() + "\",\"baselineSha\":\""
                        + run.gitBaselineSha() + "\",\"reason\":" + jsonEscape(reason) + "}",
                now
        ));
        return targetStatus;
    }

    private void runGitCommand(String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(targetRepoDir.toFile());
        pb.redirectErrorStream(true);

        try {
            Process process = pb.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException("Git command failed (" + String.join(" ", command) + "): " + output);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running git command", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to execute git command in " + targetRepoDir, ex);
        }
    }

    private static String appendReplanContext(String existingLineageJson, String replanReason) {
        String base = (existingLineageJson == null || existingLineageJson.isBlank()) ? "{}" : existingLineageJson.trim();
        if (base.endsWith("}")) {
            String withoutBrace = base.substring(0, base.length() - 1).trim();
            String separator = withoutBrace.endsWith("{") ? "" : ",";
            return withoutBrace + separator + "\"replanReason\":" + jsonEscape(replanReason) + "}";
        }
        return "{\"replanReason\":" + jsonEscape(replanReason) + "}";
    }

    private static String jsonEscape(String raw) {
        if (raw == null) {
            return "null";
        }
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
