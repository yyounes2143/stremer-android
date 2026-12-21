package com.streamer.android

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsNavigationRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun enteringSettingsMultipleTimesAndNavigatingSubscreensWorksOnApi35() {
        composeRule.waitForIdle()

        // Navigate to Settings
        composeRule.onNodeWithTag("nav_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").assertExists()

        // Switch away to Downloads and back to Settings (tests saveState / restoreState)
        composeRule.onNodeWithTag("nav_downloads").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").assertExists()

        // Scroll every item down to the bottom of Settings
        for (i in 0..13) {
            composeRule.onNodeWithTag("settings_screen").performScrollToIndex(i)
            composeRule.waitForIdle()
        }

        // Open Cloud Connection ("اتصال سحابي") at the bottom of Settings and verify protocol switching
        composeRule.onNodeWithTag("settings_cloud_connection_card").assertExists().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("router_storage_screen").assertExists()
        composeRule.onNodeWithTag("router_protocol_ftp").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("router_protocol_smb").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("router_back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen").assertExists()
    }
}
