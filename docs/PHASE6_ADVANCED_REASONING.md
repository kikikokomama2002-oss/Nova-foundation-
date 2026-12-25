# NOVA — Phase 6: Advanced Reasoning Engine Architecture

## Overview
Phase 6 introduces advanced reasoning capabilities into NOVA, transforming it from a linear goal executor into an intelligent reasoning agent equipped with confidence scoring, strategy evaluation, goal decomposition, and interactive clarification handling.

## Key Architectural Components
1. **`GoalUnderstandingEngine`**: Analyzes complex user natural language goals, extracts intent, determines structural complexity, and identifies missing parameters or ambiguities requiring clarification.
2. **`StrategyEvaluator`**: Evaluates potential execution approaches (e.g., offline-first deterministic vs. AI-assisted planning vs. direct single-shot tool execution) against hardware capabilities, permissions, and tool health records.
3. **`DecisionConfidenceEstimator`**: Scores confidence levels (`HIGH`, `MEDIUM`, `LOW`, `NEEDS_CLARIFICATION`) based on plan ambiguity, tool availability, and missing permissions.
4. **`ReasoningContextBuilder`**: Synthesizes relevant long-term memories, recent conversation context, and active tool capabilities into a compact prompt context for the reasoning engine.
5. **`DecisionEngine`**: Orchestrates goal assessment, strategy selection, and confidence calculation before dispatching to the execution planner.
