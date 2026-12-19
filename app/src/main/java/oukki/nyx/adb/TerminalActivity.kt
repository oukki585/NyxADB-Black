package oukki.nyx.adb

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlin.concurrent.thread

class TerminalActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var terminalView: TerminalView
    private lateinit var modeSpinner: Spinner
    private lateinit var ctrlButton: HoloButton

    private var session: TerminalSession? = null
    private var bridge: ShellBridge? = null

    private var ctrlActive = false
    private var textSizePx = 0
    private var imeVisible = false

    private var ready = false
    private var finishing = false
    private var sessionStarted = false
    private var spinnerPrimed = false
    private var sessionGeneration = 0
    private var keepAliveRunning = false

    private val visibleModes = intArrayOf(MODE_ADB_ROOT, MODE_SU)

    private val client = object : TerminalViewClient, TerminalSessionClient {
        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                val step = terminalView.dp(2)
                textSizePx = (textSizePx + if (scale > 1f) step else -step)
                    .coerceIn(terminalView.dp(8), terminalView.dp(32))
                terminalView.setTextSize(textSizePx)
                return 1.0f
            }
            return scale
        }

        override fun onSingleTapUp(e: MotionEvent?) {
            if (finishing || !ready) return
            showKeyboard()
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) {}
        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
        override fun onLongPress(event: MotionEvent?): Boolean = false
        override fun readControlKey(): Boolean = ctrlActive
        override fun readAltKey(): Boolean = false
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
            if (ctrlActive) {
                ctrlActive = false
                mainHandler.post {
                    try { ctrlButton.isSelected = false } catch (_: Exception) {}
                }
            }
            return false
        }

        override fun onEmulatorSet() {
            mainHandler.postDelayed({ pushSizeAsync() }, 200)
        }

        override fun onTextChanged(changedSession: TerminalSession?) {
            if (finishing || !ready) return
            try {
                terminalView.onScreenUpdated()
            } catch (e: Exception) {
                Log.e(TAG, "onTextChanged", e)
            }
        }

        override fun onTitleChanged(changedSession: TerminalSession?) {}

        override fun onSessionFinished(finishedSession: TerminalSession?) {
            // Shell exited (e.g. user typed exit) — drop FGS/wakelock immediately
            mainHandler.post {
                stopKeepAlive()
                if (finishing || !ready) return@post
                try {
                    terminalView.onScreenUpdated()
                } catch (e: Exception) {
                    Log.e(TAG, "onSessionFinished", e)
                }
            }
        }

        override fun onCopyTextToClipboard(session: TerminalSession?, text: String?) {
            try {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("terminal", text ?: ""))
            } catch (e: Exception) {
                Log.e(TAG, "copy", e)
            }
        }

        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            try {
                val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
                if (clip.itemCount == 0) return
                val text = clip.getItemAt(0).coerceToText(this@TerminalActivity)
                if (!text.isNullOrEmpty()) session?.emulator?.paste(text.toString())
            } catch (e: Exception) {
                Log.e(TAG, "paste", e)
            }
        }

        override fun onBell(session: TerminalSession?) {}
        override fun onColorsChanged(session: TerminalSession?) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) { Log.e(tag, message ?: "") }
        override fun logWarn(tag: String?, message: String?) { Log.w(tag, message ?: "") }
        override fun logInfo(tag: String?, message: String?) { Log.i(tag, message ?: "") }
        override fun logDebug(tag: String?, message: String?) { Log.d(tag, message ?: "") }
        override fun logVerbose(tag: String?, message: String?) { Log.v(tag, message ?: "") }
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag, message ?: "", e) }
        override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag, "error", e) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(buildUi())
        ready = true
        maybeRequestNotifications()
    }

    private fun maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIF)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || finishing || !ready) return
        if (!sessionStarted) {
            sessionStarted = true
            startSession(modeFromSpinner())
        }
    }

    override fun onStop() {
        try { hideKeyboard() } catch (_: Exception) {}
        super.onStop()
    }

    override fun onDestroy() {
        finishing = true
        ready = false
        mainHandler.removeCallbacksAndMessages(null)
        stopKeepAlive()
        stopSession()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (finishing) return
        if (imeVisible) {
            hideKeyboard()
            return
        }
        if (session != null || bridge != null) {
            AlertDialog.Builder(this)
                .setTitle(R.string.confirm_exit_title)
                .setMessage(R.string.confirm_exit_message)
                .setPositiveButton(R.string.confirm_exit_yes) { _, _ -> leaveTerminal() }
                .setNegativeButton(R.string.confirm_exit_no, null)
                .show()
            return
        }
        leaveTerminal()
    }

    private fun leaveTerminal() {
        finishing = true
        ready = false
        stopKeepAlive()
        try { stopSession() } catch (e: Exception) { Log.e(TAG, "stop on back", e) }
        try {
            super.onBackPressed()
        } catch (e: Exception) {
            Log.e(TAG, "onBackPressed", e)
            try { finish() } catch (_: Exception) {}
        }
    }

    private fun showKeyboard() {
        if (finishing || !ready) return
        try {
            terminalView.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            terminalView.post {
                if (finishing || !ready) return@post
                try {
                    imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
                } catch (e: Exception) {
                    Log.e(TAG, "showSoftInput", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "showKeyboard", e)
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            imm.hideSoftInputFromWindow(terminalView.windowToken, 0)
        } catch (e: Exception) {
            Log.e(TAG, "hideKeyboard", e)
        } finally {
            imeVisible = false
        }
    }

    private fun modeFromSpinner(): Int {
        val i = modeSpinner.selectedItemPosition.coerceIn(0, visibleModes.lastIndex)
        return visibleModes[i]
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLACK)
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        modeSpinner = Spinner(this)
        val modes = listOf(R.string.term_mode_root, R.string.term_mode_su).map { getString(it) }
        modeSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!spinnerPrimed) {
                    spinnerPrimed = true
                    return
                }
                if (ready && !finishing && sessionStarted) {
                    confirmRestart(visibleModes[position.coerceIn(0, visibleModes.lastIndex)])
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        top.addView(modeSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(HoloButton(this, getString(R.string.btn_restart)).apply {
            minHeight = dp(40)
            setOnClickListener {
                if (ready && !finishing) confirmRestart(modeFromSpinner())
            }
        })
        root.addView(top)
        root.addView(
            View(this).apply { setBackgroundColor(BLUE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        )

        textSizePx = dp(14)
        terminalView = TerminalView(this, null).apply {
            setTerminalViewClient(client)
            setTextSize(textSizePx)
            setTypeface(Typeface.MONOSPACE)
            isFocusable = true
            isFocusableInTouchMode = true
            keepScreenOn = true
        }
        root.addView(
            terminalView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val keys = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keys.addView(extraKey("esc") { terminalView.handleKeyCode(KeyEvent.KEYCODE_ESCAPE, 0) })
        keys.addView(extraKey("tab") { terminalView.handleKeyCode(KeyEvent.KEYCODE_TAB, 0) })
        ctrlButton = extraKey("ctrl") {
            ctrlActive = !ctrlActive
            ctrlButton.isSelected = ctrlActive
        }
        keys.addView(ctrlButton)
        keys.addView(extraKey("←") { terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_LEFT, 0) })
        keys.addView(extraKey("↓") { terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_DOWN, 0) })
        keys.addView(extraKey("↑") { terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_UP, 0) })
        keys.addView(extraKey("→") { terminalView.handleKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT, 0) })
        for (ch in listOf('/', '-', '|', '~', '*', '.')) {
            keys.addView(extraKey(ch.toString()) {
                terminalView.inputCodePoint(ch.code, false, false)
            })
        }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(keys)
        })

        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                val ime = insets.getInsets(WindowInsets.Type.ime())
                imeVisible = ime.bottom > 0
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            } else {
                @Suppress("DEPRECATION")
                val bottom = insets.systemWindowInsetBottom
                imeVisible = bottom > dp(100)
                v.setPadding(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, bottom
                )
            }
            insets
        }
        root.requestApplyInsets()
        return root
    }

    private fun confirmRestart(mode: Int) {
        if (session == null && bridge == null) {
            startSession(mode)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_restart_title)
            .setMessage(R.string.confirm_restart_message)
            .setPositiveButton(R.string.confirm_exit_yes) { _, _ -> startSession(mode) }
            .setNegativeButton(R.string.confirm_exit_no, null)
            .show()
    }

    private fun extraKey(label: String, action: () -> Unit): HoloButton =
        HoloButton(this, label).apply {
            textSize = 13f
            minHeight = dp(44)
            minWidth = dp(48)
            setPadding(dp(6), 0, dp(6), 0)
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener {
                if (!finishing && ready) action()
            }
        }

    private fun startKeepAlive() {
        if (keepAliveRunning) return
        keepAliveRunning = true
        TerminalKeepAliveService.start(applicationContext)
    }

    private fun stopKeepAlive() {
        if (!keepAliveRunning) return
        keepAliveRunning = false
        TerminalKeepAliveService.stop(applicationContext)
    }

    private fun startSession(mode: Int) {
        if (!ready || finishing) return
        val gen = ++sessionGeneration
        stopSession()

        val home = filesDir.absolutePath
        val cache = cacheDir.absolutePath
        val appCtx = applicationContext

        thread(name = "nyx-start-session", isDaemon = true) {
            if (gen != sessionGeneration || finishing) return@thread

            val env = arrayOf(
                "TERM=xterm-256color",
                "COLORTERM=truecolor",
                "HOME=$home",
                "TMPDIR=$cache",
                "LANG=en_US.UTF-8",
                "PATH=/system/bin:/system/xbin:/sbin:/vendor/bin:/debug_ramdisk",
                "ANDROID_ROOT=/system",
                "ANDROID_DATA=/data"
            )

            val args: Array<String>
            var newBridge: ShellBridge? = null

            if (mode == MODE_SU) {
                args = arrayOf("sh", "-c", "exec su")
            } else {
                try {
                    newBridge = ShellBridge(
                        appCtx,
                        rootFirst = mode == MODE_ADB_ROOT,
                        sizeProvider = {
                            if (gen != sessionGeneration) return@ShellBridge null
                            try {
                                session?.emulator?.let { Pair(it.mRows, it.mColumns) }
                            } catch (_: Exception) {
                                null
                            }
                        }
                    )
                } catch (e: Exception) {
                    mainHandler.post {
                        if (!finishing) Toast.makeText(this, e.message ?: "bridge error", Toast.LENGTH_LONG).show()
                    }
                    Log.e(TAG, "bridge create", e)
                    return@thread
                }

                newBridge.start()
                if (!newBridge.awaitListening(3000)) {
                    try { newBridge.close() } catch (_: Exception) {}
                    mainHandler.post {
                        if (!finishing) Toast.makeText(this, "bridge failed to listen", Toast.LENGTH_LONG).show()
                    }
                    return@thread
                }
                if (gen != sessionGeneration || finishing) {
                    try { newBridge.close() } catch (_: Exception) {}
                    return@thread
                }

                val script = "stty raw -echo 2>/dev/null; " +
                    "{ printf '%s\\n' '${newBridge.token}'; cat; } | " +
                    "(toybox nc 127.0.0.1 ${newBridge.port} 2>/dev/null || nc 127.0.0.1 ${newBridge.port})"
                args = arrayOf("sh", "-c", script)
            }

            mainHandler.post {
                if (gen != sessionGeneration || finishing || !ready) {
                    try { newBridge?.close() } catch (_: Exception) {}
                    return@post
                }
                try {
                    bridge = newBridge
                    val newSession = TerminalSession("/system/bin/sh", home, args, env, 4000, client)
                    session = newSession
                    terminalView.attachSession(newSession)
                    terminalView.requestFocus()
                    startKeepAlive()
                } catch (e: Exception) {
                    Log.e(TAG, "startSession", e)
                    Toast.makeText(this, e.message ?: e.javaClass.simpleName, Toast.LENGTH_LONG).show()
                    stopSession()
                }
            }
        }
    }

    private fun stopSession() {
        val b = bridge
        bridge = null
        val s = session
        session = null
        try { b?.close() } catch (_: Exception) {}
        try { s?.finishIfRunning() } catch (_: Exception) {}
    }

    private fun pushSizeAsync() {
        if (finishing || !ready) return
        val b = bridge ?: return
        val emulator = session?.emulator ?: return
        val rows = emulator.mRows
        val cols = emulator.mColumns
        if (rows <= 0 || cols <= 0) return
        try {
            b.resize(rows, cols)
        } catch (e: Exception) {
            Log.e(TAG, "pushSizeAsync", e)
        }
    }

    companion object {
        private const val TAG = "NyxADB"
        private const val REQ_POST_NOTIF = 1001
        @Suppress("unused")
        private const val MODE_ADB_SHELL = 0
        private const val MODE_ADB_ROOT = 1
        private const val MODE_SU = 2
    }
}
