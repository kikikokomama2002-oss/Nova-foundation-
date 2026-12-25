# NOVA — Phase 2: Multi-Provider AI Intelligence Engine

## Overview
Phase 2 upgrades NOVA from a single-provider OpenAI chat shell into a modular, multi-provider conversational AI engine supporting:
- **OpenAI** (`OpenAiProvider`) — Chat Completions API (`/v1/chat/completions`, `/v1/models`)
- **Google Gemini** (`GeminiProvider`) — Official Gemini REST API (`v1beta/models`, `:generateContent`, `:streamGenerateContent?alt=sse`)
- **Anthropic Claude** (`AnthropicProvider`) — Messages API (`/v1/messages`, `/v1/models`)
- **On-Device LLM (Planned)** — Explicit `PlannedProviderStub` (never pretends to work)

All providers sit behind the shared `AiProvider` domain contract and are dispatched through `AiProviderFactory`. Neither `ChatViewModel` nor `ChatScreen` contains provider-specific networking or parsing logic.

## Architecture & Key Modules
- **Domain Contracts**
  - `domain/ai/AiProvider.kt`: `discoverModels`, `completeChat`, `streamChatCompletion`, `testConnection`.
  - `domain/ai/ContextWindowTrimmer.kt`: Chronological history reconstruction keeping only non-blank, error-free `SENT` `USER`/`ASSISTANT` messages, enforcing message/character limits, and ensuring the first message is from `USER`. Never injects internal logs, API keys, permissions, or memory records automatically.
  - `domain/model/AiModels.kt`: `AiProviderType` (with backward-compatible `fromStorageName` mapping legacy `FUTURE_GEMINI` / `FUTURE_ANTHROPIC`), `AiProviderConfig` (isolated per-provider endpoint settings), `ModelInfo`, `UsageMetadata`, `UsageRecord`, `UsageSummary`, `AiStreamEvent`, and typed `AiChatError`.
- **Provider Implementations (`ai/`)**
  - `AiHttpSupport.kt`: Logging-free OkHttp client, HTTPS-only URL normalization with duplicate path stripping, cancellable OkHttp call execution, bounded exponential backoff retry strictly for transient errors (`429` non-billing, `5xx`), and unified HTTP/throwable error mapping.
  - `OpenAiProvider.kt`, `OpenAiDtos.kt`, `OpenAiResponseParser.kt`: Bearer auth, `stream_options.include_usage`, `max_tokens`, SSE delta/usage/`[DONE]` parsing, and model discovery.
  - `GeminiProvider.kt`, `GeminiDtos.kt`, `GeminiResponseParser.kt`: Strict `x-goog-api-key` header authentication (never `?key=` URL query parameters), `system_instruction`, `user`/`model` turn mapping with consecutive-turn merging, `:streamGenerateContent?alt=sse`, finish reason, and `usageMetadata` extraction.
  - `AnthropicProvider.kt`, `AnthropicDtos.kt`, `AnthropicResponseParser.kt`: `x-api-key` + `anthropic-version: 2023-06-01`, required `max_tokens`, top-level `system`, consecutive-turn merging, native SSE event parsing (`message_start`, `content_block_delta`, `message_delta`, `message_stop`, `error`), and split `input_tokens`/`output_tokens` usage.
- **Persistence & Preferences**
  - `data/local/NovaDatabase.kt`: Upgraded from v1 to v2 with non-destructive `MIGRATION_1_2` (adds `messages.providerUsed` and `usage_records` table while preserving all Phase 1 rows).
  - `data/repository/RoomConversationRepository.kt`: Includes `RoomUsageRepository` with live `observeUsageSummary()` aggregation.
  - `data/preferences/AppPreferencesDataStore.kt`: Persists per-provider `modelId`, `baseUrl`, `maxOutputTokens`, and global `maxContextMessages`, while keeping legacy OpenAI keys readable.

## Security Guarantees
- **Encrypted Per-Provider Storage**: API keys are stored independently per provider via `SecureCredentialStore` backed by Android Keystore (`AES/GCM/NoPadding`) and excluded from backups.
- **Header-Only Authentication**: API keys are sent solely in `Authorization: Bearer`, `x-goog-api-key`, or `x-api-key` headers—never in URLs or query parameters.
- **HTTPS Enforcement & Redaction**: Non-HTTPS base URLs are rejected (`InsecureEndpoint`). No HTTP body logging interceptor is installed. `SecretRedactor` strips `sk-...`, `sk-ant-...`, `AIza...`, Bearer tokens, `x-api-key`, `x-goog-api-key`, and `?key=` patterns from user-facing errors and logs.
- **Zero Hardcoded Secrets**: No API keys exist in code, resources, or tests.

## Model Discovery Honesty
- Unknown capabilities remain `null` in `ModelInfo` and render as `unknown` in the UI:
  - OpenAI and Anthropic `/v1/models` do not publish context windows or modalities in their base responses.
  - Gemini `v1beta/models` exposes `inputTokenLimit`, `outputTokenLimit`, and `supportedGenerationMethods`; `supportsStreaming` is only marked `true` when `streamGenerateContent` is explicitly listed.
- Manual model ID entry is always supported alongside discovered and suggested presets.

## Streaming, Cancellation & Retry Policy
- Assistant responses stream incrementally into Room and the Compose UI.
- Cancellation aborts both the coroutine and underlying OkHttp call, saving any partial text with `MessageDeliveryState.CANCELLED`.
- Users can edit and resubmit prior user messages (removing trailing turns after the edited timestamp).
- Concurrency guard prevents overlapping active generations.
- Bounded exponential backoff retry applies **only** to transient HTTP `5xx` and non-billing `429` responses. Authentication (`401`/`403`), invalid request (`400`), model not found (`404`), billing/quota errors, and TLS failures are never auto-retried.

## Setup Instructions
1. Open **AI Models** in NOVA.
2. Select **OpenAI**, **Gemini**, or **Claude**.
3. Enter your own API key and tap **Encrypt & Save**.
4. Optionally tap **Test** or **Fetch Models** to verify connectivity and inspect model capabilities.
5. Adjust model ID, HTTPS base URL, max output tokens, or SSE streaming preference and tap **Save Settings**.

## Phase 2 Status & Limitations
- **Implemented**: Multi-provider architecture, real REST clients for OpenAI/Gemini/Anthropic, encrypted per-provider keys, model discovery, SSE streaming/cancellation, edit-and-resubmit, Room v1→v2 migration, usage tracking, typed errors, and automated tests.
- **Not Yet Implemented (Future Phases)**: Phone automation/system control, Accessibility/Notification services, Shizuku integration, voice capture/TTS, on-device LLM runtime, and bundled live pricing tables (exact USD cost is omitted rather than fabricated).
- **Verification Note**: Automated tests validate protocol formatting, SSE parsing, error mapping, retries, migration, and UI using deterministic intercepted OkHttp responses and in-memory/Robolectric storage. Live requests against external provider servers were not executed without user API keys.
