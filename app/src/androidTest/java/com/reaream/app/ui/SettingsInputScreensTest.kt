package com.reaream.app.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.reaream.app.data.YouTubeAccount
import com.reaream.app.data.YouTubeAuthManager
import com.reaream.app.data.model.AppSettings
import com.reaream.app.data.model.CameraSettings
import com.reaream.app.data.model.ChatSettings
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.StreamProtocol
import com.reaream.app.data.model.VideoSourceMode
import com.reaream.app.ui.settings.CameraSettingsScreen
import com.reaream.app.ui.settings.ChatSettingsScreen
import com.reaream.app.ui.settings.StreamEditScreen
import com.reaream.app.ui.settings.StreamWizardScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsInputScreensTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun authManager() =
        YouTubeAuthManager(InstrumentationRegistry.getInstrumentation().targetContext)

    private fun openYouTubeAccountStep(accountLocked: Boolean = false) {
        val manager = authManager()
        composeTestRule.setContent {
            StreamWizardScreen(
                onBack = {},
                onSave = {},
                youtubeAuthManager = manager,
                youtubeAccount = YouTubeAccount("Channel"),
                accountLocked = accountLocked,
            )
        }
        composeTestRule.onNodeWithText("YouTube").performClick()
        composeTestRule.onNodeWithText("Next").performClick()
        composeTestRule.onNodeWithText("アカウント連携").performClick()
    }

    @Test
    fun wizardLeadsBackToStreamKeyFromTheAccountStep() {
        openYouTubeAccountStep()

        composeTestRule.onNodeWithText("ストリームキーで接続する").performScrollTo().performClick()

        composeTestRule.onNodeWithText("Server URL").assertIsDisplayed()
    }

    @Test
    fun wizardStartsWithStreamKeyWhenYouTubeIsChosenAgain() {
        openYouTubeAccountStep()

        composeTestRule.onNodeWithText("Back").performClick()
        composeTestRule.onNodeWithText("YouTube").performClick()
        composeTestRule.onNodeWithText("Next").performClick()

        composeTestRule.onNodeWithText("Server URL").assertIsDisplayed()
    }

    @Test
    fun wizardAccountSwitchIsOffWhileTheAccountIsLocked() {
        openYouTubeAccountStep(accountLocked = true)

        composeTestRule.onNodeWithText("アカウント切替").assertIsNotEnabled()
    }

    @Test
    fun receivePortIsSavedOnlyWhenTypingIsDone() {
        val saved = mutableListOf<Int>()
        composeTestRule.setContent {
            CameraSettingsScreen(
                camera = CameraSettings(videoSource = VideoSourceMode.RTMP_RECEIVE),
                onBack = {},
                onUpdate = { saved += it.rtmpReceivePort },
            )
        }
        val field = composeTestRule.onNode(hasSetTextAction())

        field.performScrollTo()
        field.performTextReplacement("1234")
        field.performTextReplacement("12345")
        composeTestRule.runOnIdle { assertEquals(emptyList<Int>(), saved) }

        field.performImeAction()
        composeTestRule.runOnIdle { assertEquals(listOf(12345), saved) }
    }

    @Test
    fun chatSettingsHaveNoVideoIdField() {
        composeTestRule.setContent {
            ChatSettingsScreen(chat = ChatSettings(), onBack = {}, onUpdate = {})
        }

        composeTestRule.onNodeWithText("Channel Name").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Video ID").assertCountEquals(0)
    }

    @Test
    fun streamEditSaysSrtIsNotImplemented() {
        composeTestRule.setContent {
            StreamEditScreen(
                streamIndex = 0,
                settings = AppSettings(streams = listOf(StreamConfig(protocol = StreamProtocol.SRT))),
                isStreaming = false,
                onBack = {},
                onSave = { _, _ -> },
            )
        }

        composeTestRule.onNodeWithText("SRT はまだ実装されていません。保存できません。")
            .performScrollTo()
            .assertIsDisplayed()
    }
}
