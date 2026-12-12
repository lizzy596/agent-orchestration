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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class DagSchedulerService {

    @FunctionalInterface
    public interface NodeExecutionHandler {
        NodeExecutionResult execute(OrchestratorRun run, DagNode node) throws Exception;
    }

    public record NodeExecutionResult(
            boolean success,
            boolean requiresHumanGate,
            boolean triggerReplan,
            String outputArtifactJson,
            String artifactHash,
            String errorSummary,
            String modelName,
            Integer promptTokens,
            Integer completionTokens
    ) {
        public static NodeExecutionResult passed(
                String outputArtifactJson,
                String artifactHash,
                String modelName,
                Integer promptTokens,
                Integer completionTokens
        ) {
            return new NodeExecutionResult(
                    true, false, false, outputArtifactJson, artifactHash,
                    null, modelName, promptTokens, completionTokens
            );
        }

        public static NodeExecutionResult awaitingHuman(
                String outputArtifactJson,
                String artifactHash,
                String modelName,
                Integer promptTokens,
                Integer completionTokens
        ) {
            return new NodeExecutionResult(
                    false, true, false, outputArtifactJson, artifactHash,
                    null, modelName, promptTokens, completionTokens
            );
        }

        public static NodeExecutionResult failed(
                String errorSummary,
                boolean triggerReplan,
                String modelName,
                Integer promptTokens,
                Integer completionTokens
        ) {
            return new NodeExecutionResult(
                    false, false, triggerReplan, null, null,
                    errorSummary, modelName, promptTokens, completionTokens
            );
        }
    }

    public record SchedulerTickOutcome(
            RunStatus runStatus,
            List<String> promotedToReady,
            List<String> completedNodes,
            List<String> awaitingHumanNodes,
            List<String> failedNodes,
            boolean replanRequested
    ) {}

    private final RunRepository runRepository;
    private final DagNodeRepository dagNodeRepository;
    private final AuditEventRepository auditEventRepository;
    private final Map<String, NodeExecutionHandler> handlersByNodeKey;
    private final ExecutorService executorService;

    public DagSchedulerService(
            RunRepository runRepository,
            DagNodeRepository dagNodeRepository,
            AuditEventRepository auditEventRepository,
            Map<String, NodeExecutionHandler> handlersByNodeKey,
            int maxParallelWorkers
    ) {
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.dagNodeRepository = Objects.requireNonNull(dagNodeRepository, "dagNodeRepository must not be null");
        this.auditEventRepository = Objects.requireNonNull(auditEventRepository, "auditEventRepository must not be null");
        this.handlersByNodeKey = Map.copyOf(Objects.requireNonNull(handlersByNodeKey, "handlersByNodeKey must not be null"));
        if (maxParallelWorkers < 1) {
            throw new IllegalArgumentException("maxParallelWorkers must be >= 1");
        }
        this.executorService = Executors.newFixedThreadPool(maxParallelWorkers);
    }

    /**
     * Advances a single scheduling cycle:
     * 1. Promotes PENDING/RETRYING nodes whose upstream dependencies are PASSED into READY.
     * 2. Executes all currently READY nodes in parallel (subject to worker pool size).
     * 3. Updates node/run states and records audit events.
     */
    public SchedulerTickOutcome tick(UUID runId) {
        OrchestratorRun run = runRepository.findById(runId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown runId: " + runId));

        int planVersion = run.activePlanVersion();
        List<DagNode> nodes = dagNodeRepository.findByRunAndPlanVersion(runId, planVersion);
        Map<String, DagNode> nodeByKey = nodes.stream()
                .collect(Collectors.toMap(DagNode::nodeKey, Function.identity()));

        List<String> promotedToReady = promoteEligibleNodes(run, nodes, nodeByKey);

        // Reload after promotion so newly READY nodes are included
        nodes = dagNodeRepository.findByRunAndPlanVersion(runId, planVersion);
        List<DagNode> readyNodes = nodes.stream()
                .filter(n -> n.status() == NodeStatus.READY)
                .toList();

        List<String> completedNodes = new ArrayList<>();
        List<String> awaitingHumanNodes = new ArrayList<>();
        List<String> failedNodes = new ArrayList<>();
        boolean replanRequested = false;

        if (!readyNodes.isEmpty()) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (DagNode node : readyNodes) {
                tasks.add(() -> {
                    NodeExecutionResult result = runSingleNode(run, node);
                    synchronized (completedNodes) {
                        if (result.success()) {
                            completedNodes.add(node.nodeKey());
                        } else if (result.requiresHumanGate()) {
                            awaitingHumanNodes.add(node.nodeKey());
                        } else {
                            failedNodes.add(node.nodeKey());
                        }
                    }
                    return null;
                });
            }

            try {
                List<Future<Void>> futures = executorService.invokeAll(tasks);
                for (Future<Void> future : futures) {
                    future.get();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while executing DAG nodes for run " + runId, ex);
            } catch (ExecutionException ex) {
                throw new IllegalStateException("Unexpected error during DAG node execution for run " + runId, ex.getCause());
            }

            // Check if any node requested a dynamic re-plan
            List<DagNode> postNodes = dagNodeRepository.findByRunAndPlanVersion(runId, planVersion);
            for (DagNode n : postNodes) {
                if (n.status() == NodeStatus.FAILED && n.errorSummary() != null && n.errorSummary().startsWith("REPLAN:")) {
                    replanRequested = true;
                }
            }
        }

        RunStatus nextRunStatus = computeRunStatus(run, dagNodeRepository.findByRunAndPlanVersion(runId, planVersion), replanRequested);
        runRepository.updateStatusAndVersion(runId, nextRunStatus, planVersion, Instant.now());

        return new SchedulerTickOutcome(
                nextRunStatus,
                promotedToReady,
                completedNodes,
                awaitingHumanNodes,
                failedNodes,
                replanRequested
        );
    }

    private List<String> promoteEligibleNodes(
            OrchestratorRun run,
            List<DagNode> nodes,
            Map<String, DagNode> nodeByKey
    ) {
        List<String> promoted = new ArrayList<>();
        Instant now = Instant.now();

        for (DagNode node : nodes) {
            if (node.status() != NodeStatus.PENDING && node.status() != NodeStatus.RETRYING) {
                continue;
            }
            boolean allDepsPassed = node.dependsOn().stream().allMatch(depKey -> {
                DagNode dep = nodeByKey.get(depKey);
                return dep != null && dep.status() == NodeStatus.PASSED;
            });

            if (allDepsPassed) {
                dagNodeRepository.updateExecutionState(
                        node.id(),
                        NodeStatus.READY,
                        node.attemptCount(),
                        node.inputLineageJson(),
                        node.outputArtifactJson(),
                        node.errorSummary()
                );
                promoted.add(node.nodeKey());
                auditEventRepository.append(new AuditEvent(
                        null,
                        run.id(),
                        node.nodeKey(),
                        run.activePlanVersion(),
                        AuditEventType.NODE_STARTED,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "{\"transition\":\"READY\"}",
                        now
                ));
            }
        }
        return promoted;
    }

    private NodeExecutionResult runSingleNode(OrchestratorRun run, DagNode node) {
        int nextAttempt = node.attemptCount() + 1;
        Instant startedAt = Instant.now();

        dagNodeRepository.updateExecutionState(
                node.id(),
                NodeStatus.RUNNING,
                nextAttempt,
                node.inputLineageJson(),
                node.outputArtifactJson(),
                null
        );

        NodeExecutionHandler handler = handlersByNodeKey.get(node.nodeKey());
        if (handler == null) {
            throw new IllegalStateException("No NodeExecutionHandler registered for nodeKey: " + node.nodeKey());
        }

        try {
            NodeExecutionResult result = handler.execute(run, node);
            long durationMs = Duration.between(startedAt, Instant.now()).toMillis();
            Instant finishedAt = Instant.now();

            if (result.success()) {
                dagNodeRepository.updateExecutionState(
                        node.id(),
                        NodeStatus.PASSED,
                        nextAttempt,
                        node.inputLineageJson(),
                        result.outputArtifactJson(),
                        null
                );
                auditEventRepository.append(new AuditEvent(
                        null, run.id(), node.nodeKey(), run.activePlanVersion(),
                        AuditEventType.NODE_COMPLETED, result.modelName(),
                        result.promptTokens(), result.completionTokens(), durationMs,
                        result.artifactHash(), result.outputArtifactJson(), finishedAt
                ));
            } else if (result.requiresHumanGate()) {
                dagNodeRepository.updateExecutionState(
                        node.id(),
                        NodeStatus.AWAITING_HUMAN,
                        nextAttempt,
                        node.inputLineageJson(),
                        result.outputArtifactJson(),
                        null
                );
                auditEventRepository.append(new AuditEvent(
                        null, run.id(), node.nodeKey(), run.activePlanVersion(),
                        AuditEventType.GATE_WAITING, result.modelName(),
                        result.promptTokens(), result.completionTokens(), durationMs,
                        result.artifactHash(), result.outputArtifactJson(), finishedAt
                ));
            } else {
                String errorMsg = result.triggerReplan()
                        ? "REPLAN:" + (result.errorSummary() == null ? "Upstream contract change requested" : result.errorSummary())
                        : result.errorSummary();

                dagNodeRepository.updateExecutionState(
                        node.id(),
                        NodeStatus.FAILED,
                        nextAttempt,
                        node.inputLineageJson(),
                        node.outputArtifactJson(),
                        errorMsg
                );
                auditEventRepository.append(new AuditEvent(
                        null, run.id(), node.nodeKey(), run.activePlanVersion(),
                        AuditEventType.NODE_FAILED, result.modelName(),
                        result.promptTokens(), result.completionTokens(), durationMs,
                        result.artifactHash(),
                        "{\"error\":" + jsonEscape(errorMsg) + ",\"replan\":" + result.triggerReplan() + "}",
                        finishedAt
                ));
            }
            return result;
        } catch (Exception ex) {
            long durationMs = Duration.between(startedAt, Instant.now()).toMillis();
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            dagNodeRepository.updateExecutionState(
                    node.id(),
                    NodeStatus.FAILED,
                    nextAttempt,
                    node.inputLineageJson(),
                    node.outputArtifactJson(),
                    msg
            );
            auditEventRepository.append(new AuditEvent(
                    null, run.id(), node.nodeKey(), run.activePlanVersion(),
                    AuditEventType.NODE_FAILED, null, null, null, durationMs,
                    null, "{\"exception\":" + jsonEscape(msg) + "}", Instant.now()
            ));
            return NodeExecutionResult.failed(msg, false, null, null, null);
        }
    }

    private static RunStatus computeRunStatus(OrchestratorRun currentRun, List<DagNode> nodes, boolean replanRequested) {
        if (currentRun.status() == RunStatus.ROLLED_BACK || currentRun.status() == RunStatus.SAFE_STOPPED) {
            return currentRun.status();
        }
        if (replanRequested) {
            return RunStatus.REPLANNING;
        }
        boolean anyAwaitingHuman = nodes.stream().anyMatch(n -> n.status() == NodeStatus.AWAITING_HUMAN);
        if (anyAwaitingHuman) {
            return RunStatus.AWAITING_APPROVAL;
        }
        boolean allPassed = !nodes.isEmpty() && nodes.stream().allMatch(n -> n.status() == NodeStatus.PASSED);
        if (allPassed) {
            return RunStatus.COMPLETED;
        }
        boolean anyFailed = nodes.stream().anyMatch(n -> n.status() == NodeStatus.FAILED);
        if (anyFailed) {
            return RunStatus.FAILED;
        }
        return RunStatus.RUNNING;
    }

    private static String jsonEscape(String raw) {
        if (raw == null) {
            return "null";
        }
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    public void shutdown() {
        executorService.shutdown();
    }

    public static Set<NodeStatus> terminalFailureStatuses() {
        return Set.of(NodeStatus.FAILED, NodeStatus.ROLLED_BACK);
    }
}
