package dev.caraalink.aa

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatically starts Android Auto's developer head unit server using Shizuku
 * when the app opens and port 5277 is not yet listening.
 *
 * Opens Android Auto settings, dumps the UI hierarchy via `uiautomator`,
 * taps the overflow menu (⋮) and "Start head unit server", then returns to AA Bridge.
 */
object ShizukuServerStarter {

    private const val TAG = "ShizukuServerStarter"
    const val PERMISSION_REQUEST_CODE = 5277
    private const val DUMP_PATH = "/data/local/tmp/aa_bridge_ui.xml"
    private const val COOLDOWN_MS = 15_000L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shizuku-aa-starter").apply { isDaemon = true }
    }
    private val inProgress = AtomicBoolean(false)
    @Volatile
    private var lastAttemptAt = 0L

    data class TapPoint(val x: Int, val y: Int)

    /** True if the Shizuku binder is alive and this app has been granted permission. */
    fun hasPermission(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** True if Shizuku is running and can be asked for permission. */
    fun isShizukuAvailable(): Boolean = runCatching {
        Shizuku.pingBinder() && !Shizuku.isPreV11()
    }.getOrDefault(false)

    /**
     * Entry point called when [dev.caraalink.MainActivity] opens.
     * If the head unit server is already running, does nothing.
     * If Shizuku is running without permission, requests permission once.
     * If Shizuku permission is granted, starts the server in the background.
     */
    fun tryAutoStartOnLaunch(context: Context) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < COOLDOWN_MS) return

        executor.execute {
            if (AndroidAutoServer.isRunning()) {
                Log.d(TAG, "Head unit server already running; skipping auto-start")
                return@execute
            }
            if (!isShizukuAvailable()) {
                Log.d(TAG, "Shizuku not running; skipping auto-start")
                return@execute
            }
            if (!hasPermission()) {
                Log.i(TAG, "Requesting Shizuku permission for head unit server auto-start")
                runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }
                return@execute
            }
            startServerInternal(appContext)
        }
    }

    /** Called from MainActivity's Shizuku permission callback once permission is granted. */
    fun onPermissionGranted(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            if (!AndroidAutoServer.isRunning() && hasPermission()) {
                startServerInternal(appContext)
            }
        }
    }

    private fun startServerInternal(appContext: Context) {
        if (!inProgress.compareAndSet(false, true)) return
        lastAttemptAt = System.currentTimeMillis()
        try {
            if (AndroidAutoServer.isRunning()) return

            Log.i(TAG, "Opening Android Auto settings to start head unit server")
            if (!AndroidAutoServer.openSettings(appContext)) {
                Log.w(TAG, "Could not open Android Auto settings")
                return
            }

            // Wait for Android Auto settings screen to settle.
            Thread.sleep(1500)

            val (settingsXml, settingsErr) = dumpUiHierarchyWithRetry()
            val overflow = settingsXml?.let { findOverflowButton(it) }
            if (overflow != null) {
                Log.i(TAG, "Tapping overflow button at (${overflow.x}, ${overflow.y})")
                runShell("input tap ${overflow.x} ${overflow.y}")
            } else {
                // Fallback when uiautomator dump fails or ⋮ isn't found: KEYCODE_MENU opens the overflow menu.
                Log.w(TAG, "Overflow tap fallback via KEYCODE_MENU (dumpErr=$settingsErr)")
                runShell("input keyevent 82")
            }

            // Wait for overflow menu popup.
            Thread.sleep(700)

            val (menuXml, menuErr) = dumpUiHierarchyWithRetry()
            if (menuXml.isNullOrBlank()) {
                Log.w(TAG, "Failed to dump Android Auto overflow menu UI: $menuErr")
                showToast(appContext, "AA auto-start: menu dump failed (${menuErr.take(60)})")
                return
            }

            if (isServerAlreadyRunningInMenu(menuXml)) {
                Log.i(TAG, "Overflow menu shows 'Stop head unit server'; server already running")
                returnToApp(appContext)
                return
            }

            val startItem = findStartServerItem(menuXml)
            if (startItem == null) {
                Log.w(TAG, "Could not locate 'Start head unit server' in overflow menu")
                showToast(appContext, "AA auto-start: 'Start head unit server' not found")
                return
            }
            Log.i(TAG, "Tapping 'Start head unit server' at (${startItem.x}, ${startItem.y})")
            runShell("input tap ${startItem.x} ${startItem.y}")

            // Wait briefly for port 5277 to come up, then return to AA Bridge.
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                if (AndroidAutoServer.isRunning()) {
                    Log.i(TAG, "Head unit server is now listening on port ${AndroidAutoServer.PORT}")
                    AndroidAutoServer.cancelNeedsTap(appContext)
                    break
                }
                Thread.sleep(300)
            }

            returnToApp(appContext)
        } catch (t: Throwable) {
            Log.w(TAG, "Auto-start failed: ${t.message}", t)
        } finally {
            runCatching { runShell("rm -f $DUMP_PATH") }
            inProgress.set(false)
        }
    }

    private fun showToast(appContext: Context, message: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun returnToApp(appContext: Context) {
        val component = "${appContext.packageName}/dev.caraalink.MainActivity"
        runShell("am start -n $component --activity-reorder-to-front")
    }

    private fun dumpUiHierarchyWithRetry(attempts: Int = 2): Pair<String?, String> {
        var lastErr = "empty"
        val commands = listOf(
            "uiautomator dump --compressed /dev/tty 2>&1",
            "rm -f $DUMP_PATH && uiautomator dump --compressed $DUMP_PATH 2>&1 && cat $DUMP_PATH",
        )
        repeat(attempts) { attempt ->
            for (cmd in commands) {
                val out = runShell(cmd)
                if (out != null && out.contains("<hierarchy")) return out to ""
                lastErr = out?.trim()?.ifEmpty { "empty" } ?: "shell null"
                Log.w(TAG, "uiautomator dump attempt ${attempt + 1} failed: ${lastErr.take(200)}")
            }
            if (attempt + 1 < attempts) Thread.sleep(500)
        }
        return null to lastErr
    }

    /** Executes a shell command through Shizuku's privileged process API. */
    private fun runShell(command: String): String? = runCatching {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
        val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
        process.waitFor(8, TimeUnit.SECONDS)
        process.destroy()
        output
    }.onFailure {
        Log.w(TAG, "Shizuku shell command failed: ${it.message}")
    }.getOrNull()

    // --- Pure XML parsing helpers (unit-tested) ---

    private val nodeRegex = Regex("<node\\s+([^>]+)/?>")
    private val attrRegex = Regex("""(\w[\w-]*)="([^"]*)"""")
    private val boundsRegex = Regex("""\[(\d+),(\d+)]\[(\d+),(\d+)]""")

    internal fun parseBounds(bounds: String): TapPoint? {
        val m = boundsRegex.find(bounds) ?: return null
        val left = m.groupValues[1].toInt()
        val top = m.groupValues[2].toInt()
        val right = m.groupValues[3].toInt()
        val bottom = m.groupValues[4].toInt()
        return TapPoint((left + right) / 2, (top + bottom) / 2)
    }

    private fun parseRect(bounds: String): IntArray? {
        val m = boundsRegex.find(bounds) ?: return null
        return intArrayOf(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt(),
            m.groupValues[3].toInt(),
            m.groupValues[4].toInt(),
        )
    }

    internal fun findOverflowButton(xml: String): TapPoint? {
        val overflowDescs = listOf(
            "more options",
            "المزيد من الخيارات",
            "overflow",
        )
        var toolbarFallback: Pair<Int, TapPoint>? = null
        for (match in nodeRegex.findAll(xml)) {
            val attrs = parseAttrs(match.groupValues[1])
            val desc = attrs["content-desc"]?.lowercase().orEmpty()
            val bounds = attrs["bounds"] ?: continue
            if (overflowDescs.any { desc.contains(it) }) {
                return parseBounds(bounds)
            }
            // Fallback: rightmost clickable ImageView/ImageButton in the top app bar.
            val cls = attrs["class"].orEmpty()
            if (attrs["clickable"] == "true" && (cls.endsWith("ImageView") || cls.endsWith("ImageButton"))) {
                val rect = parseRect(bounds) ?: continue
                if (rect[1] < 320 && rect[3] < 400) {
                    val right = rect[2]
                    if (toolbarFallback == null || right > toolbarFallback.first) {
                        toolbarFallback = right to TapPoint((rect[0] + rect[2]) / 2, (rect[1] + rect[3]) / 2)
                    }
                }
            }
        }
        return toolbarFallback?.second
    }

    internal fun findStartServerItem(xml: String): TapPoint? {
        for (match in nodeRegex.findAll(xml)) {
            val attrs = parseAttrs(match.groupValues[1])
            val label = "${attrs["text"].orEmpty()} ${attrs["content-desc"].orEmpty()}".lowercase()
            val isStart = (label.contains("start") && label.contains("head unit server")) ||
                (label.contains("بدء") && label.contains("خادم"))
            if (isStart) {
                val bounds = attrs["bounds"] ?: continue
                return parseBounds(bounds)
            }
        }
        return null
    }

    internal fun isServerAlreadyRunningInMenu(xml: String): Boolean {
        for (match in nodeRegex.findAll(xml)) {
            val attrs = parseAttrs(match.groupValues[1])
            val label = "${attrs["text"].orEmpty()} ${attrs["content-desc"].orEmpty()}".lowercase()
            val isStop = (label.contains("stop") && label.contains("head unit server")) ||
                (label.contains("إيقاف") && label.contains("خادم"))
            if (isStop) return true
        }
        return false
    }

    private fun parseAttrs(raw: String): Map<String, String> =
        attrRegex.findAll(raw).associate { it.groupValues[1] to it.groupValues[2] }
}
