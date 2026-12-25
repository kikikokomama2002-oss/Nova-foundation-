package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.app.NovaApplication
import com.example.domain.model.AppThemeMode
import com.example.navigation.NovaNavShell
import com.example.ui.theme.NovaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as NovaApplication).container

        setContent {
            val prefs by container.preferencesRepository.preferencesFlow
                .collectAsStateWithLifecycle(initialValue = null)
            val themeMode = prefs?.themeMode ?: AppThemeMode.OBSIDIAN_DARK

            NovaTheme(themeMode = themeMode) {
                NovaNavShell(container = container)
            }
        }
    }
}
