package com.example.presentation.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.VoiceInputEngine
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop
import java.util.Locale

private val supportedVoiceLocales = listOf(
    "en-US" to "English (US)",
    "en-GB" to "English (UK)",
    "ar-SA" to "Arabic (Planned)",
    "fr-FR" to "French (Planned)"
)

@Composable
fun VoiceScreen(
    viewModel: VoiceViewModel,
    onBack: () -> Unit,
    onOpenSkydiving: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val settings by viewModel.voiceSettings.collectAsStateWithLifecycle()

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "Voice",
            subtitle = "Speech & TTS Preferences",
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp)
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                PhaseNoticeBanner(
                    text = "Live voice-controlled screen interaction is now available in SKYDIVING. Changes below update your saved speech language and TTS speed used by SKYDIVING.",
                    tone = StatusTone.ACCENT
                )
            }

            if (onOpenSkydiving != null) {
                item {
                    Button(
                        onClick = onOpenSkydiving,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("voice_open_skydiving_button")
                    ) {
                        Text("Open SKYDIVING")
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Engine Status")
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Speech Input", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Powered by Android SpeechRecognizer inside SKYDIVING",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusPill(label = "Available", tone = StatusTone.SUCCESS)
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Text-to-Speech (TTS)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Spoken responses and barge-in interruption active in SKYDIVING",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusPill(
                            label = if (settings.ttsEnabled) "Enabled" else "Disabled",
                            tone = if (settings.ttsEnabled) StatusTone.SUCCESS else StatusTone.NEUTRAL
                        )
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Preferred Input Engine")
                    Spacer(modifier = Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        VoiceInputEngine.entries.forEach { engine ->
                            FilterChip(
                                selected = settings.speechInputEngine == engine,
                                onClick = { viewModel.setEngine(engine) },
                                label = { Text(engine.label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.testTag("voice_engine_${engine.name.lowercase()}")
                            )
                        }
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Language Preference")
                    Spacer(modifier = Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(supportedVoiceLocales) { (code, label) ->
                            FilterChip(
                                selected = settings.languageCode == code,
                                onClick = { viewModel.setLanguageCode(code) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Interaction Preferences")
                    Spacer(modifier = Modifier.height(8.dp))
                    VoiceToggleRow(
                        title = "Enable TTS responses",
                        subtitle = "Speak SKYDIVING results aloud (say \"be quiet\" to interrupt)",
                        checked = settings.ttsEnabled,
                        onCheckedChange = viewModel::setTtsEnabled
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    VoiceToggleRow(
                        title = "Auto-read long summaries",
                        subtitle = "Read only concise final summaries instead of full text",
                        checked = settings.autoReadResponses,
                        onCheckedChange = viewModel::setAutoReadResponses
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    VoiceToggleRow(
                        title = "Wake-word standby (Experimental)",
                        subtitle = "Reserved for future hands-free activation",
                        checked = settings.wakeWordEnabled,
                        onCheckedChange = viewModel::setWakeWordEnabled
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "TTS Speech Rate: ${String.format(Locale.US, "%.2fx", settings.ttsSpeechRate)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Slider(
                        value = settings.ttsSpeechRate,
                        onValueChange = viewModel::setSpeechRate,
                        valueRange = 0.75f..1.5f
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun VoiceToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
