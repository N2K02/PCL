package com.pcl.app

import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test

class CallActionColorContractTest {
    @Test fun dashboardCallActionsUseSemanticPairsConsistentWithCallAndIncomingScreens() {
        val source = sequenceOf(File("src/main/java/com/pcl/app/MainActivity.kt"),
            File("app/src/main/java/com/pcl/app/MainActivity.kt")).first { it.isFile }.readText()
        val answer = source.substringAfter("Button(onClick = { service?.answer() }").substringBefore("Text(\"Answer\")")
        assertTrue(answer.contains("containerColor = CallGreen"))
        assertTrue(answer.contains("contentColor = androidx.compose.ui.graphics.Color.White"))
        assertTrue(answer.contains("heightIn(min = 48.dp)"))
        val reject = source.substringAfter("OutlinedButton(onClick = { service?.reject() }").substringBefore("Text(\"Reject\")")
        assertTrue(reject.contains("contentColor = MaterialTheme.colorScheme.error"))
        assertTrue(reject.contains("heightIn(min = 48.dp)"))
        val hangup = source.substringAfter("Button(onClick = { service?.hangUp() }").substringBefore("Text(\"Hang up\")")
        assertTrue(hangup.contains("containerColor = MaterialTheme.colorScheme.error"))
        assertTrue(hangup.contains("contentColor = MaterialTheme.colorScheme.onError"))
        assertTrue(hangup.contains("heightIn(min = 48.dp)"))
    }

    @Test fun semanticAnswerForegroundMeetsTextContrast() {
        val source = sequenceOf(File("src/main/java/com/pcl/app/CallsScreen.kt"),
            File("app/src/main/java/com/pcl/app/CallsScreen.kt")).first { it.isFile }.readText()
        val hex = requireNotNull(Regex("val CallGreen = Color\\(0xFF([0-9A-Fa-f]{6})\\)").find(source)).groupValues[1]
        val rgb = hex.chunked(2).map { it.toInt(16) / 255.0 }
        fun linear(s: Double) = if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        val luminance = 0.2126 * linear(rgb[0]) + 0.7152 * linear(rgb[1]) + 0.0722 * linear(rgb[2])
        assertTrue("Answer white/green must meet WCAG 4.5:1", 1.05 / (0.05 + luminance) >= 4.5)
    }
}
