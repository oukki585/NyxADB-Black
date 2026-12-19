package oukki.nyx.adb

import android.content.Context

/** Заглушка настроек (на будущее). */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("nyx", Context.MODE_PRIVATE)
}
