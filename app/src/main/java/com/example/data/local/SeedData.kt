package com.example.data.local

import com.example.domain.model.MemoryCategory
import com.example.domain.model.TaskStatus

/**
 * Clearly marked demonstration records seeded once to illustrate Phase 1 UI structures
 * without pretending phone automation has actually executed.
 */
object SeedData {
    fun demoTasks(nowMillis: Long = System.currentTimeMillis()): List<TaskEntity> = listOf(
        TaskEntity(
            id = "demo_task_1",
            title = "Prepare Phase 2 Accessibility Spec",
            description = "Example workflow showing how active operator tasks will display progress states.",
            status = TaskStatus.ACTIVE.name,
            category = "Architecture",
            createdAt = nowMillis - 1000L * 60 * 35,
            updatedAt = nowMillis - 1000L * 60 * 10,
            isDemoData = true,
            errorDetail = null
        ),
        TaskEntity(
            id = "demo_task_2",
            title = "Configure OpenAI Provider Credentials",
            description = "Add an encrypted API key inside AI Models to unlock live streaming chat.",
            status = TaskStatus.PENDING.name,
            category = "Setup",
            createdAt = nowMillis - 1000L * 60 * 28,
            updatedAt = nowMillis - 1000L * 60 * 20,
            isDemoData = true,
            errorDetail = null
        ),
        TaskEntity(
            id = "demo_task_3",
            title = "Verify Local Room Persistence Schema",
            description = "Example completed task entry illustrating historical audit association.",
            status = TaskStatus.COMPLETED.name,
            category = "Core",
            createdAt = nowMillis - 1000L * 60 * 120,
            updatedAt = nowMillis - 1000L * 60 * 90,
            isDemoData = true,
            errorDetail = null
        ),
        TaskEntity(
            id = "demo_task_4",
            title = "Sample Automation Action (Blocked)",
            description = "Demonstrates how a failed task appears when a required system permission is missing.",
            status = TaskStatus.FAILED.name,
            category = "System Control",
            createdAt = nowMillis - 1000L * 60 * 180,
            updatedAt = nowMillis - 1000L * 60 * 175,
            isDemoData = true,
            errorDetail = "Accessibility execution engine is intentionally not implemented in Phase 1."
        )
    )

    fun demoMemories(nowMillis: Long = System.currentTimeMillis()): List<MemoryEntity> = listOf(
        MemoryEntity(
            id = "demo_mem_1",
            title = "Target Device Profile",
            content = "Primary reference hardware is Samsung Galaxy S20 FE (Android 13 / One UI).",
            category = MemoryCategory.DEVICE.name,
            createdAt = nowMillis - 1000L * 60 * 240,
            updatedAt = nowMillis - 1000L * 60 * 240,
            isPinned = true,
            isDemoData = true
        ),
        MemoryEntity(
            id = "demo_mem_2",
            title = "Response Style Preference",
            content = "Prefer concise, direct answers with clear confirmation before sensitive actions.",
            category = MemoryCategory.PREFERENCE.name,
            createdAt = nowMillis - 1000L * 60 * 190,
            updatedAt = nowMillis - 1000L * 60 * 190,
            isPinned = false,
            isDemoData = true
        ),
        MemoryEntity(
            id = "demo_mem_3",
            title = "Safety Execution Policy",
            content = "Never execute arbitrary shell commands; only allow explicitly registered tools.",
            category = MemoryCategory.CONSTRAINT.name,
            createdAt = nowMillis - 1000L * 60 * 160,
            updatedAt = nowMillis - 1000L * 60 * 160,
            isPinned = true,
            isDemoData = true
        )
    )
}
