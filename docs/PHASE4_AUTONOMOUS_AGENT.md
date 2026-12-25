# NOVA — Phase 4: Autonomous Agent Orchestration & Advanced Intelligence

Phase 4 upgrades NOVA from a tool-enabled assistant into a bounded, auditable, multi-step autonomous agent built directly on top of Phases 1–3. All existing features, multi-provider engines (OpenAI, Google Gemini, Anthropic Claude), Android Keystore credential protection, Room persistence, and Google Play Creator Program compliance are preserved.

## 1. Architecture Overview

The autonomous orchestration layer lives in `com.example.agent` and reuses Phase 2 (`AiProviderFactory`) and Phase 3 (`ToolExecutionEngine`, `CommandPlanner`, `DefaultToolValidator`, `SecretRedactor`):

| Component | Responsibility |
| --- | --- |
| `AgentStateManager` | Enforces legal run state transitions; blocks post-terminal restarts (`COMPLETED`, `PARTIALLY_COMPLETED`, `CANCELLED`). |
| `AgentBudgetManager` | Enforces bounded autonomy caps (`maxPlanSteps`, `maxIterations`, `maxRetriesPerStep`, `maxReplans`, `maxDurationMs`, `maxAiRequests`, `maxTotalTokens`, `maxEstimatedCostUsd`). |
| `AgentErrorClassifier` | Maps AI and tool failures to 12 structured categories with bounded exponential backoff (500ms–4000ms). |
| `AgentContextManager` | Selects relevant non-demo user memories, excludes secret-like entries, and compacts working context within strict character limits. |
| `AgentPlanValidator` | Validates every plan locally: allowlist check, forbidden shell/code tool rejection, argument validation, duplicate ID check, missing/self dependency check, Kahn cycle detection + topological sorting, and authoritative local risk/approval recalculation. |
| `AgentPlanner` | Generates structured JSON plans via the configured AI provider (`completeChat`) or falls back deterministically to Phase 3 `CommandPlanner` when no API key is configured. |
| `AgentReplanner` | Adapts remaining steps after recoverable failures while preserving all `COMPLETED` steps and their recorded evidence verbatim, revalidating through `AgentPlanValidator`. |
| `AgentResultVerifier` | Verifies completion strictly against recorded step statuses and tool output evidence (never AI narration) and builds honest `AgentFinalReport` summaries. |
| `AgentExecutionLoop` | Executes the controlled loop: `Validate → Approval Check → Execute → Observe → Evaluate → Continue / Retry / Replan → Verify → Report`. |
| `AgentOrchestrator` | Top-level facade managing run creation, approvals, pause/resume/cancel, bounded budget extensions, restart recovery, and audit logging. |

## 2. State Machine

Persisted `AgentTaskState` values:
`CREATED`, `PLANNING`, `PLAN_READY`, `VALIDATING`, `WAITING_FOR_APPROVAL`, `RUNNING`, `PAUSED`, `RETRYING`, `REPLANNING`, `VERIFYING`, `COMPLETED`, `PARTIALLY_COMPLETED`, `FAILED`, `CANCELLED`.

- Terminal states (`COMPLETED`, `PARTIALLY_COMPLETED`, `CANCELLED`) have no outgoing transitions.
- In-flight states (`PLANNING`, `VALIDATING`, `RUNNING`, `RETRYING`, `REPLANNING`, `VERIFYING`) safely recover to `PAUSED` after app restart, while in-flight steps become `UNCERTAIN_AFTER_RESTART` so side effects are never silently replayed.

## 3. Bounded Autonomy & Error Handling

Conservative defaults in `AgentBudgetLimits`:
- `maxPlanSteps = 8` (hard cap `20`)
- `maxIterations = 16` (hard cap `40`)
- `maxRetriesPerStep = 2`
- `maxReplans = 2` (hard cap `5`)
- `maxDurationMs = 120_000` (hard cap `600_000`)
- `maxAiRequests = 6` (hard cap `20`)
- `maxTotalTokens = 24_000` (hard cap `100_000`)
- `maxEstimatedCostUsd = 0.25` (hard cap `2.00`)

When a budget cap is reached, execution halts in `PAUSED` with an explicit stop reason and requires explicit user action (**Extend & Resume**) to apply a bounded extension.

Non-retryable categories (never retried automatically): `INVALID_CREDENTIALS`, `BILLING_QUOTA`, `INVALID_PLAN_OR_ARGS`, `MISSING_CAPABILITY_OR_PERMISSION`, `UNEXPECTED_RESULT`, `VERIFICATION_FAILURE`, `USER_CANCELLED`, `UNKNOWN`.

## 4. Safety, Security & Creator Program Compliance

- **No Self-Approval**: Risk levels and approval requirements are recomputed locally from `ToolExecutionEngine` and `ToolDefinition`. High/critical risk and destructive actions always pause at `WAITING_FOR_APPROVAL`.
- **No Shell / Code Execution**: Forbidden tool IDs (`shell`, `exec`, `exec_shell`, `adb`, `eval`, etc.) are rejected both by `AgentPlanValidator` and `ToolExecutionEngine`.
- **Secret Redaction**: `SecretRedactor` scrubs goals, arguments, evidence, events, context windows, and audit logs. `AgentContextManager` skips memory entries containing secret-like patterns (`api_key`, `password`, `sk-...`, `AIza...`, etc.).
- **Zero Prohibited Permissions**: No `BIND_ACCESSIBILITY_SERVICE`, `BIND_NOTIFICATION_LISTENER_SERVICE`, `QUERY_ALL_PACKAGES`, `MANAGE_EXTERNAL_STORAGE`, or `REQUEST_INSTALL_PACKAGES` were added.

## 5. Room Migration (v3 → v4)

`NovaDatabase` is upgraded to `version = 4` with non-destructive `MIGRATION_3_4` adding:
- `agent_runs` (indexed by `updatedAt`, `state`)
- `agent_steps` (composite PK `(`runId`, `stepId`)` preventing cross-run ID collisions; FK CASCADE on `agent_runs`)
- `agent_events` (indexed by `runId`, `timestamp`; FK CASCADE on `agent_runs`)

All Phase 1–3 tables and rows remain untouched.

## 6. UI Integration

- **Home**: Live active/paused/awaiting-approval agent run status inside the Current Task Status card and Tasks module badge; header updated to `AGENT ENGINE • v0.4`.
- **Tasks**: Segmented switcher (`Task Queue` / `Agent Runs`), goal launch dialog, recovery banner, expandable run cards showing budget usage, completion criteria, dependency-ordered steps, retry counts, evidence, inline Approve/Deny buttons, timeline events, Pause/Resume/Extend & Resume/Cancel/Delete controls, and verified final reports.
- **Chat**: Optional `Agent` toggle chip (`chat_agent_mode_toggle`, off by default so Phase 2/3 chat behavior stays unchanged) and inline `ChatAgentRunCard` with progress, approvals, stop/pause/resume controls, and terminal report persistence.
- **Activity**: All agent lifecycle events log automatically to `ActivityRepository` with secret redaction.

## 7. Known Limitations

- Provider-side token cost calculation is only populated when providers report token usage; otherwise usage remains `0` / unreported.
- Offline fallback planning uses Phase 3's deterministic `CommandPlanner` and cannot replan dynamically without an active AI provider API key.
- Android system capabilities remain strictly bounded by Creator Program-compliant tools (no system-wide AccessibilityService, NotificationListenerService, or broad storage permissions).
