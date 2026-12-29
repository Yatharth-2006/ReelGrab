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

/** Opt-in, once-a-day usage ping: a random ID and version numbers, nothing else. */
object Analytics {
    private const val PING_URL = "" // Paste your Cloud Run https URL here. Empty = feature off.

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
            .setMessage("Once a day ReelGrab would send a random ID, app version and Android version. No links or usernames.")
            .setPositiveButton("Allow") { _, _ -> set(true) }
            .setNegativeButton("No thanks") { _, _ -> set(false) }
            .show()
    }

    private fun ping(c: Context) {
        val prefs = c.getSharedPreferences("analytics", Context.MODE_PRIVATE)
        val today = System.currentTimeMillis() / 86_400_000L
        if (prefs.getLong("day", -1L) == today) return
        val id = prefs.getString("id", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
        val version = c.packageManager.getPackageInfo(c.packageName, 0).versionName
        val body = JSONObject().put("id", id).put("v", version).put("sdk", Build.VERSION.SDK_INT).toString()
        thread {
            try {
                val conn = URL(PING_URL).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
                if (conn.responseCode == 204) prefs.edit().putLong("day", today).apply()
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
