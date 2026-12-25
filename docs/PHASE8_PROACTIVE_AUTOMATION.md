# NOVA — Phase 8: Proactive Automation & Background Background Management

## Overview
Phase 8 enables autonomous proactive assistance and background scheduling in NOVA using Android WorkManager, persistent Room schedule storage, trigger eligibility evaluation, and safe boot recovery.

## Key Architectural Components
1. **`AgentScheduleManager`**: Manages one-time, periodic, and constraint-based scheduled goals, enforcing minimum periodic intervals (15 mins) and deduplication keys.
2. **`BackgroundExecutionCoordinator`**: Evaluates trigger eligibility (Doze mode, network, charging constraints, duplicates) and coordinates background execution via `AgentOrchestrator` while strictly respecting approval gates.
3. **`ScheduledTaskWorker`**: Jetpack WorkManager worker wrapper executing scheduled background tasks off the main thread.
4. **`ScheduledTaskRecoveryManager`**: Reconciles interrupted schedules upon device boot (`BOOT_COMPLETED`) and app startup, marking in-flight jobs for recovery.
5. **`ProactiveSuggestionEngine`**: Analyzes active tasks, tool health degradation, unread notifications, and user memories to surface contextual, dismissible suggestions on the Home screen.
