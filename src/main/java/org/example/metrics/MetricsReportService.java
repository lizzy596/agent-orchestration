package org.example.metrics;

import org.example.db.AuditEventRepository;
import org.example.db.DagNodeRepository;
import org.example.db.RunRepository;
import org.example.model.OrchestratorModels.AuditEvent;
import org.example.model.OrchestratorModels.AuditEventType;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.RunStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class MetricsReportService {

    public record RunMetricsSummary(
            UUID runId,
            String scenarioType,
            RunStatus finalStatus,
            int activePlanVersion,
            int totalRetries,
            int replanCount,
            int rollbackCount,
            int policyViolationCount,
            long totalTokens,
            long wallClockDurationMs,
            long avgRecoveryTimeMs
    ) {}

    public record AggregateMetricsSummary(
            int totalRuns,
            int completedRuns,
            double taskSuccessRatePercent,
            double avgRetriesPerRun,
            double rollbackRatePercent,
            double replanRatePercent,
            double avgMttrMs,
            double avgEndToEndLatencyMs,
            List<RunMetricsSummary> perRunSummaries
    ) {}

    private final RunRepository runRepository;
    private final DagNodeRepository dagNodeRepository;
    private final AuditEventRepository auditEventRepository;

    public MetricsReportService(
            RunRepository runRepository,
            DagNodeRepository dagNodeRepository,
            AuditEventRepository auditEventRepository
    ) {
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.dagNodeRepository = Objects.requireNonNull(dagNodeRepository, "dagNodeRepository must not be null");
        this.auditEventRepository = Objects.requireNonNull(auditEventRepository, "auditEventRepository must not be null");
    }

    public RunMetricsSummary summarizeRun(UUID runId) {
        OrchestratorRun run = runRepository.findById(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));

        List<DagNode> nodes = dagNodeRepository.findByRunAndPlanVersion(runId, run.activePlanVersion());
        List<AuditEvent> events = auditEventRepository.findByRun(runId);

        int totalRetries = nodes.stream()
                .mapToInt(n -> Math.max(0, n.attemptCount() - 1))
                .sum();

        int replanCount = (int) events.stream()
                .filter(e -> e.eventType() == AuditEventType.REPLAN_TRIGGERED)
                .count();

        int rollbackCount = (int) events.stream()
                .filter(e -> e.eventType() == AuditEventType.ROLLBACK_EXECUTED)
                .count();

        int policyViolationCount = (int) events.stream()
                .filter(e -> e.eventType() == AuditEventType.POLICY_VIOLATION)
                .count();

        long totalTokens = events.stream()
                .mapToLong(e -> (e.promptTokens() == null ? 0L : e.promptTokens())
                        + (e.completionTokens() == null ? 0L : e.completionTokens()))
                .sum();

        Instant endTime = events.isEmpty() ? run.updatedAt() : events.get(events.size() - 1).createdAt();
        long wallClockMs = Math.max(0L, Duration.between(run.createdAt(), endTime).toMillis());

        long avgRecoveryMs = computeAverageRecoveryTimeMs(events);

        return new RunMetricsSummary(
                run.id(),
                run.scenarioType().name(),
                run.status(),
                run.activePlanVersion(),
                totalRetries,
                replanCount,
                rollbackCount,
                policyViolationCount,
                totalTokens,
                wallClockMs,
                avgRecoveryMs
        );
    }

    public AggregateMetricsSummary summarizeAllRuns() {
        List<OrchestratorRun> runs = runRepository.findAll();
        List<RunMetricsSummary> perRun = new ArrayList<>();

        for (OrchestratorRun run : runs) {
            perRun.add(summarizeRun(run.id()));
        }

        int totalRuns = perRun.size();
        int completedRuns = (int) perRun.stream()
                .filter(r -> r.finalStatus() == RunStatus.COMPLETED)
                .count();

        double successRate = totalRuns == 0 ? 0.0 : (completedRuns * 100.0) / totalRuns;
        double avgRetries = totalRuns == 0 ? 0.0 : perRun.stream().mapToInt(RunMetricsSummary::totalRetries).average().orElse(0.0);
        double rollbackRate = totalRuns == 0 ? 0.0
                : (perRun.stream().filter(r -> r.rollbackCount() > 0).count() * 100.0) / totalRuns;
        double replanRate = totalRuns == 0 ? 0.0
                : (perRun.stream().filter(r -> r.replanCount() > 0).count() * 100.0) / totalRuns;
        double avgMttr = perRun.stream()
                .mapToLong(RunMetricsSummary::avgRecoveryTimeMs)
                .filter(ms -> ms > 0)
                .average()
                .orElse(0.0);
        double avgLatency = totalRuns == 0 ? 0.0
                : perRun.stream().mapToLong(RunMetricsSummary::wallClockDurationMs).average().orElse(0.0);

        return new AggregateMetricsSummary(
                totalRuns,
                completedRuns,
                successRate,
                avgRetries,
                rollbackRate,
                replanRate,
                avgMttr,
                avgLatency,
                perRun
        );
    }

    private static long computeAverageRecoveryTimeMs(List<AuditEvent> events) {
        List<Long> recoveryDurations = new ArrayList<>();
        Instant openFailureAt = null;

        for (AuditEvent event : events) {
            if (event.eventType() == AuditEventType.NODE_FAILED) {
                if (openFailureAt == null) {
                    openFailureAt = event.createdAt();
                }
            } else if (event.eventType() == AuditEventType.NODE_COMPLETED && openFailureAt != null) {
                long ms = Math.max(0L, Duration.between(openFailureAt, event.createdAt()).toMillis());
                recoveryDurations.add(ms);
                openFailureAt = null;
            }
        }

        if (recoveryDurations.isEmpty()) {
            return 0L;
        }
        long sum = 0L;
        for (long d : recoveryDurations) {
            sum += d;
        }
        return sum / recoveryDurations.size();
    }
}
