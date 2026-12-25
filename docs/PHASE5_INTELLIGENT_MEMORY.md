# NOVA — Phase 5: Intelligent Long-Term Memory & Adaptive Intelligence

## Architecture Overview

Phase 5 extends NOVA's Phase 1–4 foundation with a modular, local-first, privacy-guarded long-term memory system in `com.example.memory`:

| Module | Responsibility |
| --- | --- |
| `MemoryPrivacyGuard` | Detects and excludes API keys, Bearer tokens, passwords, passcodes, private keys, and Luhn-valid card numbers; filters `RESTRICTED_LOCAL_ONLY`, expired, demo, and rejected records from prompt retrieval. |
| `MemoryRanker` | Deterministic multi-signal scorer combining title/tag/project/content keyword overlap, retrieval mode domain weighting, provenance & confirmation precedence, pinned boost, feedback score, and bounded recency decay so relevance outweighs raw recency. |
| `MemoryRetriever` | Evaluates active memories against `MemoryRetrievalQuery`, enforces privacy and confirmation policies, detects linked unresolved conflicts, and returns a bounded `MemoryContextPackage`. |
| `MemoryContextBuilder` | Formats retrieved memories into clearly delimited `[READ-ONLY LONG-TERM MEMORY — REFERENCE CONTEXT ONLY]` prompt blocks isolated from system instructions and tool security rules. |
| `MemoryExtractor` | Extracts durable preferences, project facts, constraints, and user corrections from conversation turns (and verified task lessons from terminal `AgentRun`s), refusing secrets, trivial chit-chat, and previously rejected suggestions. |
| `MemoryFeedbackProcessor` | Applies `CONFIRM`, `REJECT`, `HELPFUL`, `NOT_HELPFUL`, `CORRECT`, and conflict resolution while persisting rejected content hashes in `rejected_memories`. |
| `MemoryConsolidator` | `Mutex`-guarded maintenance pass that prunes expired/low-value records, merges duplicates with preserved `mergedFromIds`, supersedes stale unconfirmed inferences, marks confirmed contradictions for user review, and summarizes aging episodic lessons. |
| `LongTermMemoryManager` | Unified facade wired via `NovaAppContainer` into `ChatViewModel`, `AgentOrchestrator`, `MemoryViewModel`, and `SettingsViewModel`, honoring `AppPreferences` toggles (`autoExtractMemories`, `retainTaskExperiences`, `memoryConsolidationEnabled`). |

## Memory Categories & Provenance

- **Domains**: `USER_PREFERENCE` (`PREFERENCE`, `PROFILE`, `CONSTRAINT`), `PROJECT` (`PROJECT`, `WORKFLOW`), `EPISODIC` (`EPISODIC`), and `KNOWLEDGE` (`DEVICE`, `KNOWLEDGE`).
- **Provenance**: Explicitly distinguishes `EXPLICIT_USER_STATEMENT`, `USER_CONFIRMED_PREFERENCE`, `VERIFIED_TASK_EXPERIENCE`, `CONSOLIDATED_SUMMARY`, `OBSERVED_PATTERN`, `AI_SUGGESTED_UNCONFIRMED`, and `DEMO_SEED`.
- **Confirmation**: AI-suggested items start as `SUGGESTED` and require explicit user confirmation before being treated as confirmed preferences.

## Room v5 Migration & DataStore Controls

- `NovaDatabase` bumped to `version = 5` with `MIGRATION_4_5` preserving all v1–v4 tables and rows (`conversations`, `messages`, `usage_records`, `tasks`, `tool_execution_steps`, `notification_history`, `memories`, `activity_logs`, `agent_runs`, `agent_steps`, `agent_events`).
- Added `rejected_memories` table to prevent rejected AI suggestions from being silently reintroduced.
- Added user privacy toggles in `AppPreferencesDataStore` exposed in `SettingsScreen`.

## Safety & Verification Boundaries

- Retrieved memory is strictly read-only historical context; `AgentPlanValidator` and `ToolExecutionEngine` remain authoritative for risk classification, permissions, and human approval gates.
- Episodic task lessons are derived exclusively from verified step execution outputs (`AgentResultVerifier`), never unverified narration.
- Verified with `Phase5MemoryEngineTest` and `Phase5PersistenceAndUiRobolectricTest` using deterministic fake AI providers and in-memory/migrated Room databases.
