package org.example.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.example.db.ApprovalRepository;
import org.example.db.AuditEventRepository;
import org.example.db.DagNodeRepository;
import org.example.db.RunRepository;
import org.example.db.SchemaInitializer;
import org.example.db.SqliteConnectionFactory;
import org.example.engine.DagSchedulerService.NodeExecutionResult;
import org.example.engine.DagSchedulerService.SchedulerTickOutcome;
import org.example.governance.HumanGateService;
import org.example.metrics.MetricsReportService;
import org.example.model.OrchestratorModels.ApprovalDecision;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.GateType;
import org.example.model.OrchestratorModels.GovernanceApproval;
import org.example.model.OrchestratorModels.NodeStatus;
import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.RunStatus;
import org.example.model.OrchestratorModels.ScenarioType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrchestratorEngineTest {

    @TempDir
    Path tempDir;

    private Path targetRepoDir;
    private String baselineSha;
    private RunRepository runRepository;
    private DagNodeRepository dagNodeRepository;
    private ApprovalRepository approvalRepository;
    private AuditEventRepository auditEventRepository;
    private HumanGateService humanGateService;
    private ReplanAndRecoveryController recoveryController;
    private MetricsReportService metricsReportService;
    private DagSchedulerService scheduler;

    @BeforeEach
    void setUp() throws Exception {
        Path dbPath = tempDir.resolve("test-orchestrator.db");
        SqliteConnectionFactory connectionFactory = new SqliteConnectionFactory(dbPath.toString());
        new SchemaInitializer(connectionFactory).initialize();

        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        this.runRepository = new RunRepository(connectionFactory);
        this.dagNodeRepository = new DagNodeRepository(connectionFactory, objectMapper);
        this.approvalRepository = new ApprovalRepository(connectionFactory);
        this.auditEventRepository = new AuditEventRepository(connectionFactory);
        this.humanGateService = new HumanGateService(runRepository, dagNodeRepository, approvalRepository, auditEventRepository);

        this.targetRepoDir = tempDir.resolve("target-repo");
        Files.createDirectories(targetRepoDir);
        Files.writeString(targetRepoDir.resolve("README.md"), "# URL Shortener\n", StandardCharsets.UTF_8);
        initGitRepo(targetRepoDir);
        this.baselineSha = readHeadSha(targetRepoDir);

        this.recoveryController = new ReplanAndRecoveryController(
                runRepository, dagNodeRepository, auditEventRepository, targetRepoDir, 3
        );
        this.metricsReportService = new MetricsReportService(runRepository, dagNodeRepository, auditEventRepository);
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    @Test
    void parallelBranchesSynchronizeAtBarrierAndCompleteAfterHumanGates() {
        UUID runId = UUID.randomUUID();
        Instant now = Instant.now();
        runRepository.insert(new OrchestratorRun(
                runId, ScenarioType.GREENFIELD, "Build URL shortener",
                RunStatus.RUNNING, 1, baselineSha, now, now
        ));

        dagNodeRepository.insertAll(List.of(
                node(runId, 1, "REQUIREMENTS", List.of(), null, NodeStatus.PENDING, 2),
                node(runId, 1, "ARCHITECT", List.of("REQUIREMENTS"), null, NodeStatus.PENDING, 2),
                node(runId, 1, "DESIGN_APPROVAL_GATE", List.of("ARCHITECT"), null, NodeStatus.PENDING, 1),
                node(runId, 1, "CODE_GEN", List.of("DESIGN_APPROVAL_GATE"), "build_parallel", NodeStatus.PENDING, 2),
                node(runId, 1, "TEST_GEN", List.of("DESIGN_APPROVAL_GATE"), "build_parallel", NodeStatus.PENDING, 2),
                node(runId, 1, "DOCS_GEN", List.of("DESIGN_APPROVAL_GATE"), "build_parallel", NodeStatus.PENDING, 2),
                node(runId, 1, "VALIDATION_BARRIER", List.of("CODE_GEN", "TEST_GEN", "DOCS_GEN"), null, NodeStatus.PENDING, 2),
                node(runId, 1, "RELEASE_APPROVAL_GATE", List.of("VALIDATION_BARRIER"), null, NodeStatus.PENDING, 1),
                node(runId, 1, "RELEASE_READINESS", List.of("RELEASE_APPROVAL_GATE"), null, NodeStatus.PENDING, 2)
        ));

        Map<String, DagSchedulerService.NodeExecutionHandler> handlers = Map.of(
                "REQUIREMENTS", (r, n) -> NodeExecutionResult.passed("{\"req\":\"ok\"}", "h1", "test-model", 10, 20),
                "ARCHITECT", (r, n) -> NodeExecutionResult.passed("{\"arch\":\"ok\"}", "h2", "test-model", 15, 25),
                "DESIGN_APPROVAL_GATE", (r, n) -> {
                    humanGateService.openGate(r.id(), n.planVersion(), n.nodeKey(), GateType.DESIGN_REVIEW, "{\"plan\":\"v1\"}");
                    return NodeExecutionResult.awaitingHuman("{\"gate\":\"design\"}", null, null, null, null);
                },
                "CODE_GEN", (r, n) -> NodeExecutionResult.passed("{\"code\":\"ok\"}", "h3", "test-model", 30, 60),
                "TEST_GEN", (r, n) -> NodeExecutionResult.passed("{\"tests\":\"ok\"}", "h4", "test-model", 25, 50),
                "DOCS_GEN", (r, n) -> NodeExecutionResult.passed("{\"docs\":\"ok\"}", "h5", "test-model", 20, 40),
                "VALIDATION_BARRIER", (r, n) -> NodeExecutionResult.passed("{\"mvn\":\"PASS\"}", "h6", null, null, null),
                "RELEASE_APPROVAL_GATE", (r, n) -> {
                    humanGateService.openGate(r.id(), n.planVersion(), n.nodeKey(), GateType.RELEASE_APPROVAL, "{\"release\":\"v1.0.0\"}");
                    return NodeExecutionResult.awaitingHuman("{\"gate\":\"release\"}", null, null, null, null);
                },
                "RELEASE_READINESS", (r, n) -> NodeExecutionResult.passed("{\"ready\":true}", "h7", "test-model", 10, 15)
        );

        scheduler = new DagSchedulerService(runRepository, dagNodeRepository, auditEventRepository, handlers, 3);

        // Tick 1: REQUIREMENTS -> Tick 2: ARCHITECT -> Tick 3: DESIGN_APPROVAL_GATE pauses for human
        scheduler.tick(runId);
        scheduler.tick(runId);
        SchedulerTickOutcome gate1Outcome = scheduler.tick(runId);
        assertEquals(RunStatus.AWAITING_APPROVAL, gate1Outcome.runStatus());

        GovernanceApproval designApproval = humanGateService.listPendingApprovals(runId).get(0);
        humanGateService.decide(designApproval.id(), ApprovalDecision.APPROVED, "Looks good");

        // Tick 4: CODE_GEN, TEST_GEN, DOCS_GEN run in parallel
        SchedulerTickOutcome parallelOutcome = scheduler.tick(runId);
        assertTrue(parallelOutcome.completedNodes().containsAll(List.of("CODE_GEN", "TEST_GEN", "DOCS_GEN")));

        // Tick 5: VALIDATION_BARRIER -> Tick 6: RELEASE_APPROVAL_GATE pauses for human
        scheduler.tick(runId);
        SchedulerTickOutcome gate2Outcome = scheduler.tick(runId);
        assertEquals(RunStatus.AWAITING_APPROVAL, gate2Outcome.runStatus());

        GovernanceApproval releaseApproval = humanGateService.listPendingApprovals(runId).get(0);
        humanGateService.decide(releaseApproval.id(), ApprovalDecision.APPROVED, "Ship it");

        // Tick 7: RELEASE_READINESS -> COMPLETED
        SchedulerTickOutcome finalOutcome = scheduler.tick(runId);
        assertEquals(RunStatus.COMPLETED, finalOutcome.runStatus());

        var summary = metricsReportService.summarizeRun(runId);
        assertEquals(RunStatus.COMPLETED, summary.finalStatus());
        assertEquals(0, summary.totalRetries());
        assertTrue(summary.totalTokens() > 0);
    }

    @Test
    void retriesThenRollsBackDirtyWorkingTreeWhenExhausted() throws Exception {
        UUID runId = UUID.randomUUID();
        Instant now = Instant.now();
        runRepository.insert(new OrchestratorRun(
                runId, ScenarioType.BROWNFIELD, "Add expiration",
                RunStatus.RUNNING, 1, baselineSha, now, now
        ));

        dagNodeRepository.insertAll(List.of(
                node(runId, 1, "CODE_GEN", List.of(), null, NodeStatus.PENDING, 1)
        ));

        AtomicInteger calls = new AtomicInteger();
        Map<String, DagSchedulerService.NodeExecutionHandler> handlers = Map.of(
                "CODE_GEN", (r, n) -> {
                    calls.incrementAndGet();
                    Files.writeString(targetRepoDir.resolve("README.md"), "# Dirty unapproved edit\n", StandardCharsets.UTF_8);
                    return NodeExecutionResult.failed("Compilation failure", false, "test-model", 10, 10);
                }
        );

        scheduler = new DagSchedulerService(runRepository, dagNodeRepository, auditEventRepository, handlers, 1);

        // Attempt 1 fails -> handleFailures schedules retry (attemptCount=1 < maxRetries=1 is false -> rolls back)
        scheduler.tick(runId);
        RunStatus statusAfterExhaustion = recoveryController.handleFailures(runId);

        assertEquals(RunStatus.ROLLED_BACK, statusAfterExhaustion);
        assertEquals("# URL Shortener\n", Files.readString(targetRepoDir.resolve("README.md"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(targetRepoDir.resolve("README.md.bak")));
        assertEquals(1, calls.get());
    }

    private static DagNode node(
            UUID runId,
            int planVersion,
            String nodeKey,
            List<String> dependsOn,
            String parallelGroup,
            NodeStatus status,
            int maxRetries
    ) {
        return new DagNode(
                UUID.randomUUID(), runId, planVersion, nodeKey,
                dependsOn, parallelGroup, status, 0, maxRetries,
                "{}", null, null
        );
    }

    private static void initGitRepo(Path dir) throws Exception {
        runCmd(dir, "git", "init");
        runCmd(dir, "git", "config", "user.email", "test@example.com");
        runCmd(dir, "git", "config", "user.name", "Test User");
        runCmd(dir, "git", "add", ".");
        runCmd(dir, "git", "commit", "-m", "init");
    }

    private static String readHeadSha(Path dir) throws Exception {
        return runCmd(dir, "git", "rev-parse", "HEAD").trim();
    }

    private static String runCmd(Path dir, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("Command failed (" + String.join(" ", cmd) + "): " + out);
        }
        return out;
    }
}
