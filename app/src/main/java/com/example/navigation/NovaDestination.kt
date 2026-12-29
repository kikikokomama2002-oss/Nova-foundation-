package com.example.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.ui.graphics.vector.ImageVector

enum class NovaDestination(
    val route: String,
    val label: String,
    val subtitle: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val isPrimaryBarItem: Boolean = false
) {
    HOME(
        route = "home",
        label = "Home",
        subtitle = "Command Center",
        selectedIcon = Icons.Filled.Home,
        unselectedIcon = Icons.Outlined.Home,
        isPrimaryBarItem = true
    ),
    CHAT(
        route = "chat",
        label = "Chat",
        subtitle = "AI Console",
        selectedIcon = Icons.Filled.ChatBubble,
        unselectedIcon = Icons.Outlined.ChatBubbleOutline,
        isPrimaryBarItem = true
    ),
    TASKS(
        route = "tasks",
        label = "Tasks",
        subtitle = "Execution Queue",
        selectedIcon = Icons.Filled.TaskAlt,
        unselectedIcon = Icons.Outlined.TaskAlt,
        isPrimaryBarItem = true
    ),
    TOOLS(
        route = "tools",
        label = "Tools",
        subtitle = "Capability Registry",
        selectedIcon = Icons.Filled.Build,
        unselectedIcon = Icons.Outlined.Build,
        isPrimaryBarItem = true
    ),
    PERMISSIONS(
        route = "permissions",
        label = "Permissions",
        subtitle = "System Access",
        selectedIcon = Icons.Filled.Security,
        unselectedIcon = Icons.Outlined.Security
    ),
    MEMORY(
        route = "memory",
        label = "Memory",
        subtitle = "Context & Preferences",
        selectedIcon = Icons.Filled.Memory,
        unselectedIcon = Icons.Outlined.Memory
    ),
    ACTIVITY(
        route = "activity",
        label = "Activity",
        subtitle = "Audit Timeline",
        selectedIcon = Icons.Filled.History,
        unselectedIcon = Icons.Outlined.History
    ),
    VOICE(
        route = "voice",
        label = "Voice",
        subtitle = "Speech & TTS Setup",
        selectedIcon = Icons.Filled.GraphicEq,
        unselectedIcon = Icons.Outlined.GraphicEq
    ),
    AI_MODELS(
        route = "ai_models",
        label = "AI Models",
        subtitle = "Provider & Keys",
        selectedIcon = Icons.Filled.Psychology,
        unselectedIcon = Icons.Outlined.Psychology
    ),
    SETTINGS(
        route = "settings",
        label = "Settings",
        subtitle = "App Configuration",
        selectedIcon = Icons.Filled.Settings,
        unselectedIcon = Icons.Outlined.Settings
    ),
    SHIZUKU(
        route = "shizuku",
        label = "Shizuku",
        subtitle = "Enhanced Mode",
        selectedIcon = Icons.Filled.Security,
        unselectedIcon = Icons.Outlined.Security
    ),
    SKYDIVING(
        route = "skydiving",
        label = "Skydiving",
        subtitle = "Voice Screen Control",
        selectedIcon = Icons.Filled.GraphicEq,
        unselectedIcon = Icons.Outlined.GraphicEq
    );

    companion object {
        val primaryBarDestinations: List<NovaDestination> =
            listOf(HOME, CHAT, TASKS, TOOLS)

        val nineMainSections: List<NovaDestination> =
            listOf(HOME, TASKS, PERMISSIONS, MEMORY, TOOLS, ACTIVITY, SKYDIVING, AI_MODELS, SETTINGS)

        const val CHAT_WITH_DRAFT_ROUTE = "chat?draft={draft}"

        fun chatRoute(draft: String? = null): String {
            return if (draft.isNullOrBlank()) {
                CHAT.route
            } else {
                val encoded = android.net.Uri.encode(draft)
                "chat?draft=$encoded"
            }
        }
    }
}
