package org.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.example.agents.LlmAgentClient;
import org.example.agents.SdlcAgentHandlers;
import org.example.db.ApprovalRepository;
import org.example.db.AuditEventRepository;
import org.example.db.DagNodeRepository;
import org.example.db.RunRepository;
import org.example.db.SchemaInitializer;
import org.example.db.SqliteConnectionFactory;
import org.example.engine.ContextLineageService;
import org.example.engine.DagSchedulerService;
import org.example.engine.ReplanAndRecoveryController;
import org.example.governance.HumanGateService;
import org.example.governance.PolicyGuardrailEngine;
import org.example.metrics.MetricsReportService;
import org.example.model.OrchestratorModels.ApprovalDecision;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.GovernanceApproval;
import org.example.model.OrchestratorModels.NodeStatus;
import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.RunStatus;
import org.example.model.OrchestratorModels.ScenarioType;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.Set;
import java.util.UUID;

public class Main {

    private static final Path URL_SHORTENER_ROOT = Path.of("workspace", "url-shortener");

    public static void main(String[] args) throws Exception {
        Path dbFile = Path.of("data", "orchestrator.db");
        Files.createDirectories(dbFile.getParent());
        Files.createDirectories(URL_SHORTENER_ROOT);

        SqliteConnectionFactory connectionFactory = new SqliteConnectionFactory(dbFile.toString());
        new SchemaInitializer(connectionFactory).initialize();

        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        RunRepository runRepo = new RunRepository(connectionFactory);
        DagNodeRepository nodeRepo = new DagNodeRepository(connectionFactory, objectMapper);
        ApprovalRepository approvalRepo = new ApprovalRepository(connectionFactory);
        AuditEventRepository auditRepo = new AuditEventRepository(connectionFactory);

        LlmAgentClient llmClient = LlmAgentClient.fromEnvironment(objectMapper);
        System.out.println("LLM Mode: " + (llmClient.isConfigured() ? "LIVE API" : "OFFLINE DETERMINISTIC FALLBACK (set LLM_API_KEY for live LLM)"));

        try (Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8)) {
            System.out.println("\nSelect Scenario to Execute:");
            System.out.println("  1) GREENFIELD  - Build URL shortener core APIs, caching, analytics & rate limiting");
            System.out.println("  2) BROWNFIELD  - Add link expiration, password protection & fix concurrent click race condition");
            System.out.println("  3) AMBIGUOUS   - 'Make the URL shortener enterprise-ready and prevent abuse'");
            System.out.print("Choice [1-3] (default 1): ");
            System.out.flush();
            String choice = scanner.nextLine().trim();

            ScenarioType scenario = switch (choice) {
                case "2" -> ScenarioType.BROWNFIELD;
                case "3" -> ScenarioType.AMBIGUOUS;
                default -> ScenarioType.GREENFIELD;
            };

            String scenarioFolderName = switch (scenario) {
                case BROWNFIELD -> "brownfield";
                case AMBIGUOUS -> "ambiguous";
                case GREENFIELD -> "greenfield";
            };

            Path targetWorkspace = URL_SHORTENER_ROOT.resolve(scenarioFolderName);
            Files.createDirectories(targetWorkspace);
            String baselineSha = ensureGitBaseline(targetWorkspace);

            String prompt = switch (scenario) {
                case GREENFIELD -> "Build a URL shortener service with POST /api/v1/urls, GET /{shortCode} redirect, click stats, caching, and rate limiting.";
                case BROWNFIELD -> "Extend existing URL shortener with link expiration (expiresAt), password-protected links, and fix concurrent click undercounting.";
                case AMBIGUOUS -> "Make the URL shortener enterprise-ready and prevent abuse.";
            };

            ContextLineageService lineageService = new ContextLineageService(nodeRepo, objectMapper, targetWorkspace);
            HumanGateService humanGateService = new HumanGateService(runRepo, nodeRepo, approvalRepo, auditRepo);
            ReplanAndRecoveryController recoveryController = new ReplanAndRecoveryController(
                    runRepo, nodeRepo, auditRepo, targetWorkspace, 3
            );
            PolicyGuardrailEngine policyEngine = new PolicyGuardrailEngine(
                    auditRepo,
                    targetWorkspace,
                    Set.of(
                            "org.springframework.boot:spring-boot-starter-web",
                            "org.springframework.boot:spring-boot-starter-data-jpa",
                            "org.springframework.boot:spring-boot-starter-data-redis",
                            "org.springframework.boot:spring-boot-starter-validation",
                            "org.springframework.boot:spring-boot-starter-test",
                            "org.bouncycastle:bcprov-jdk18on",
                            "de.mkammerer:argon2-jvm",
                            "org.xerial:sqlite-jdbc",
                            "org.postgresql:postgresql",
                            "com.fasterxml.jackson.core:jackson-databind",
                            "com.fasterxml.jackson.datatype:jackson-datatype-jsr310",
                            "org.junit.jupiter:junit-jupiter",
                            "org.junit.jupiter:junit-jupiter-api",
                            "org.junit.jupiter:junit-jupiter-engine",
                            "org.junit.jupiter:junit-jupiter-params",
                            "org.junit.platform:junit-platform-launcher"
                    ),
                    false
            );
            SdlcAgentHandlers agentHandlers = new SdlcAgentHandlers(
                    llmClient, lineageService, policyEngine, humanGateService, recoveryController, objectMapper, targetWorkspace
            );
            DagSchedulerService scheduler = new DagSchedulerService(
                    runRepo, nodeRepo, auditRepo, agentHandlers.buildHandlerMap(), 3
            );
            MetricsReportService metricsService = new MetricsReportService(runRepo, nodeRepo, auditRepo);

            UUID runId = startRun(runRepo, nodeRepo, scenario, prompt, baselineSha);
            System.out.println("\nStarted Run ID: " + runId + " (" + scenario + ") -> " + targetWorkspace);

            try {
                while (true) {
                    var outcome = scheduler.tick(runId);
                    System.out.println("Tick -> status=" + outcome.runStatus()
                            + " promoted=" + outcome.promotedToReady()
                            + " completed=" + outcome.completedNodes()
                            + " awaitingHuman=" + outcome.awaitingHumanNodes()
                            + " failed=" + outcome.failedNodes());

                    if (outcome.runStatus() == RunStatus.AWAITING_APPROVAL) {
                        for (GovernanceApproval pending : humanGateService.listPendingApprovals(runId)) {
                            System.out.println("\n=== HUMAN APPROVAL CHECKPOINT [" + pending.gateType() + "] ===");
                            System.out.println("Payload: " + pending.payloadSnapshotJson());
                            System.out.print("Decision [approve / modify / reject] (default approve): ");
                            System.out.flush();
                            String rawDecision = scanner.nextLine().trim().toLowerCase();
                            ApprovalDecision decision = switch (rawDecision) {
                                case "reject" -> ApprovalDecision.REJECTED;
                                case "modify" -> ApprovalDecision.MODIFIED;
                                default -> ApprovalDecision.APPROVED;
                            };
                            System.out.print("Reviewer note / guidance (optional): ");
                            System.out.flush();
                            String note = scanner.nextLine().trim();
                            humanGateService.decide(pending.id(), decision, note.isEmpty() ? null : note);
                        }
                    } else if (outcome.runStatus() == RunStatus.FAILED || outcome.runStatus() == RunStatus.REPLANNING) {
                        RunStatus recoveryStatus = recoveryController.handleFailures(runId);
                        System.out.println("Recovery controller -> " + recoveryStatus);
                        if (recoveryStatus == RunStatus.ROLLED_BACK || recoveryStatus == RunStatus.SAFE_STOPPED) {
                            break;
                        }
                    } else if (outcome.runStatus() == RunStatus.COMPLETED
                            || outcome.runStatus() == RunStatus.ROLLED_BACK
                            || outcome.runStatus() == RunStatus.SAFE_STOPPED) {
                        break;
                    }
                }

                var runMetrics = metricsService.summarizeRun(runId);
                System.out.println("\n=== RUN METRICS SUMMARY ===");
                System.out.println(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(runMetrics));
            } finally {
                scheduler.shutdown();
            }
        }
    }

    private static UUID startRun(
            RunRepository runRepo,
            DagNodeRepository nodeRepo,
            ScenarioType scenario,
            String prompt,
            String baselineSha
    ) {
        UUID runId = UUID.randomUUID();
        Instant now = Instant.now();
        runRepo.insert(new OrchestratorRun(runId, scenario, prompt, RunStatus.RUNNING, 1, baselineSha, now, now));

        List<DagNode> dag = new ArrayList<>();
        List<String> reqDeps = List.of();
        if (scenario == ScenarioType.BROWNFIELD) {
            dag.add(node(runId, 1, "CODEBASE_CONTEXT", List.of(), null, 1));
            reqDeps = List.of("CODEBASE_CONTEXT");
        }
        dag.add(node(runId, 1, "REQUIREMENTS", reqDeps, null, 2));
        dag.add(node(runId, 1, "CLARIFICATION_GATE", List.of("REQUIREMENTS"), null, 1));
        dag.add(node(runId, 1, "ARCHITECT", List.of("CLARIFICATION_GATE"), null, 2));
        dag.add(node(runId, 1, "DESIGN_APPROVAL_GATE", List.of("ARCHITECT"), null, 1));
        dag.add(node(runId, 1, "CODE_GEN", List.of("DESIGN_APPROVAL_GATE"), "build_parallel", 2));
        dag.add(node(runId, 1, "TEST_GEN", List.of("DESIGN_APPROVAL_GATE"), "build_parallel", 2));
        dag.add(node(runId, 1, "DOCS_GEN", List.of("DESIGN_APPROVAL_GATE"), "build_parallel", 2));
        dag.add(node(runId, 1, "VALIDATION_BARRIER", List.of("CODE_GEN", "TEST_GEN", "DOCS_GEN"), null, 2));
        dag.add(node(runId, 1, "RELEASE_APPROVAL_GATE", List.of("VALIDATION_BARRIER"), null, 1));
        dag.add(node(runId, 1, "RELEASE_READINESS", List.of("RELEASE_APPROVAL_GATE"), null, 1));

        nodeRepo.insertAll(dag);
        return runId;
    }

    private static DagNode node(UUID runId, int version, String key, List<String> deps, String group, int maxRetries) {
        return new DagNode(UUID.randomUUID(), runId, version, key, deps, group, NodeStatus.PENDING, 0, maxRetries, "{}", null, null);
    }

    private static String ensureGitBaseline(Path workspaceDir) {
        try {
            Path gitRoot = findGitRoot(workspaceDir);
            if (gitRoot == null) {
                gitRoot = URL_SHORTENER_ROOT;
                if (!Files.exists(gitRoot.resolve(".git"))) {
                    runGit(gitRoot, "git", "init");
                    runGit(gitRoot, "git", "config", "user.email", "orchestrator@example.com");
                    runGit(gitRoot, "git", "config", "user.name", "SDLC Orchestrator");
                }
            }
            if (!hasHeadCommit(gitRoot)) {
                Path readme = workspaceDir.resolve("README.md");
                if (!Files.exists(readme)) {
                    Files.writeString(readme, "# Target Workspace\n", StandardCharsets.UTF_8);
                }
                runGit(gitRoot, "git", "add", ".");
                runGit(gitRoot, "git", "commit", "-m", "Baseline workspace");
            }
            return runGit(gitRoot, "git", "rev-parse", "HEAD").trim();
        } catch (Exception ex) {
            return "";
        }
    }

    private static Path findGitRoot(Path start) {
        Path current = start.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    private static boolean hasHeadCommit(Path gitRoot) {
        try {
            runGit(gitRoot, "git", "rev-parse", "--verify", "HEAD");
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private static String runGit(Path dir, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("Git command failed: " + out);
        }
        return out;
    }
}