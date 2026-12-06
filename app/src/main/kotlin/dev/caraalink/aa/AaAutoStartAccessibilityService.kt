package dev.caraalink.aa

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import dev.caraalink.MainActivity
import java.util.concurrent.Executors

/**
 * Accessibility service that automatically taps ⋮ -> "Start head unit server"
 * inside Android Auto settings when AA Bridge opens and port 5277 isn't listening.
 */
class AaAutoStartAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AaAutoStartA11y"
        private const val COOLDOWN_MS = 10_000L
        private const val TIMEOUT_MS = 10_000L

        @Volatile private var instance: AaAutoStartAccessibilityService? = null
        @Volatile private var pendingStart = false
        @Volatile private var tappedOverflow = false
        @Volatile private var deadlineAt = 0L
        @Volatile private var lastAttemptAt = 0L
        @Volatile private var promptedEnable = false

        private val mainHandler = Handler(Looper.getMainLooper())
        private val ioExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "aa-autostart-check").apply { isDaemon = true }
        }

        fun isRunning(): Boolean = instance != null

        /** Called from MainActivity.onStart() when AA Bridge opens. */
        fun requestAutoStart(context: Context) {
            val appContext = context.applicationContext
            val now = System.currentTimeMillis()
            if (pendingStart && now < deadlineAt) return
            if (now - lastAttemptAt < COOLDOWN_MS) return

            ioExecutor.execute {
                if (AndroidAutoServer.isRunning()) {
                    Log.d(TAG, "Head unit server already running; nothing to do")
                    return@execute
                }
                if (instance == null) {
                    if (!promptedEnable) {
                        promptedEnable = true
                        mainHandler.post {
                            Toast.makeText(
                                appContext,
                                "Enable 'AA Bridge' in Accessibility to auto-start the head unit server",
                                Toast.LENGTH_LONG,
                            ).show()
                            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { appContext.startActivity(intent) }
                        }
                    }
                    return@execute
                }

                lastAttemptAt = System.currentTimeMillis()
                pendingStart = true
                tappedOverflow = false
                deadlineAt = lastAttemptAt + TIMEOUT_MS
                Log.i(TAG, "Opening Android Auto settings for auto-start")
                mainHandler.post {
                    if (!AndroidAutoServer.openSettings(appContext)) {
                        pendingStart = false
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!pendingStart) return
        if (System.currentTimeMillis() > deadlineAt) {
            Log.w(TAG, "Auto-start timed out")
            pendingStart = false
            return
        }

        val root = rootInActiveWindow ?: return

        // 1. Check if overflow menu already shows "Stop head unit server" (already running).
        if (findNode(root) { isStopServerLabel(it) } != null) {
            Log.i(TAG, "Server already running ('Stop head unit server' visible); returning to AA Bridge")
            pendingStart = false
            returnToApp()
            return
        }

        // 2. Check if "Start head unit server" is visible in the overflow menu.
        val startNode = findNode(root) { isStartServerLabel(it) }
        if (startNode != null) {
            Log.i(TAG, "Clicking 'Start head unit server'")
            if (clickSelfOrParent(startNode)) {
                pendingStart = false
                mainHandler.postDelayed({
                    AndroidAutoServer.cancelNeedsTap(applicationContext)
                    returnToApp()
                }, 700L)
            }
            return
        }

        // 3. Otherwise, tap the overflow (⋮) button once.
        if (!tappedOverflow) {
            val overflow = findOverflowNode(root)
            if (overflow != null) {
                Log.i(TAG, "Clicking overflow (⋮) button")
                if (clickSelfOrParent(overflow)) {
                    tappedOverflow = true
                }
            }
        }
    }

    override fun onInterrupt() {
        pendingStart = false
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        pendingStart = false
        super.onDestroy()
    }

    private fun returnToApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        runCatching { startActivity(intent) }
    }

    private fun clickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (cur.isClickable) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
        }
        return false
    }

    private fun findOverflowNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val byDesc = findNode(root) { node ->
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            desc.contains("more options") || desc.contains("المزيد من الخيارات") || desc.contains("overflow")
        }
        if (byDesc != null) return byDesc

        // Fallback: rightmost clickable ImageView/ImageButton in the top app bar.
        var best: AccessibilityNodeInfo? = null
        var bestRight = -1
        val rect = Rect()
        walk(root) { node ->
            val cls = node.className?.toString().orEmpty()
            if (node.isClickable && (cls.endsWith("ImageView") || cls.endsWith("ImageButton"))) {
                node.getBoundsInScreen(rect)
                if (rect.top < 320 && rect.bottom < 400 && rect.right > bestRight) {
                    bestRight = rect.right
                    best = node
                }
            }
        }
        return best
    }

    private fun isStartServerLabel(node: AccessibilityNodeInfo): Boolean {
        val label = "${node.text ?: ""} ${node.contentDescription ?: ""}".lowercase()
        return (label.contains("start") && label.contains("head unit server")) ||
            (label.contains("بدء") && label.contains("خادم"))
    }

    private fun isStopServerLabel(node: AccessibilityNodeInfo): Boolean {
        val label = "${node.text ?: ""} ${node.contentDescription ?: ""}".lowercase()
        return (label.contains("stop") && label.contains("head unit server")) ||
            (label.contains("إيقاف") && label.contains("خادم"))
    }

    private fun findNode(root: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(root)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNode(child, predicate)
            if (found != null) return found
        }
        return null
    }

    private fun walk(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        visit(root)
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            walk(child, visit)
        }
    }
}
