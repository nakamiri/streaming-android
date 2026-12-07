package com.reaream.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsNavigationTest {

    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        android.Manifest.permission.CAMERA,
        android.Manifest.permission.RECORD_AUDIO,
    )

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    // Screens appear after settings load and navigation finish, which the Compose idle check does not wait for.
    private fun awaitText(text: String): SemanticsNodeInteraction {
        composeTestRule.waitUntil(TIMEOUT_MS) {
            composeTestRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        return composeTestRule.onNodeWithText(text)
    }

    private fun awaitDescription(description: String): SemanticsNodeInteraction {
        composeTestRule.waitUntil(TIMEOUT_MS) {
            composeTestRule.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
        return composeTestRule.onNodeWithContentDescription(description)
    }

    private fun openSettings() {
        awaitDescription("Settings").performClick()
        awaitText("Streams")
    }

    @Test
    fun settingsButtonOpensSettingsScreen() {
        openSettings()
        awaitText("Settings").assertIsDisplayed()
        awaitText("Streams").assertIsDisplayed()
        awaitText("Camera").assertIsDisplayed()
        awaitText("Widgets").assertIsDisplayed()
    }

    @Test
    fun widgetSettingsScreenOpens() {
        openSettings()
        awaitText("Widgets").performClick()
        awaitText("時計を表示").assertIsDisplayed()
        awaitText("位置情報を表示").assertIsDisplayed()
        awaitText("速度を表示").assertIsDisplayed()
        awaitText("地図を表示").assertIsDisplayed()
    }

    @Test
    fun mapWidgetSettingsSectionExists() {
        openSettings()
        awaitText("Widgets").performClick()
        awaitText("地図").performScrollTo().assertIsDisplayed()
        awaitText("地図を表示").performScrollTo().assertIsDisplayed()
        awaitText("配信映像にミニマップを表示（位置情報の権限が必要）").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun backFromSettingsReturnsToCameraScreen() {
        openSettings()
        awaitText("Settings").assertIsDisplayed()
        awaitDescription("Back").performClick()
        awaitDescription("Go Live").assertIsDisplayed()
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}
