package com.pcl.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared theme vibrates on every tap; a second vibration from the keypad would double it. */
class TouchFeedbackContractTest {
    private fun source(path: String) = listOf(File(path), File("app/$path")).first { it.isFile }.readText()

    @Test fun theKeypadLeavesVibrationToTheTheme() {
        val calls = source("src/main/java/com/pcl/app/CallsScreen.kt")
        assertFalse(calls.contains("performHapticFeedback"))
        assertTrue(source("src/main/java/com/pcl/app/MainActivity.kt").contains("N2K02Theme(content = content)"))
    }

    @Test fun theNumberItselfDoesNotVibrateWithoutDoingAnything() {
        val calls = source("src/main/java/com/pcl/app/CallsScreen.kt")
        assertTrue(Regex("""N2K02TouchFeedback\(enabled = false\) \{\s+Text\(\s+if \(number\.isEmpty\(\)\) "Enter a number"""")
            .containsMatchIn(calls))
    }
}
