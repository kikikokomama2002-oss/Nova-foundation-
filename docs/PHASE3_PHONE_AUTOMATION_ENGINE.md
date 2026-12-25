# NOVA — Phase 3: Phone Automation & Tool Execution Engine

## Architecture Overview
Phase 3 extends the Phase 1 Foundation and Phase 2 Multi-Provider AI Intelligence Engine with a modular, registry-controlled Android tool execution layer:

- **Domain Contracts** (`domain/model/ToolModels.kt`, `TaskModels.kt`, `PermissionModels.kt`, `domain/tool/ToolContracts.kt`)
- **Central Execution Engine** (`tools/ToolExecutionEngine.kt`):
  - Explicit allowlist lookup (unknown tools rejected)
  - Permanently blocked arbitrary execution IDs (`shell`, `exec`, `exec_shell`, `sh`, `bash`, `adb`, `eval`, `kotlin_eval`, `js_eval`)
  - Strict parameter schema, type, enum, and length validation (`DefaultToolValidator`)
  - Live permission & capability checking (`DefaultToolPermissionManager`)
  - Confirmation gating for sensitive, high-risk, or destructive actions (`file_management` `delete`, multi-step plans)
  - Execution timeout (`withTimeout`) and coroutine cancellation
  - Secret-redacted Activity audit logging via `SecretRedactor`
- **Multi-Provider AI Tool Calling** (`ai/ToolCallProtocolAdapter.kt`, `OpenAiProvider.kt`, `GeminiProvider.kt`, `AnthropicProvider.kt`):
  - Encodes `ToolDefinition` schemas and parses tool-call proposals across OpenAI (`tools`/`tool_calls`), Google Gemini (`functionDeclarations`/`functionCall`), and Anthropic Claude (`tools`/`tool_use`).
  - Integrated into `ChatViewModel` with a toggleable **Tools On/Off** chip, inline **Approval / Result Cards**, and redacted tool-result follow-up turns (`MAX_TOOL_ROUNDS = 2`).
- **Command Planner & Tasks Queue** (`tools/CommandPlanner.kt`, `presentation/tasks/`):
  - Converts natural-language commands or AI proposals into auditable `NovaTask` + `ToolExecutionStep` bundles persisted in Room.
  - Supports `DRAFT`, `AWAITING_APPROVAL`, `READY`, `ACTIVE`, `RUNNING`, `PENDING`, `PAUSED`, `COMPLETED`, `FAILED`, and `CANCELLED`.
  - Safe process-death recovery (`TaskDao.recoverRunningTasks()`): moves interrupted non-demo `RUNNING`/`ACTIVE` tasks to `PAUSED` with `recoveredAfterRestart = true` so tasks never resume silently.

## Operational Android Tools
| Tool ID | Capability | Risk | Setup / Mechanism |
| --- | --- | --- | --- |
| `device_info` | Battery, storage, RAM, display, OS, network, bridge status | Low | None (unexposed values report `Unavailable`) |
| `list_installed_apps` | List launchable apps | Low | Targeted `<queries>` (`MAIN/LAUNCHER`) |
| `app_control` | Check, launch, open app settings, safe deep links | Moderate | Targeted `<queries>` (dangerous schemes blocked) |
| `browser_control` | Open validated `http`/`https` URLs or web search | Low | Standard browser intents |
| `system_settings` | Open 13 Android Settings pages / panels | Low | Standard `Settings` intents (`requiresUserAction = true`) |
| `media_control` | Inspect playback/volume, media keys, set volume, open music app | Low | `AudioManager` + media intents |
| `file_management` | List, search, metadata, read text, create, rename, copy, export, delete | Moderate (`delete` High) | Storage Access Framework (`OpenDocumentTree` + persisted grants) |
| `notifications` | Post local NOVA alerts & list local history | Low | Contextual `POST_NOTIFICATIONS` (API 33+) |
| `ui_automation` | Honest status & compliant boundary | Critical | Compliant bridge (`AccessibilityService` omitted) |
| `shizuku_status` | Optional Shizuku availability check | Low | Targeted `<queries>` for `moe.shizuku.privileged.api` |

## Google Play Creator Program Compliance
To stay compliant with Google Play Creator Program policies, this build **does NOT declare**:
- `BIND_ACCESSIBILITY_SERVICE` / `AccessibilityService`
- `BIND_NOTIFICATION_LISTENER_SERVICE` / `NotificationListenerService`
- `QUERY_ALL_PACKAGES`
- `MANAGE_EXTERNAL_STORAGE`
- `REQUEST_INSTALL_PACKAGES`

Instead, it uses targeted `<queries>`, Storage Access Framework (`DocumentsContract` + persisted URI grants), contextual `POST_NOTIFICATIONS` for local NOVA alerts, and honest `UiAutomationBridge` / `NotificationBridge` / `ShizukuBridge` abstractions.

If you explicitly want a **non-Creator-Program sideloaded build** with system-wide `AccessibilityService` and `NotificationListenerService` manifest declarations, opt in during a follow-up request.

## Room Database Migration (v2 → v3)
`NovaDatabase.MIGRATION_2_3` preserves all Phase 1 & Phase 2 records (`conversations`, `messages.providerUsed`, `usage_records`, `tasks`, `memories`, `activity_logs`) while:
- Adding `riskLevel`, `requiredPermissionsCsv`, `estimatedSteps`, `completedSteps`, `sourceConversationId`, `summaryOutput`, and `recoveredAfterRestart` to `tasks`.
- Creating `tool_execution_steps` (with `ON DELETE CASCADE` foreign key to `tasks`).
- Creating `notification_history`.

## Verification & Testing
- Unit/protocol suite: `Phase3ToolEngineAndProtocolTest.kt` (allowlist, validation, permissions, approval gates, timeout, cancellation, secret redaction, planner, OpenAI/Gemini/Anthropic protocol adapters, URL/filename sanitization, diagnostics nulls, compliant bridges, settings mapping).
- Persistence & UI suite: `Phase3PersistenceAndUiRobolectricTest.kt` (Room `MIGRATION_2_3`, startup recovery, cascade delete, Tools/Permissions/Tasks/Chat approval card Compose tests).
- Existing Phase 1 & Phase 2 test suites remain intact and passing.

## Known Limitations
- Cannot read arbitrary webpage contents or bypass authentication/CAPTCHAs in the browser.
- Cannot click/scroll across other apps or read external app notifications in Creator Program-compliant mode.
- Shizuku binder calls are detected/explained only; optional Shizuku integration is not authorized automatically.
- Samsung Galaxy S20 FE / live-provider end-to-end validation requires running on a physical device with user-configured API keys.
