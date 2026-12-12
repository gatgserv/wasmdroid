package dev.wasmdroid.app

import android.app.KeyguardManager
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

/** Non-destructive checks using the same accessibility actions as assistive technology. */
class StoreNavigationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun visible(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && node.text?.toString() == label) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            visible(child, label)?.let { return it }
        }
        return null
    }

    private fun find(label: String, timeout: Long = 12000): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root?.packageName?.toString() == context.packageName) {
                visible(root, label)?.let { return it }
            }
            SystemClock.sleep(120)
        } while (SystemClock.elapsedRealtime() < deadline)
        val root = instrumentation.uiAutomation.rootInActiveWindow
        error("Missing visible control: $label, appFocused=${root?.packageName == context.packageName}, nodes=${root?.childCount}, locked=${context.getSystemService(KeyguardManager::class.java).isKeyguardLocked}")
    }

    private fun click(label: String) {
        val node = generateSequence(find(label)) { it.parent }.first { it.isClickable && it.isEnabled }
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun launch(body: () -> Unit) {
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            instrumentation.runOnMainSync {
                activity.setTurnScreenOn(true)
                activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            body()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    @Test fun destinations() = launch {
        find("Get started")
        click("My apps")
        find(context.getString(R.string.groups))
        click("Settings")
        find(context.getString(R.string.settings_subtitle))
        click("Store")
        find("Get started")
    }

    /** Requires ProjectAcceptanceTest#privateNotesDatabase to have installed the pinned module. */
    @Test fun reviewImportedNotes() = launch {
        find("Private notes")
        click("Review setup")
        find("Create private notes")
        find("Create group")
        click("Cancel")
        find("Private notes")
    }
}
