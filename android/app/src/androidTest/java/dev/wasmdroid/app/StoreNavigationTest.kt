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
        if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label)) return node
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

    /** Dedicated test install. Open only the reviewed board, then confirm the live page read from SQLite. */
    internal fun board(name: String, task: String) = launch {
        find("Get started")
        click("My apps")
        val title = find(name)
        val action = generateSequence(title) { it.parent }.mapNotNull { visible(it, "Open") }.first()
        val open = generateSequence(action) { it.parent }.first { it.isClickable && it.isEnabled }
        assertTrue(open.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        find(context.getString(R.string.back))
        val provider = android.webkit.WebView.getCurrentWebViewPackage()?.versionName
        val multi = androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)
        check(multi) { "WebView $provider lacks isolated profiles" }
        try {
            find(task, 25000)
        } catch (failure: Exception) {
            val root = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow)
            val labels = listOf("Refresh", "Add", "No tasks yet.", "Task board", "Database unavailable. Refresh to check the latest saved tasks before retrying.", context.getString(R.string.webview_failed), context.getString(R.string.webview_isolation_required))
            throw AssertionError("WebView $provider. Matched page states: ${labels.filter { visible(root, it) != null }}", failure)
        }
        click("Done $task")
        find("Undo $task")
        click("Refresh")
        find(task)
        click(context.getString(R.string.back))
        find(name)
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
