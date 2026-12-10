package com.mkvbase

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.runBlocking

object MkvbaseSettings {

    private const val PREFS = "mkvbase_settings"
    private const val COOKIES = "cookies"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedCookies: String? = null

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        appContext = context.applicationContext
        load()
    }

    fun cookies(): String {
        if (!loaded) load()
        return cachedCookies.orEmpty()
    }

    fun save(context: Context, raw: String) {
        val value = raw.trim()
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(COOKIES, value).apply()
        }
        cachedCookies = value
        loaded = true
        appContext = context.applicationContext
    }

    fun clear(context: Context) {
        save(context, "")
    }

    fun saveCookiesFromResponse(cookies: Map<String, String>) {
        val ctx = appContext ?: return
        val merged = LinkedHashMap(parseCookieHeader(cookies()))
        for ((k, v) in cookies) {
            if (k.isBlank() || v.isBlank()) continue
            merged[k] = v
        }
        if (merged.isEmpty()) return
        val value = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        save(ctx, value)
    }

    private fun load() {
        val ctx = appContext ?: return
        cachedCookies = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(COOKIES, "").orEmpty()
        }.getOrDefault("")
        loaded = true
    }

    fun openSettings(context: Context) {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val note = TextView(context).apply {
            text = "Paste browser cookies for this source (for example cf_clearance=...). Saved cookies are reused for requests."
        }
        val input = EditText(context).apply {
            setText(cookies())
            hint = "cf_clearance=..."
            minLines = 3
            maxLines = 6
        }
        layout.addView(note)
        layout.addView(input)

        val dialog = AlertDialog.Builder(context)
            .setTitle("Mkvbase settings")
            .setView(layout)
            .setPositiveButton("Save", null)
            .setNeutralButton("Verify", null)
            .setNegativeButton("Clear", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                save(context, input.text?.toString().orEmpty())
                Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val value = input.text?.toString().orEmpty()
                save(context, value)
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = false
                Thread {
                    val result = runCatching {
                        val client = VaultClient(MkvbaseProvider.SEED)
                        val links = runBlocking { client.recentLinks() }
                        "Connection ok (${links.size} items)"
                    }.getOrElse { "Connection failed" }
                    runCatching {
                        dialog.window?.decorView?.post {
                            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = true
                            Toast.makeText(context, result, Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                clear(context)
                input.setText("")
                Toast.makeText(context, "Cleared", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }
}
