package oukki.nyx.adb

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var usbStatusView: TextView
    private lateinit var authStatusView: TextView

    private var authGranted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        usbStatusView.text = getString(R.string.usb_status_unknown)
        authStatusView.text = getString(R.string.auth_status_unknown)
    }

    private fun buildUi(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }

        column.addView(TextView(this).apply {
            text = getString(R.string.app_name).uppercase()
            setTextColor(Color.WHITE)
            textSize = 26f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        })
        column.addView(View(this).apply { setBackgroundColor(BLUE) }, lp(dp(2)))

        column.addView(sectionHeader(this, getString(R.string.sec_status)))
        usbStatusView = statusLine()
        column.addView(usbStatusView)
        authStatusView = statusLine()
        column.addView(authStatusView)

        column.addView(sectionHeader(this, getString(R.string.sec_usb)))
        column.addView(dimText(getString(R.string.usb_hint)).apply { setPadding(0, dp(8), 0, dp(8)) })
        column.addView(HoloButton(this, getString(R.string.btn_check_usb)).apply {
            setOnClickListener { checkUsb() }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        column.addView(HoloButton(this, getString(R.string.btn_request_auth)).apply {
            setOnClickListener { requestUsbAuth() }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        column.addView(HoloButton(this, getString(R.string.btn_check_auth)).apply {
            setOnClickListener { checkAuth() }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        column.addView(HoloButton(this, getString(R.string.btn_usb_settings)).apply {
            setOnClickListener { openDeveloperOptions(highlightKey = "enable_adb") }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        column.addView(sectionHeader(this, getString(R.string.sec_root)))
        column.addView(dimText(getString(R.string.root_hint)).apply { setPadding(0, dp(8), 0, dp(8)) })
        column.addView(HoloButton(this, getString(R.string.btn_root_settings)).apply {
            setOnClickListener { openDeveloperOptions(highlightKey = "enable_adb_root") }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        column.addView(sectionHeader(this, getString(R.string.sec_tools)))
        column.addView(HoloButton(this, getString(R.string.btn_terminal)).apply {
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TerminalActivity::class.java))
            }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(BLACK)
            isFillViewport = true
            addView(column)
        }
        scroll.applyInsetsAsPadding()
        return scroll
    }

    private fun lp(height: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)

    private fun dimText(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(TEXT_DIM)
        textSize = 13f
    }

    private fun statusLine() = TextView(this).apply {
        setTextColor(Color.WHITE)
        textSize = 15f
        setPadding(0, dp(4), 0, dp(4))
        typeface = Typeface.MONOSPACE
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun checkUsb() {
        toast(getString(R.string.toast_working))
        thread(name = "nyx-check-usb") {
            val on = isUsbAdbEnabled()
            ui.post {
                usbStatusView.text = getString(if (on) R.string.usb_status_on else R.string.usb_status_off)
                toast(getString(R.string.toast_done))
            }
        }
    }

    private fun checkAuth() {
        toast(getString(R.string.toast_working))
        thread(name = "nyx-check-auth") {
            // Open a short-lived shell: stream only — do NOT disconnect the shared
            // AdbConnection (that would kill a terminal mid-dd).
            val ok = try {
                NyxAdb.ensureConnected(this)
                NyxAdb.shell(this, "echo nyx-auth-check")
                true
            } catch (_: Exception) {
                false
            }
            // No NyxAdb.disconnect here on purpose.
            ui.post {
                authGranted = ok
                authStatusView.text = getString(
                    if (ok) R.string.auth_status_ok else R.string.auth_status_fail
                )
                toast(getString(R.string.toast_done))
            }
        }
    }

    private fun isUsbAdbEnabled(): Boolean {
        try {
            if (Settings.Global.getInt(contentResolver, Settings.Global.ADB_ENABLED, 0) == 1) return true
        } catch (_: Exception) {}
        val usbConfig = readProp("sys.usb.config").orEmpty()
        if (usbConfig.contains("adb", ignoreCase = true)) return true
        val usbState = readProp("sys.usb.state").orEmpty()
        if (usbState.contains("adb", ignoreCase = true)) return true
        val adbd = readProp("init.svc.adbd").orEmpty()
        if (adbd == "running") return true
        return false
    }

    private fun readProp(name: String): String? {
        return try {
            val pb = ProcessBuilder("/system/bin/getprop", name)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            if (out.isEmpty()) null else out
        } catch (e: Exception) {
            try {
                val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/sh", "-c", "getprop $name"))
                val out = proc.inputStream.bufferedReader().readText().trim()
                proc.waitFor()
                if (out.isEmpty()) null else out
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun openDeveloperOptions(highlightKey: String? = null) {
        val keysToTry = buildList {
            if (!highlightKey.isNullOrBlank()) add(highlightKey)
            add("enable_adb_root")
            add("enable_adb")
        }.distinct()

        val baseCandidates = listOf(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent("com.android.settings.APPLICATION_DEVELOPMENT_SETTINGS"),
            Intent().setClassName("com.android.settings", "com.android.settings.Settings\$DevelopmentSettingsDashboardActivity"),
            Intent().setClassName("com.android.settings", "com.android.settings.Settings\$DevelopmentSettingsActivity"),
            Intent().setClassName("com.android.settings", "com.android.settings.DevelopmentSettings")
        )

        for (key in keysToTry) {
            for (base in baseCandidates) {
                try {
                    val intent = Intent(base)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    intent.putExtra(":settings:fragment_args_key", key)
                    val args = Bundle().apply { putString(":settings:fragment_args_key", key) }
                    intent.putExtra(":settings:show_fragment_args", args)
                    startActivity(intent)
                    toast(getString(R.string.toast_open_dev))
                    return
                } catch (_: Exception) {
                }
            }
        }

        for (base in baseCandidates) {
            try {
                val intent = Intent(base)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                toast(getString(R.string.toast_open_dev))
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (_: Exception) {
        }
        toast(getString(R.string.toast_open_dev))
    }

    private fun requestUsbAuth() {
        if (authGranted) {
            toast(getString(R.string.toast_auth_already))
            authStatusView.text = getString(R.string.auth_status_ok)
            return
        }
        toast(getString(R.string.toast_working))
        thread(name = "nyx-auth") {
            val result = try {
                NyxAdb.ensureConnected(this)
                NyxAdb.shell(this, "echo nyx-ok")
                // Do not disconnect — terminal may be using the same connection.
                AuthResult.Ok
            } catch (e: Exception) {
                AuthResult.Fail(e.message ?: e.javaClass.simpleName)
            }
            ui.post {
                when (result) {
                    is AuthResult.Ok -> {
                        authGranted = true
                        authStatusView.text = getString(R.string.auth_status_ok)
                        toast(getString(R.string.toast_auth_ok))
                    }
                    is AuthResult.Fail -> {
                        authGranted = false
                        authStatusView.text = getString(R.string.auth_status_fail)
                        toast(result.message)
                    }
                }
            }
        }
    }

    private sealed class AuthResult {
        data object Ok : AuthResult()
        data class Fail(val message: String) : AuthResult()
    }
}
