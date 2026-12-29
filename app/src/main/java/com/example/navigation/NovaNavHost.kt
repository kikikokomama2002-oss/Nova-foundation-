package com.example.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import com.example.presentation.shizuku.ShizukuSettingsScreen
import com.example.presentation.shizuku.ShizukuViewModel
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.R
import com.example.app.NovaAppContainer
import com.example.presentation.NovaViewModelFactory
import com.example.presentation.activity.ActivityScreen
import com.example.presentation.activity.ActivityViewModel
import com.example.presentation.chat.ChatScreen
import com.example.presentation.chat.ChatViewModel
import com.example.presentation.home.HomeScreen
import com.example.presentation.home.HomeViewModel
import com.example.presentation.memory.MemoryScreen
import com.example.presentation.memory.MemoryViewModel
import com.example.presentation.models.AiModelsScreen
import com.example.presentation.models.AiModelsViewModel
import com.example.presentation.permissions.PermissionsScreen
import com.example.presentation.permissions.PermissionsViewModel
import com.example.presentation.settings.SettingsScreen
import com.example.presentation.settings.SettingsViewModel
import com.example.presentation.tasks.TasksScreen
import com.example.presentation.tasks.TasksViewModel
import com.example.presentation.tools.ToolsScreen
import com.example.presentation.tools.ToolsViewModel
import com.example.presentation.voice.VoiceScreen
import com.example.presentation.voice.VoiceViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovaNavShell(
    container: NovaAppContainer,
    navController: NavHostController = rememberNavController()
) {
    val factory = remember(container) { NovaViewModelFactory(container) }
    val snackbarHostState = remember { SnackbarHostState() }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route.orEmpty()
    var showModulesSheet by remember { mutableStateOf(false) }

    val navigateTo: (NovaDestination) -> Unit = { dest ->
        if (dest == NovaDestination.HOME) {
            navController.navigate(dest.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        } else {
            navController.navigate(dest.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    val navigateToChatWithDraft: (String) -> Unit = { draft ->
        navController.navigate(NovaDestination.chatRoute(draft)) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            windowInsets = WindowInsets.navigationBars,
                            tonalElevation = 0.dp
                        ) {
                            NovaDestination.primaryBarDestinations.forEach { dest ->
                                val selected = currentRoute.startsWith(dest.route)
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateTo(dest) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = dest.label
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = dest.label,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.secondary,
                                        unselectedTextColor = MaterialTheme.colorScheme.secondary
                                    ),
                                    modifier = Modifier.testTag("nav_bar_${dest.route}")
                                )
                            }
                            NavigationBarItem(
                                selected = showModulesSheet || NovaDestination.primaryBarDestinations.none {
                                    currentRoute.startsWith(it.route)
                                },
                                onClick = { showModulesSheet = true },
                                icon = {
                                    Icon(
                                        imageVector = if (showModulesSheet) Icons.Filled.GridView else Icons.Outlined.GridView,
                                        contentDescription = stringResource(R.string.nav_modules)
                                    )
                                },
                                label = { Text(stringResource(R.string.nav_modules)) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.secondary,
                                    unselectedTextColor = MaterialTheme.colorScheme.secondary
                                ),
                                modifier = Modifier.testTag("nav_bar_modules")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
                    ) {
                        Spacer(modifier = Modifier.height(12.dp))
                        NovaDestination.primaryBarDestinations.forEach { dest ->
                            val selected = currentRoute.startsWith(dest.route)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(dest) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.secondary,
                                    unselectedTextColor = MaterialTheme.colorScheme.secondary
                                ),
                                modifier = Modifier.testTag("nav_rail_${dest.route}")
                            )
                        }
                        NavigationRailItem(
                            selected = showModulesSheet,
                            onClick = { showModulesSheet = true },
                            icon = {
                                Icon(
                                    imageVector = Icons.Outlined.GridView,
                                    contentDescription = stringResource(R.string.nav_modules)
                                )
                            },
                            label = { Text(stringResource(R.string.nav_modules)) },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.secondary,
                                unselectedTextColor = MaterialTheme.colorScheme.secondary
                            ),
                            modifier = Modifier.testTag("nav_rail_modules")
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .imePadding()
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = NovaDestination.HOME.route
                    ) {
                        composable(NovaDestination.HOME.route) {
                            val vm: HomeViewModel = viewModel(factory = factory)
                            HomeScreen(
                                viewModel = vm,
                                snackbarHostState = snackbarHostState,
                                onNavigate = navigateTo,
                                onSubmitCommand = { draft ->
                                    if (draft.isBlank()) navigateTo(NovaDestination.CHAT)
                                    else navigateToChatWithDraft(draft)
                                }
                            )
                        }

                        composable(
                            route = NovaDestination.CHAT_WITH_DRAFT_ROUTE,
                            arguments = listOf(
                                navArgument("draft") {
                                    type = NavType.StringType
                                    nullable = true
                                    defaultValue = null
                                }
                            )
                        ) { entry ->
                            val vm: ChatViewModel = viewModel(factory = factory)
                            val draft = entry.arguments?.getString("draft")
                            ChatScreen(
                                viewModel = vm,
                                initialDraft = draft,
                                snackbarHostState = snackbarHostState,
                                onOpenAiModels = { navigateTo(NovaDestination.AI_MODELS) }
                            )
                        }

                        composable(NovaDestination.TASKS.route) {
                            val vm: TasksViewModel = viewModel(factory = factory)
                            TasksScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(NovaDestination.PERMISSIONS.route) {
                            val vm: PermissionsViewModel = viewModel(factory = factory)
                            PermissionsScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() },
                                onOpenShizuku = { navigateTo(NovaDestination.SHIZUKU) }
                            )
                        }

                        composable(NovaDestination.MEMORY.route) {
                            val vm: MemoryViewModel = viewModel(factory = factory)
                            MemoryScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(NovaDestination.TOOLS.route) {
                            val vm: ToolsViewModel = viewModel(factory = factory)
                            ToolsScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() },
                                onOpenPermissions = { navigateTo(NovaDestination.PERMISSIONS) },
                                onOpenShizuku = { navigateTo(NovaDestination.SHIZUKU) }
                            )
                        }

                        composable(NovaDestination.ACTIVITY.route) {
                            val vm: ActivityViewModel = viewModel(factory = factory)
                            ActivityScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(NovaDestination.VOICE.route) {
                            val vm: VoiceViewModel = viewModel(factory = factory)
                            VoiceScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() },
                                onOpenSkydiving = { navigateTo(NovaDestination.SKYDIVING) }
                            )
                        }

                        composable(NovaDestination.AI_MODELS.route) {
                            val vm: AiModelsViewModel = viewModel(factory = factory)
                            val customVm: com.example.presentation.models.CustomProvidersViewModel = viewModel(factory = factory)
                            AiModelsScreen(
                                viewModel = vm,
                                customProvidersViewModel = customVm,
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(NovaDestination.SETTINGS.route) {
                            val vm: SettingsViewModel = viewModel(factory = factory)
                            SettingsScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() },
                                onOpenAiModels = { navController.navigate(NovaDestination.AI_MODELS.route) },
                                onOpenShizuku = { navController.navigate(NovaDestination.SHIZUKU.route) }
                            )
                        }

                        composable(NovaDestination.SHIZUKU.route) {
                            val vm: ShizukuViewModel = viewModel(factory = factory)
                            ShizukuSettingsScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(NovaDestination.SKYDIVING.route) {
                            val vm: com.example.presentation.skydiving.SkydivingViewModel = viewModel(factory = factory)
                            com.example.presentation.skydiving.SkydivingScreen(
                                viewModel = vm,
                                onBack = { navController.popBackStack() },
                                onOpenPermissions = { navigateTo(NovaDestination.PERMISSIONS) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showModulesSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showModulesSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "All NOVA Modules",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(4.dp))
                val items = (listOf(NovaDestination.SKYDIVING, NovaDestination.CHAT) + NovaDestination.nineMainSections.filter {
                    it != NovaDestination.HOME
                } + listOf(NovaDestination.SHIZUKU)).distinct()
                items.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        pair.forEach { dest ->
                            val selected = currentRoute.startsWith(dest.route)
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable {
                                        showModulesSheet = false
                                        navigateTo(dest)
                                    }
                                    .padding(12.dp)
                                    .testTag("sheet_module_${dest.route}"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                    contentDescription = dest.label,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = dest.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = dest.subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}
