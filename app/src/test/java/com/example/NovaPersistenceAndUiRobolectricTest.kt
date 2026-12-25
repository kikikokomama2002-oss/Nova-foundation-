package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.app.NovaAppContainer
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomConversationRepository
import com.example.domain.model.AiProviderType
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.navigation.NovaNavShell
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class NovaPersistenceAndUiRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `room persists conversations and messages with cascade delete`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = RoomConversationRepository(db.conversationDao(), db.messageDao())
            val conv = repo.createConversation("Diagnostics", AiProviderType.OPENAI, "gpt-4o-mini")
            repo.upsertMessage(
                ChatMessage("m1", conv.id, ChatRole.USER, "Hello NOVA", 100L)
            )
            repo.upsertMessage(
                ChatMessage("m2", conv.id, ChatRole.ASSISTANT, "Ready.", 200L)
            )

            val saved = repo.getMessagesSnapshot(conv.id)
            assertEquals(2, saved.size)
            assertEquals("Hello NOVA", saved[0].content)
            assertEquals("Ready.", saved[1].content)

            repo.deleteConversation(conv.id)
            assertTrue(repo.observeMessages(conv.id).first().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `main navigation opens home, tasks, tools, and chat missing-key state`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val container = NovaAppContainer(context)

        composeTestRule.setContent {
            NovaTheme {
                NovaNavShell(container = container)
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("NOVA").assertIsDisplayed()
        composeTestRule.onNodeWithTag("home_command_input").performScrollTo().assertIsDisplayed()

        composeTestRule.onNodeWithTag("nav_bar_tasks").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tasks_filter_active").assertIsDisplayed()

        composeTestRule.onNodeWithTag("nav_bar_tools").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tool_card_app_control").assertIsDisplayed()

        composeTestRule.onNodeWithTag("nav_bar_chat").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("chat_missing_key_card").assertIsDisplayed()
    }
}
