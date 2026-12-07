package com.reaream.app.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import com.reaream.app.data.model.AppSettings
import com.reaream.app.data.model.AuthType
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.ui.settings.StreamSettingsScreen
import com.reaream.app.ui.stream.BroadcastPickerDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The screens around a YouTube start, drawn from given state: no account or broadcast is involved. */
@RunWith(AndroidJUnit4::class)
class YouTubeStartScreensTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun pickerShowsWhoCanWatchEachBroadcast() {
        composeTestRule.setContent {
            BroadcastPickerDialog(
                isLoading = false,
                broadcasts = listOf(
                    BroadcastInfo("a", "Morning", "ready", "unlisted"),
                    BroadcastInfo("b", "Evening", "live", "public"),
                    BroadcastInfo("c", "Old", "ready"),
                ),
                notice = null,
                onSelect = {},
                onDismiss = {},
            )
        }

        composeTestRule.onNodeWithText("配信準備完了 · 限定公開").assertIsDisplayed()
        composeTestRule.onNodeWithText("LIVE · 公開").assertIsDisplayed()
        composeTestRule.onNodeWithText("配信準備完了").assertIsDisplayed()
    }

    @Test
    fun streamsScreenLocksTheOtherStreamsWhileAStartIsUnderWay() {
        val settings = AppSettings(
            streams = listOf(StreamConfig(name = "Default"), StreamConfig(name = "YT", authType = AuthType.YOUTUBE_OAUTH)),
            selectedStreamIndex = 1,
        )
        composeTestRule.setContent {
            // ReareamApp passes isLive = live || startPending.
            StreamSettingsScreen(
                settings = settings,
                onNavigate = {},
                onBack = {},
                onSelectStream = {},
                onDeleteStream = {},
                isLive = true,
            )
        }

        val radios = composeTestRule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        radios.assertCountEquals(2)
        radios[0].assertIsNotEnabled()
        radios[1].assertIsEnabled()
        composeTestRule.onNodeWithText("配信中は、配信しているストリームの切り替えと削除はできません。").assertIsDisplayed()
    }
}
