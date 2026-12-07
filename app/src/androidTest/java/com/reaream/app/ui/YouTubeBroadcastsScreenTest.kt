package com.reaream.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reaream.app.data.BroadcastsApi
import com.reaream.app.data.YouTubeAccount
import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import com.reaream.app.data.YouTubeApiClient.BroadcastPage
import com.reaream.app.data.model.YouTubePrivacy
import com.reaream.app.ui.settings.BroadcastList
import com.reaream.app.ui.settings.YouTubeBroadcastsScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The broadcast list drawn over a fake API: no account or broadcast is involved. */
@RunWith(AndroidJUnit4::class)
class YouTubeBroadcastsScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val calls = mutableListOf<String>()
    private val api = object : BroadcastsApi {
        override suspend fun listBroadcastPage(broadcastStatus: String, pageToken: String?) = Result.success(
            when (broadcastStatus) {
                "active" -> BroadcastPage(listOf(BroadcastInfo("l1", "Now", "live", "unlisted")), null)
                "upcoming" -> BroadcastPage(listOf(BroadcastInfo("u1", "Later", "ready", "private")), null)
                else -> BroadcastPage(listOf(BroadcastInfo("c1", "Before", "complete", "public")), null)
            },
        )

        override suspend fun transitionBroadcast(broadcastId: String, status: String) = done("transition $broadcastId $status")
        override suspend fun deleteBroadcast(broadcastId: String) = done("delete $broadcastId")
        override suspend fun setBroadcastPrivacy(broadcastId: String, privacy: YouTubePrivacy) =
            done("privacy $broadcastId ${privacy.apiValue}")

        private fun done(call: String): Result<Unit> {
            calls += call
            return Result.success(Unit)
        }
    }
    private val deleted = mutableListOf<String>()

    private fun show(inUse: String? = null, account: YouTubeAccount? = YouTubeAccount("ch")) {
        composeTestRule.setContent {
            YouTubeBroadcastsScreen(
                list = BroadcastList(api),
                account = account,
                inUseBroadcastId = inUse,
                startPending = false,
                onBack = {},
                onBroadcastEnded = {},
                onBroadcastDeleted = { deleted += it },
            )
        }
        composeTestRule.waitForIdle()
    }

    @Test
    fun listsEachBroadcastWithItsStatusAndWhoCanWatch() {
        show()

        composeTestRule.onNodeWithText("LIVE · 限定公開").assertIsDisplayed()
        composeTestRule.onNodeWithText("配信準備完了 · 非公開").assertIsDisplayed()
        composeTestRule.onNodeWithText("終了 · 公開").assertIsDisplayed()
    }

    @Test
    fun deletingAsksWithTheTitleAndThenRemovesTheRow() {
        show()

        composeTestRule.onNodeWithContentDescription("Later の操作").performClick()
        composeTestRule.onNodeWithText("削除").performClick()
        composeTestRule.onNodeWithText("「Later」", substring = true).assertIsDisplayed()
        assertEquals(emptyList<String>(), calls)
        composeTestRule.onNodeWithText("削除").performClick()
        composeTestRule.waitForIdle()

        assertEquals(listOf("delete u1"), calls)
        assertEquals(listOf("u1"), deleted)
        composeTestRule.onNodeWithText("Later").assertDoesNotExist()
    }

    @Test
    fun theBroadcastBeingStreamedToCannotBeEndedOrDeleted() {
        show(inUse = "l1")

        composeTestRule.onNodeWithText("このアプリで配信中").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Now の操作").performClick()
        composeTestRule.onNodeWithText("配信を終了").assertIsNotEnabled()
        composeTestRule.onNodeWithText("削除").assertIsNotEnabled()
        composeTestRule.onNodeWithText("公開設定を変更").assertIsEnabled()
    }

    @Test
    fun withoutAnAccountNothingIsListed() {
        show(account = null)

        composeTestRule.onNodeWithText("YouTube アカウントが未連携です", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Now").assertDoesNotExist()
    }
}
