package com.pcl.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** Guard shared grouped settings, real callbacks and no duplicate updater title. */
class SettingsConsistencyContractTest {
    private fun source(name: String): String {
        val relative = "app/src/main/java/com/pcl/app/$name"
        return listOf(File(relative), File("../$relative")).firstOrNull { it.isFile }?.readText()
            ?: error("Missing $relative")
    }

    @Test fun settingsUsesConsistentRowsAndUpdatePlacement() {
        val main = source("MainActivity.kt")
        val menu = main.substringAfter("if (screen == MainTab.SETTINGS && !showingPermissions) {", "")
            .substringBefore("if (screen == MainTab.SETTINGS && showingPermissions) {")
        assertTrue(menu.isNotBlank())
        assertTrue(menu.contains("N2K02SettingsGroup(title = \"Manage your connection\")"))
        assertTrue(menu.contains("title = \"Permissions\""))
        assertTrue(menu.contains("onClick = { showingPermissions = true }"))
        assertTrue(menu.contains("N2K02SettingsDivider()"))
        assertTrue(menu.contains("N2K02SettingsGroup(title = \"App information\")"))
        assertTrue(menu.contains("title = \"About & updates\""))
        assertTrue(menu.contains("onClick = { screen = MainTab.UPDATE }"))
        assertTrue(menu.indexOf("N2K02SettingsGroup(title = \"App information\")") < menu.indexOf("title = \"About & updates\""))
        assertTrue(main.contains("N2K02SettingsGroup(title = \"Phone role\")"))
        assertTrue(main.contains("N2K02SettingsGroup(title = \"Required access\")"))
        assertTrue(main.contains("requestPermissions(arrayOf(permission), 1)"))
        assertTrue(main.contains("enabled = !running"))
        assertTrue("Settings page is retained when theme/font changes recreate the Activity",
            main.contains("var screen by rememberSaveable"))
        assertTrue(main.contains("var showingPermissions by rememberSaveable"))
        assertTrue(main.contains("key(screen, showingPermissions) { rememberScrollState() }"))
        assertTrue(main.contains("if (savedInstanceState == null) handleOpenTab(intent)"))
        assertTrue(main.contains("onClick = if (enabled) onClick else null"))
    }

    @Test fun incomingAndInAppCallControlsShareReadableSemanticColors() {
        val calls = source("CallsScreen.kt")
        val incoming = source("IncomingCallActivity.kt")
        val hex = Regex("""val CallGreen = Color\(0xFF([0-9A-Fa-f]{6})\)""").find(calls)!!.groupValues[1].toInt(16)
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val luminance = 0.2126 * channel(hex shr 16 and 255) + 0.7152 * channel(hex shr 8 and 255) + 0.0722 * channel(hex and 255)
        assertTrue("White answer text and icon must have WCAG AA contrast", 1.05 / (luminance + 0.05) >= 4.5)
        assertTrue(incoming.contains("N2K02DashboardTheme {"))
        assertTrue(incoming.contains("CallGreen, Color.White"))
        assertTrue(calls.contains("N2K02DashboardTone.GOOD.uiAccent"))
    }
}
