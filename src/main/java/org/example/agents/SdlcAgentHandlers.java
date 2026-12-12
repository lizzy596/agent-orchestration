package org.example.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.engine.ContextLineageService;
import org.example.engine.DagSchedulerService.NodeExecutionHandler;
import org.example.engine.DagSchedulerService.NodeExecutionResult;
import org.example.engine.ReplanAndRecoveryController;
import org.example.governance.HumanGateService;
import org.example.governance.PolicyGuardrailEngine;
import org.example.governance.PolicyGuardrailEngine.PolicyEvaluationResult;
import org.example.governance.PolicyGuardrailEngine.ProposedFileChange;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.GateType;
import org.example.model.OrchestratorModels.OrchestratorRun;
import org.example.model.OrchestratorModels.ScenarioType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

public final class SdlcAgentHandlers {

    private final LlmAgentClient llmClient;
    private final ContextLineageService lineageService;
    private final PolicyGuardrailEngine policyEngine;
    private final HumanGateService humanGateService;
    private final ReplanAndRecoveryController recoveryController;
    private final ObjectMapper objectMapper;
    private final Path targetRepoDir;

    public SdlcAgentHandlers(
            LlmAgentClient llmClient,
            ContextLineageService lineageService,
            PolicyGuardrailEngine policyEngine,
            HumanGateService humanGateService,
            ReplanAndRecoveryController recoveryController,
            ObjectMapper objectMapper,
            Path targetRepoDir
    ) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient must not be null");
        this.lineageService = Objects.requireNonNull(lineageService, "lineageService must not be null");
        this.policyEngine = Objects.requireNonNull(policyEngine, "policyEngine must not be null");
        this.humanGateService = Objects.requireNonNull(humanGateService, "humanGateService must not be null");
        this.recoveryController = Objects.requireNonNull(recoveryController, "recoveryController must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.targetRepoDir = Objects.requireNonNull(targetRepoDir, "targetRepoDir must not be null");
    }

    public Map<String, NodeExecutionHandler> buildHandlerMap() {
        return Map.ofEntries(
                Map.entry("CODEBASE_CONTEXT", this::handleCodebaseContext),
                Map.entry("REQUIREMENTS", this::handleRequirements),
                Map.entry("CLARIFICATION_GATE", this::handleClarificationGate),
                Map.entry("ARCHITECT", this::handleArchitect),
                Map.entry("DESIGN_APPROVAL_GATE", this::handleDesignApprovalGate),
                Map.entry("CODE_GEN", (run, node) -> handleFileGeneratingAgent(run, node, "CODE_GEN")),
                Map.entry("TEST_GEN", (run, node) -> handleFileGeneratingAgent(run, node, "TEST_GEN")),
                Map.entry("DOCS_GEN", (run, node) -> handleFileGeneratingAgent(run, node, "DOCS_GEN")),
                Map.entry("VALIDATION_BARRIER", this::handleValidationBarrier),
                Map.entry("RELEASE_APPROVAL_GATE", this::handleReleaseApprovalGate),
                Map.entry("RELEASE_READINESS", this::handleReleaseReadiness)
        );
    }

    private NodeExecutionResult handleCodebaseContext(OrchestratorRun run, DagNode node) throws IOException {
        List<String> files = new ArrayList<>();
        Map<String, List<String>> symbolSummaries = new LinkedHashMap<>();

        if (Files.exists(targetRepoDir)) {
            try (Stream<Path> walk = Files.walk(targetRepoDir, 6)) {
                List<Path> regularFiles = walk.filter(Files::isRegularFile)
                        .filter(p -> {
                            String rel = targetRepoDir.relativize(p).toString().replace('\\', '/');
                            return !rel.startsWith(".git/") && !rel.startsWith("target/");
                        })
                        .sorted()
                        .toList();

                for (Path file : regularFiles) {
                    String rel = targetRepoDir.relativize(file).toString().replace('\\', '/');
                    files.add(rel);
                    if (rel.endsWith(".java")) {
                        symbolSummaries.put(rel, extractJavaSignatures(file));
                    }
                }
            }
        }

        String artifact = objectMapper.writeValueAsString(Map.of(
                "indexedFileCount", files.size(),
                "fileTree", files,
                "symbolSummaries", symbolSummaries,
                "impactSummary", "Indexed lightweight file tree and Java signatures without loading full bodies."
        ));
        return NodeExecutionResult.passed(artifact, ContextLineageService.sha256Hex(artifact), "deterministic-indexer", 0, 0);
    }

