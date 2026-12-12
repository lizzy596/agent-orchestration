CREATE TABLE IF NOT EXISTS orchestrator_runs (
    id                  TEXT PRIMARY KEY,
    scenario_type       TEXT NOT NULL CHECK (scenario_type IN ('GREENFIELD', 'BROWNFIELD', 'AMBIGUOUS')),
    raw_prompt          TEXT NOT NULL,
    status              TEXT NOT NULL CHECK (status IN (
                            'RUNNING', 'AWAITING_APPROVAL', 'REPLANNING',
                            'ROLLED_BACK', 'SAFE_STOPPED', 'COMPLETED', 'FAILED'
                        )),
    active_plan_version INTEGER NOT NULL DEFAULT 1,
    git_baseline_sha    TEXT NOT NULL,
    created_at          TEXT NOT NULL,
    updated_at          TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS dag_nodes (
    id                   TEXT PRIMARY KEY,
    run_id               TEXT NOT NULL REFERENCES orchestrator_runs(id) ON DELETE CASCADE,
    plan_version         INTEGER NOT NULL,
    node_key             TEXT NOT NULL,
    depends_on_json      TEXT NOT NULL,
    parallel_group       TEXT,
    status               TEXT NOT NULL CHECK (status IN (
                             'PENDING', 'BLOCKED', 'READY', 'RUNNING',
                             'AWAITING_HUMAN', 'RETRYING', 'INVALIDATED',
                             'PASSED', 'FAILED', 'ROLLED_BACK'
                         )),
    attempt_count        INTEGER NOT NULL DEFAULT 0,
    max_retries          INTEGER NOT NULL DEFAULT 2,
    input_lineage_json   TEXT,
    output_artifact_json TEXT,
    error_summary        TEXT,
    UNIQUE (run_id, plan_version, node_key)
);

CREATE TABLE IF NOT EXISTS governance_approvals (
    id                   TEXT PRIMARY KEY,
    run_id               TEXT NOT NULL REFERENCES orchestrator_runs(id) ON DELETE CASCADE,
    node_id              TEXT NOT NULL REFERENCES dag_nodes(id) ON DELETE CASCADE,
    gate_type            TEXT NOT NULL CHECK (gate_type IN (
                             'AMBIGUITY_CLARIFICATION', 'DESIGN_REVIEW',
                             'HIGH_RISK_OVERRIDE', 'RELEASE_APPROVAL'
                         )),
    decision             TEXT NOT NULL CHECK (decision IN ('PENDING', 'APPROVED', 'REJECTED', 'MODIFIED')),
    reviewer_note        TEXT,
    payload_snapshot_json TEXT NOT NULL,
    created_at           TEXT NOT NULL,
    decided_at           TEXT
);

CREATE TABLE IF NOT EXISTS audit_events (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id           TEXT NOT NULL REFERENCES orchestrator_runs(id) ON DELETE CASCADE,
    node_key         TEXT,
    plan_version     INTEGER NOT NULL,
    event_type       TEXT NOT NULL CHECK (event_type IN (
                         'NODE_STARTED', 'NODE_COMPLETED', 'NODE_FAILED',
                         'RETRY_SCHEDULED', 'REPLAN_TRIGGERED', 'POLICY_VIOLATION',
                         'GATE_WAITING', 'GATE_DECIDED', 'ROLLBACK_EXECUTED', 'SAFE_STOP'
                     )),
    model_name       TEXT,
    prompt_tokens    INTEGER,
    completion_tokens INTEGER,
    duration_ms      INTEGER,
    artifact_hash    TEXT,
    details_json     TEXT,
    created_at       TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_dag_nodes_run_plan_status
    ON dag_nodes (run_id, plan_version, status);

CREATE INDEX IF NOT EXISTS idx_audit_events_run_created
    ON audit_events (run_id, created_at);