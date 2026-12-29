package com.reelgrab

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

/** Opt-in anonymous usage counter: random ID, version numbers, and open count. No time tracking. */
object Analytics {
    private const val PING_URL = "https://reelgrab-stats-1085889370158.asia-east1.run.app"

    fun attach(a: Activity, parent: ViewGroup) {
        if (!PING_URL.startsWith("https://")) return
        val prefs = a.getSharedPreferences("analytics", Context.MODE_PRIVATE)
        val toggle = TextView(a).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            setTextColor(Palette.ON_SURFACE_VARIANT)
            text = "Anonymous usage count: ${if (prefs.getBoolean("on", false)) "On" else "Off"}"
        }
        fun set(on: Boolean) {
            prefs.edit().putBoolean("on", on).apply()
            toggle.text = "Anonymous usage count: ${if (on) "On" else "Off"}"
            if (on) ping(a.applicationContext)
        }
        toggle.setOnClickListener { set(!prefs.getBoolean("on", false)) }
        parent.addView(toggle)
        if (prefs.contains("on")) {
            if (prefs.getBoolean("on", false)) ping(a.applicationContext)
        } else AlertDialog.Builder(a)
            .setTitle("Count me as a user?")
            .setMessage("When you open ReelGrab, it would send a random ID, app version, Android version, and an open count. No time tracking, links, or usernames.")
            .setPositiveButton("Allow") { _, _ -> set(true) }
            .setNegativeButton("No thanks") { _, _ -> set(false) }
            .show()
    }

    private fun ping(c: Context) {
        val prefs = c.getSharedPreferences("analytics", Context.MODE_PRIVATE)
        val id = prefs.getString("id", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
        val version = try {
            c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "3.5"
        } catch (_: Exception) {
            "3.5"
        }
        val body = JSONObject().put("id", id).put("v", version).put("sdk", Build.VERSION.SDK_INT).toString()
        thread {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(PING_URL).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
    }
}