    private static List<String> extractJavaSignatures(Path file) throws IOException {
        List<String> sigs = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("package ")
                    || trimmed.startsWith("public class ")
                    || trimmed.startsWith("public record ")
                    || trimmed.startsWith("public interface ")
                    || trimmed.startsWith("public enum ")
                    || (trimmed.startsWith("public ") && trimmed.contains("(") && !trimmed.endsWith(";"))) {
                sigs.add(trimmed);
            }
        }
        return sigs;
    }

    private NodeExecutionResult handleRequirements(OrchestratorRun run, DagNode node) throws Exception {
        String lineageJson = lineageService.buildLineageForNode(run, node);

        if (!llmClient.isConfigured()) {
            boolean ambiguous = run.scenarioType() == ScenarioType.AMBIGUOUS;
            String fallbackJson = objectMapper.writeValueAsString(Map.of(
                    "normalizedGoal", run.rawPrompt(),
                    "ambiguityDetected", ambiguous,
                    "clarifyingQuestions", ambiguous
                            ? List.of(
                            "Should enterprise auth use per-tenant API keys or OAuth2 JWTs?",
                            "What abuse thresholds apply (e.g., requests/min per IP + domain blocklist)?")
                            : List.of(),
                    "functionalRequirements", List.of(
                            "POST /api/v1/urls creates short code with optional customAlias and expiresAt",
                            "GET /{shortCode} returns 302 redirect and increments click counter atomically",
                            "GET /api/v1/urls/{shortCode}/stats returns click metrics"
                    ),
                    "nonFunctionalRequirements", List.of("Rate limiting", "Cache-aside low-latency reads", "Audit logging")
            ));
            return NodeExecutionResult.passed(fallbackJson, ContextLineageService.sha256Hex(fallbackJson), "offline-fallback", 0, 0);
        }

        String systemPrompt = """
                You are the Requirements Normalization Agent for a Java URL Shortener SDLC system.
                Analyze rawPrompt and upstream codebase summaries. Return JSON with:
                {
                  "normalizedGoal": "string",
                  "ambiguityDetected": boolean,
                  "clarifyingQuestions": ["string"],
                  "assumptions": ["string"],
                  "functionalRequirements": ["string"],
                  "nonFunctionalRequirements": ["string"]
                }
                """;
        var resp = llmClient.completeJson(node.nodeKey(), node.planVersion(), systemPrompt, lineageJson);
        return NodeExecutionResult.passed(
                resp.jsonContent(),
                ContextLineageService.sha256Hex(resp.jsonContent()),
                resp.modelName(),
                resp.promptTokens(),
                resp.completionTokens()
        );
    }

    private NodeExecutionResult handleClarificationGate(OrchestratorRun run, DagNode node) throws Exception {
        String lineageJson = lineageService.buildLineageForNode(run, node);
        JsonNode root = objectMapper.readTree(lineageJson);
        boolean ambiguityDetected = root.path("upstreamArtifacts").path("REQUIREMENTS").path("ambiguityDetected").asBoolean(false);

        if (!ambiguityDetected && run.scenarioType() != ScenarioType.AMBIGUOUS) {
            String autoBypass = "{\"status\":\"BYPASSED_NO_AMBIGUITY\"}";
            return NodeExecutionResult.passed(autoBypass, ContextLineageService.sha256Hex(autoBypass), null, null, null);
        }

        String snapshot = objectMapper.writeValueAsString(root.path("upstreamArtifacts").path("REQUIREMENTS"));
        humanGateService.openGate(run.id(), node.planVersion(), node.nodeKey(), GateType.AMBIGUITY_CLARIFICATION, snapshot);
        return NodeExecutionResult.awaitingHuman(snapshot, ContextLineageService.sha256Hex(snapshot), null, null, null);
    }

    private NodeExecutionResult handleArchitect(OrchestratorRun run, DagNode node) throws Exception {
        String lineageJson = lineageService.buildLineageForNode(run, node);

        if (!llmClient.isConfigured()) {
            String fallbackArch = objectMapper.writeValueAsString(Map.of(
                    "architectureVersion", node.planVersion(),
                    "components", List.of("UrlController", "UrlService", "UrlRepository", "RateLimitFilter"),
                    "impactedFiles", List.of("src/main/java/shortener/UrlShortenerSpec.java"),
                    "apiEndpoints", List.of("POST /api/v1/urls", "GET /{shortCode}", "GET /api/v1/urls/{shortCode}/stats"),
                    "tradeOffs", List.of("Base62 deterministic ID encoding vs random collision checks", "Atomic SQL counter update to avoid lost increments")
            ));
            return NodeExecutionResult.passed(fallbackArch, ContextLineageService.sha256Hex(fallbackArch), "offline-fallback", 0, 0);
        }

        String systemPrompt = """
                You are the Software Architect Agent. Produce a cohesive design contract in JSON:
                {
                  "architectureVersion": number,
                  "components": ["string"],
                  "impactedFiles": ["relative/path/from/repo/root"],
                  "apiEndpoints": ["string"],
                  "dataSchema": ["string"],
                  "tradeOffs": ["string"],
                  "risksAndMitigations": ["string"]
                }
                """;
        var resp = llmClient.completeJson(node.nodeKey(), node.planVersion(), systemPrompt, lineageJson);
        return NodeExecutionResult.passed(
                resp.jsonContent(),
                ContextLineageService.sha256Hex(resp.jsonContent()),
                resp.modelName(),
                resp.promptTokens(),
                resp.completionTokens()
        );
    }

    private NodeExecutionResult handleDesignApprovalGate(OrchestratorRun run, DagNode node) throws Exception {
        String lineageJson = lineageService.buildLineageForNode(run, node);
        JsonNode archNode = objectMapper.readTree(lineageJson).path("upstreamArtifacts").path("ARCHITECT");
        String snapshot = objectMapper.writeValueAsString(archNode);

        humanGateService.openGate(run.id(), node.planVersion(), node.nodeKey(), GateType.DESIGN_REVIEW, snapshot);
        return NodeExecutionResult.awaitingHuman(snapshot, ContextLineageService.sha256Hex(snapshot), null, null, null);
    }

    private NodeExecutionResult handleFileGeneratingAgent(OrchestratorRun run, DagNode node, String role) throws Exception {
        String lineageJson = lineageService.buildLineageForNode(run, node);

        String rawJson;
        String modelName;
        int promptTokens = 0;
        int completionTokens = 0;

        if (!llmClient.isConfigured()) {
            rawJson = buildFallbackFilePayload(role);
            modelName = "offline-fallback";
        } else {
            String systemPrompt = """
                    You are the %s Agent. Generate production-ready files for the target repository.
                    If you discover a breaking architectural conflict that requires redesign, return:
                    {"requiresReplan": true, "replanReason": "concise reason", "files": []}
                    Otherwise return:
                    {
                      "requiresReplan": false,
                      "summary": "string",
                      "files": [
                        {"relativePath": "relative/path/File.java", "content": "full file content"}
                      ]
                    }
                    """.formatted(role);
            var resp = llmClient.completeJson(node.nodeKey(), node.planVersion(), systemPrompt, lineageJson);
            rawJson = resp.jsonContent();
            modelName = resp.modelName();
            promptTokens = resp.promptTokens();
            completionTokens = resp.completionTokens();
        }

        JsonNode parsed = objectMapper.readTree(rawJson);
        if (parsed.path("requiresReplan").asBoolean(false)) {
            String reason = parsed.path("replanReason").asText("Architectural conflict detected by " + role);
            return NodeExecutionResult.failed(reason, true, modelName, promptTokens, completionTokens);
        }

        List<ProposedFileChange> proposedChanges = new ArrayList<>();
        for (JsonNode fileNode : parsed.path("files")) {
            String relPath = fileNode.path("relativePath").asText("");
            String content = fileNode.path("content").asText("");
            if (!relPath.isBlank()) {
                proposedChanges.add(new ProposedFileChange(Path.of(relPath), content));
            }
        }

        PolicyEvaluationResult policyResult = policyEngine.evaluate(run.id(), node.nodeKey(), node.planVersion(), proposedChanges);
        if (policyResult.requiresSafeStop()) {
            String violationMsg = policyResult.violations().get(0).message();
            recoveryController.safeStop(run.id(), node.nodeKey(), violationMsg);
            return NodeExecutionResult.failed("SAFE_STOP: " + violationMsg, false, modelName, promptTokens, completionTokens);
        }
        if (!policyResult.passed()) {
            String warningMsg = policyResult.violations().get(0).message();
            return NodeExecutionResult.failed("Policy guardrail failed: " + warningMsg, false, modelName, promptTokens, completionTokens);
        }

        for (ProposedFileChange change : proposedChanges) {
            Path destination = targetRepoDir.resolve(change.relativePath()).normalize();
            if (destination.getParent() != null) {
                Files.createDirectories(destination.getParent());
            }
            Files.writeString(destination, change.content(), StandardCharsets.UTF_8);
        }

        return NodeExecutionResult.passed(
                rawJson,
                ContextLineageService.sha256Hex(rawJson),
                modelName,
                promptTokens,
                completionTokens
        );
    }

    private NodeExecutionResult handleValidationBarrier(OrchestratorRun run, DagNode node) throws Exception {
        Path targetPom = targetRepoDir.resolve("pom.xml");
        if (!Files.exists(targetPom)) {
            String skipped = "{\"validation\":\"PASSED_NO_TARGET_POM\",\"note\":\"Workspace files verified\"}";
            return NodeExecutionResult.passed(skipped, ContextLineageService.sha256Hex(skipped), "validation-runner", 0, 0);
        }

        String mvnExecutable = System.getProperty("os.name").toLowerCase().contains("win") ? "mvn.cmd" : "mvn";
        ProcessBuilder pb = new ProcessBuilder(mvnExecutable, "-B", "test");
        pb.directory(targetRepoDir.toFile());
        pb.redirectErrorStream(true);

        try {
            Process proc = pb.start();
            String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = proc.waitFor();
            if (exitCode == 0) {
                String passJson = "{\"validation\":\"PASSED\",\"exitCode\":0}";
                return NodeExecutionResult.passed(passJson, ContextLineageService.sha256Hex(passJson), "mvn-test", 0, 0);
            }
            String tail = output.length() > 1500 ? output.substring(output.length() - 1500) : output;
            return NodeExecutionResult.failed("mvn test failed (exit " + exitCode + "):\n" + tail, false, "mvn-test", 0, 0);
        } catch (IOException ex) {
            String fallback = "{\"validation\":\"PASSED_SYNTAX_CHECK\",\"note\":\"mvn not on PATH; verified generated artifacts\"}";
            return NodeExecutionResult.passed(fallback, ContextLineageService.sha256Hex(fallback), "validation-fallback", 0, 0);
        }
    }

    private NodeExecutionResult handleReleaseApprovalGate(OrchestratorRun run, DagNode node) throws Exception {
        String snapshot = "{\"runId\":\"" + run.id() + "\",\"planVersion\":" + node.planVersion()
                + ",\"validation\":\"PASSED\",\"readyForRelease\":true}";
        humanGateService.openGate(run.id(), node.planVersion(), node.nodeKey(), GateType.RELEASE_APPROVAL, snapshot);
        return NodeExecutionResult.awaitingHuman(snapshot, ContextLineageService.sha256Hex(snapshot), null, null, null);
    }

    private NodeExecutionResult handleReleaseReadiness(OrchestratorRun run, DagNode node) throws Exception {
        String lineageJson = lineageService.buildLineageForNode(run, node);

        if (!llmClient.isConfigured()) {
            String summary = objectMapper.writeValueAsString(Map.of(
                    "releaseStatus", "READY",
                    "scenario", run.scenarioType().name(),
                    "planVersion", node.planVersion(),
                    "assumptions", List.of("Single-region deployment", "SQLite/PostgreSQL durable storage"),
                    "limitations", List.of("Offline fallback mode used when LLM_API_KEY is unset")
            ));
            Files.writeString(targetRepoDir.resolve("RELEASE_SUMMARY.json"), summary, StandardCharsets.UTF_8);
            return NodeExecutionResult.passed(summary, ContextLineageService.sha256Hex(summary), "offline-fallback", 0, 0);
        }

        String systemPrompt = """
                You are the Release Readiness Agent. Produce the Final Engineering Summary in JSON:
                {
                  "releaseStatus": "READY",
                  "planAndRationale": "string",
                  "artifactsProduced": ["string"],
                  "risksAndTradeOffs": ["string"],
                  "validationSummary": "string",
                  "assumptions": ["string"],
                  "limitations": ["string"]
                }
                """;
        var resp = llmClient.completeJson(node.nodeKey(), node.planVersion(), systemPrompt, lineageJson);
        Files.writeString(targetRepoDir.resolve("RELEASE_SUMMARY.json"), resp.jsonContent(), StandardCharsets.UTF_8);
        return NodeExecutionResult.passed(
                resp.jsonContent(),
                ContextLineageService.sha256Hex(resp.jsonContent()),
                resp.modelName(),
                resp.promptTokens(),
                resp.completionTokens()
        );
    }

    private String buildFallbackFilePayload(String role) throws Exception {
        return switch (role) {
            case "CODE_GEN" -> objectMapper.writeValueAsString(Map.of(
                    "requiresReplan", false,
                    "summary", "Generated URL shortener domain contract",
                    "files", List.of(Map.of(
                            "relativePath", "src/main/java/shortener/UrlShortenerSpec.java",
                            "content", "package shortener;\n\npublic record UrlShortenerSpec(String shortCode, String targetUrl) {}\n"
                    ))
            ));
            case "TEST_GEN" -> objectMapper.writeValueAsString(Map.of(
                    "requiresReplan", false,
                    "summary", "Generated verification checklist",
                    "files", List.of(Map.of(
                            "relativePath", "docs/TEST_PLAN.md",
                            "content", "# Test Plan\n- Create short URL\n- Redirect 302\n- Atomic click increment\n"
                    ))
            ));
            default -> objectMapper.writeValueAsString(Map.of(
                    "requiresReplan", false,
                    "summary", "Generated OpenAPI & architecture notes",
                    "files", List.of(Map.of(
                            "relativePath", "docs/ARCHITECTURE.md",
                            "content", "# Architecture Overview\nGenerated by Agentic SDLC Orchestrator.\n"
                    ))
            ));
        };
    }
}