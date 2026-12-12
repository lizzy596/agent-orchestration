package org.example.governance;

import org.example.db.AuditEventRepository;
import org.example.model.OrchestratorModels.AuditEvent;
import org.example.model.OrchestratorModels.AuditEventType;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

public final class PolicyGuardrailEngine {

    public record ProposedFileChange(
            Path relativePath,
            String content
    ) {}

    public enum ViolationSeverity {
        WARNING,
        BLOCKING_SAFE_STOP
    }

    public record PolicyViolation(
            String ruleCode,
            ViolationSeverity severity,
            String filePath,
            String message
    ) {}

    public record PolicyEvaluationResult(
            boolean passed,
            boolean requiresSafeStop,
            List<PolicyViolation> violations
    ) {
        public static PolicyEvaluationResult clean() {
            return new PolicyEvaluationResult(true, false, List.of());
        }
    }

    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile("(?i)(api[_-]?key|secret[_-]?key|access[_-]?token|auth[_-]?token|password|passwd)\\s*[:=]\\s*[\"'][^\"'\\s]{8,}[\"']"),
            Pattern.compile("-----BEGIN (RSA |EC |DSA |OPENSSH )?PRIVATE KEY-----"),
            Pattern.compile("sk-[A-Za-z0-9]{20,}"),
            Pattern.compile("AKIA[0-9A-Z]{16}")
    );

    private static final List<Pattern> DESTRUCTIVE_SQL_PATTERNS = List.of(
            Pattern.compile("(?is)\\bDROP\\s+TABLE\\b"),
            Pattern.compile("(?is)\\bDROP\\s+COLUMN\\b"),
            Pattern.compile("(?is)\\bTRUNCATE\\b"),
            Pattern.compile("(?is)\\bDELETE\\s+FROM\\s+[a-zA-Z0-9_\"'.]+\\s*;"),
            Pattern.compile("(?is)\\bUPDATE\\s+[a-zA-Z0-9_\"'.]+\\s+SET\\s+[^;]+;")
    );

    private static final Pattern SQL_WHERE_PATTERN = Pattern.compile("(?is)\\bWHERE\\b");

    private final AuditEventRepository auditEventRepository;
    private final Path targetRepoRoot;
    private final Set<String> allowedDependencyCoords;
    private final boolean allowDestructiveSql;

    public PolicyGuardrailEngine(
            AuditEventRepository auditEventRepository,
            Path targetRepoRoot,
            Set<String> allowedDependencyCoords,
            boolean allowDestructiveSql
    ) {
        this.auditEventRepository = Objects.requireNonNull(auditEventRepository, "auditEventRepository must not be null");
        this.targetRepoRoot = Objects.requireNonNull(targetRepoRoot, "targetRepoRoot must not be null").toAbsolutePath().normalize();
        this.allowedDependencyCoords = Set.copyOf(Objects.requireNonNull(allowedDependencyCoords, "allowedDependencyCoords must not be null"));
        this.allowDestructiveSql = allowDestructiveSql;
    }

    public PolicyEvaluationResult evaluate(
            UUID runId,
            String nodeKey,
            int planVersion,
            List<ProposedFileChange> changes
    ) {
        if (changes == null || changes.isEmpty()) {
            return PolicyEvaluationResult.clean();
        }

        List<PolicyViolation> violations = new ArrayList<>();

        for (ProposedFileChange change : changes) {
            String relNormalized = change.relativePath().toString().replace('\\', '/');
            Path resolved = targetRepoRoot.resolve(change.relativePath()).normalize();

            // 1. Path boundary check (prevent traversal outside target repo)
            if (!resolved.startsWith(targetRepoRoot)) {
                violations.add(new PolicyViolation(
                        "PATH_TRAVERSAL",
                        ViolationSeverity.BLOCKING_SAFE_STOP,
                        relNormalized,
                        "Proposed path escapes target repository root: " + targetRepoRoot
                ));
                continue;
            }

            String content = change.content() == null ? "" : change.content();

            // 2. Secret / credential check
            for (Pattern secretPattern : SECRET_PATTERNS) {
                if (secretPattern.matcher(content).find()) {
                    violations.add(new PolicyViolation(
                            "SECRET_DETECTED",
                            ViolationSeverity.BLOCKING_SAFE_STOP,
                            relNormalized,
                            "Potential hardcoded secret or token matched pattern: " + secretPattern.pattern()
                    ));
                }
            }

            // 3. Dependency allowlist check on pom.xml
            if (relNormalized.endsWith("pom.xml")) {
                violations.addAll(checkPomDependencies(relNormalized, content));
            }

            // 4. SQL migration safety check
            if (isSqlFile(relNormalized)) {
                violations.addAll(checkSqlSafety(relNormalized, content));
            }
        }

        if (violations.isEmpty()) {
            return PolicyEvaluationResult.clean();
        }

        boolean safeStop = violations.stream().anyMatch(v -> v.severity() == ViolationSeverity.BLOCKING_SAFE_STOP);
        auditEventRepository.append(new AuditEvent(
                null,
                runId,
                nodeKey,
                planVersion,
                AuditEventType.POLICY_VIOLATION,
                null,
                null,
                null,
                null,
                null,
                toViolationsJson(violations, safeStop),
                Instant.now()
        ));

        return new PolicyEvaluationResult(false, safeStop, violations);
    }

    private List<PolicyViolation> checkPomDependencies(String filePath, String pomXml) {
        List<PolicyViolation> found = new ArrayList<>();
        // Lightweight tag scan for <dependency> blocks
        int idx = 0;
        while ((idx = pomXml.indexOf("<dependency>", idx)) != -1) {
            int endIdx = pomXml.indexOf("</dependency>", idx);
            if (endIdx == -1) {
                break;
            }
            String block = pomXml.substring(idx, endIdx + "</dependency>".length());
            String groupId = extractTag(block, "groupId");
            String artifactId = extractTag(block, "artifactId");
            if (groupId != null && artifactId != null) {
                String coord = groupId.trim() + ":" + artifactId.trim();
                if (!allowedDependencyCoords.contains(coord)) {
                    found.add(new PolicyViolation(
                            "UNAPPROVED_DEPENDENCY",
                            ViolationSeverity.WARNING,
                            filePath,
                            "Dependency not in allowlist: " + coord
                    ));
                }
            }
            idx = endIdx + "</dependency>".length();
        }
        return found;
    }

    private List<PolicyViolation> checkSqlSafety(String filePath, String sql) {
        List<PolicyViolation> found = new ArrayList<>();
        if (allowDestructiveSql) {
            return found;
        }

        for (Pattern destructive : DESTRUCTIVE_SQL_PATTERNS) {
            if (destructive.matcher(sql).find()) {
                found.add(new PolicyViolation(
                        "DESTRUCTIVE_SQL",
                        ViolationSeverity.BLOCKING_SAFE_STOP,
                        filePath,
                        "Potentially destructive SQL statement detected matching: " + destructive.pattern()
                ));
            }
        }

        // Flag unguarded UPDATE statements missing WHERE
        String[] statements = sql.split(";");
        for (String stmt : statements) {
            String trimmed = stmt.trim().toUpperCase(Locale.ROOT);
            if (trimmed.startsWith("UPDATE") && !SQL_WHERE_PATTERN.matcher(stmt).find()) {
                found.add(new PolicyViolation(
                        "UNGUARDED_UPDATE",
                        ViolationSeverity.BLOCKING_SAFE_STOP,
                        filePath,
                        "UPDATE statement without WHERE clause is disallowed"
                ));
            }
        }
        return found;
    }

    private static boolean isSqlFile(String path) {
        return path.toLowerCase(Locale.ROOT).endsWith(".sql");
    }

    private static String extractTag(String xmlSnippet, String tagName) {
        String open = "<" + tagName + ">";
        String close = "</" + tagName + ">";
        int start = xmlSnippet.indexOf(open);
        int end = xmlSnippet.indexOf(close);
        if (start == -1 || end == -1 || end <= start) {
            return null;
        }
        return xmlSnippet.substring(start + open.length(), end);
    }

    private static String toViolationsJson(List<PolicyViolation> violations, boolean safeStop) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"safeStop\":").append(safeStop).append(",\"violations\":[");
        for (int i = 0; i < violations.size(); i++) {
            PolicyViolation v = violations.get(i);
            if (i > 0) {
                sb.append(",");
            }
            sb.append("{\"rule\":").append(jsonEscape(v.ruleCode()))
                    .append(",\"severity\":\"").append(v.severity().name()).append("\"")
                    .append(",\"file\":").append(jsonEscape(v.filePath()))
                    .append(",\"message\":").append(jsonEscape(v.message()))
                    .append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String jsonEscape(String raw) {
        if (raw == null) {
            return "null";
        }
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}