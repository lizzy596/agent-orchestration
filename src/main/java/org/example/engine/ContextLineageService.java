package org.example.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.example.db.DagNodeRepository;
import org.example.model.OrchestratorModels.DagNode;
import org.example.model.OrchestratorModels.NodeStatus;
import org.example.model.OrchestratorModels.OrchestratorRun;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class ContextLineageService {

    private static final int MAX_HYDRATED_FILES = 10;
    private static final int MAX_CHARS_PER_FILE = 12_000;

    private final DagNodeRepository dagNodeRepository;
    private final ObjectMapper objectMapper;
    private final Path targetRepoDir;

    public ContextLineageService(DagNodeRepository dagNodeRepository, ObjectMapper objectMapper) {
        this(dagNodeRepository, objectMapper, null);
    }

    public ContextLineageService(DagNodeRepository dagNodeRepository, ObjectMapper objectMapper, Path targetRepoDir) {
        this.dagNodeRepository = Objects.requireNonNull(dagNodeRepository, "dagNodeRepository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.targetRepoDir = targetRepoDir == null ? null : targetRepoDir.toAbsolutePath().normalize();
    }

    public String buildLineageForNode(OrchestratorRun run, DagNode targetNode) {
        List<DagNode> planNodes = dagNodeRepository.findByRunAndPlanVersion(run.id(), run.activePlanVersion());

        ObjectNode root = objectMapper.createObjectNode();
        root.put("runId", run.id().toString());
        root.put("scenarioType", run.scenarioType().name());
        root.put("planVersion", run.activePlanVersion());
        root.put("targetNodeKey", targetNode.nodeKey());
        root.put("rawPrompt", run.rawPrompt());

        if (targetNode.inputLineageJson() != null && !targetNode.inputLineageJson().isBlank()) {
            try {
                JsonNode existing = objectMapper.readTree(targetNode.inputLineageJson());
                if (existing.isObject()) {
                    existing.fields().forEachRemaining(entry -> root.set(entry.getKey(), entry.getValue()));
                }
            } catch (JsonProcessingException ignored) {
                root.put("rawExistingLineage", targetNode.inputLineageJson());
            }
        }

        ObjectNode upstreamArtifacts = root.putObject("upstreamArtifacts");
        for (DagNode candidate : planNodes) {
            if (candidate.status() == NodeStatus.PASSED && candidate.outputArtifactJson() != null) {
                try {
                    upstreamArtifacts.set(candidate.nodeKey(), objectMapper.readTree(candidate.outputArtifactJson()));
                } catch (JsonProcessingException ex) {
                    upstreamArtifacts.put(candidate.nodeKey(), candidate.outputArtifactJson());
                }
            }
        }

        // Targeted hydration: only load full contents of impacted files when executing CODE_GEN or TEST_GEN
        if (targetRepoDir != null && ("CODE_GEN".equals(targetNode.nodeKey()) || "TEST_GEN".equals(targetNode.nodeKey()))) {
            Set<String> impactedPaths = collectImpactedPaths(upstreamArtifacts);
            if (!impactedPaths.isEmpty()) {
                ObjectNode hydratedFiles = root.putObject("hydratedImpactedFiles");
                int count = 0;
                for (String relPath : impactedPaths) {
                    if (count >= MAX_HYDRATED_FILES) {
                        break;
                    }
                    Path resolved = targetRepoDir.resolve(relPath).normalize();
                    if (resolved.startsWith(targetRepoDir) && Files.isRegularFile(resolved)) {
                        try {
                            String text = Files.readString(resolved, StandardCharsets.UTF_8);
                            if (text.length() > MAX_CHARS_PER_FILE) {
                                text = text.substring(0, MAX_CHARS_PER_FILE) + "\n/* ... truncated for context budget ... */";
                            }
                            hydratedFiles.put(relPath.replace('\\', '/'), text);
                            count++;
                        } catch (IOException ignored) {
                            // Skip unreadable file rather than failing context build
                        }
                    }
                }
            }
        }

        if (targetNode.attemptCount() > 0 && targetNode.errorSummary() != null) {
            ObjectNode retryContext = root.putObject("previousAttemptFailure");
            retryContext.put("failedAttempt", targetNode.attemptCount());
            retryContext.put("errorSummary", targetNode.errorSummary());
        }

        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize lineage JSON for node " + targetNode.nodeKey(), ex);
        }
    }

    private static Set<String> collectImpactedPaths(JsonNode upstreamArtifacts) {
        Set<String> paths = new LinkedHashSet<>();
        for (String stage : List.of("ARCHITECT", "CODEBASE_CONTEXT")) {
            JsonNode impacted = upstreamArtifacts.path(stage).path("impactedFiles");
            if (impacted.isArray()) {
                for (JsonNode item : impacted) {
                    String p = item.asText("").trim();
                    if (!p.isBlank()) {
                        paths.add(p);
                    }
                }
            }
        }
        return paths;
    }

    public static String sha256Hex(String content) {
        if (content == null) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
