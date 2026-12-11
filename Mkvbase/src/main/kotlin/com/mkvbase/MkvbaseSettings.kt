package com.mkvbase

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Message
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking

object MkvbaseSettings {

    private const val PREFS = "mkvbase_settings"
    private const val COOKIES = "cookies"
    private const val USER_AGENT = "user_agent"

    private val STALE_CHALLENGE_COOKIES = setOf("cf_clearance", "__cf_bm", "__cfruid", "_cfuvid")

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedCookies: String? = null

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedUserAgent: String? = null

    @Volatile
    private var uaLoaded = false

    fun init(context: Context) {
        appContext = context.applicationContext
        load()
        loadUserAgent()
    }

    fun cookies(): String {
        if (!loaded) load()
        return cachedCookies.orEmpty()
    }

    fun userAgent(): String {
        if (!uaLoaded) loadUserAgent()
        return cachedUserAgent.orEmpty()
    }

    fun saveUserAgent(raw: String) {
        val value = raw.trim()
        runCatching {
            appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                ?.edit()?.putString(USER_AGENT, value)?.apply()
        }
        cachedUserAgent = value
        uaLoaded = true
    }

    private fun loadUserAgent() {
        val ctx = appContext ?: return
        cachedUserAgent = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(USER_AGENT, "").orEmpty()
        }.getOrDefault("")
        uaLoaded = true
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
        saveUserAgent("")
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
        fun dp(v: Number): Int = (v.toFloat() * context.resources.displayMetrics.density).roundToInt()

        val SURFACE = Color.parseColor("#0F0F0F")
        val SURFACE_LOW = Color.parseColor("#1F1F1F")
        val BORDER = Color.parseColor("#3F3F3F")
        val TEXT = Color.parseColor("#F1F1F1")
        val TEXT_DIM = Color.parseColor("#AAAAAA")
        val TEXT_MUTED = Color.parseColor("#909090")
        val TEXT_FAINT = Color.parseColor("#717171")
        val CONTROL = Color.parseColor("#E4E4E4")
        val ON_CONTROL = Color.parseColor("#0F0F0F")
        val HAIRLINE = Color.argb(28, 255, 255, 255)

        fun withAlpha(color: Int, alpha: Int): Int =
            Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

        fun rounded(
            color: Int,
            radius: Number,
            stroke: Number = 0,
            strokeColor: Int = HAIRLINE,
        ): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke.toFloat() > 0f) setStroke(dp(stroke), strokeColor)
        }

        fun circle(color: Int, stroke: Number = 0, strokeColor: Int = HAIRLINE): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                if (stroke.toFloat() > 0f) setStroke(dp(stroke), strokeColor)
            }

        fun ripple(content: Drawable, color: Int = Color.argb(30, 255, 255, 255)): RippleDrawable =
            RippleDrawable(ColorStateList.valueOf(color), content, null)

        fun label(
            value: String,
            size: Float,
            color: Int,
            medium: Boolean = false,
            spacing: Float = 0f,
        ): TextView = TextView(context).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
            if (medium) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            if (spacing > 0f) letterSpacing = spacing
            includeFontPadding = false
        }

        fun pill(value: String, filled: Boolean = false): TextView =
            label(value, 12f, if (filled) ON_CONTROL else TEXT_DIM, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), 0, dp(16), 0)
                background = ripple(
                    StateListDrawable().apply {
                        if (filled) {
                            addState(intArrayOf(android.R.attr.state_focused), rounded(CONTROL, 999, 2, ON_CONTROL))
                            addState(intArrayOf(), rounded(CONTROL, 999))
                        } else {
                            addState(intArrayOf(android.R.attr.state_focused), rounded(Color.TRANSPARENT, 999, 2, CONTROL))
                            addState(intArrayOf(), rounded(Color.TRANSPARENT, 999, 1, BORDER))
                        }
                    },
                )
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48),
                )
            }

        fun dividerRow(): View = View(context).apply {
            background = ColorDrawable(Color.argb(16, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
            )
        }

        val pages = FrameLayout(context).apply {
            setBackgroundColor(SURFACE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val page = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        pages.addView(page)

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(16), dp(14))
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            label("Mkvbase settings", 22f, TEXT, medium = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val closeBtn = pill("Close")
        titleRow.addView(closeBtn)
        header.addView(titleRow)
        header.addView(
            label("Open the site below, complete any check, then tap Verify & Save.", 13f, TEXT_DIM)
                .apply { setPadding(0, dp(6), 0, 0) },
        )
        page.addView(header)
        page.addView(dividerRow())

        val toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val backBtn = pill("Back")
        backBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(48),
        ).apply { rightMargin = dp(8) }
        val reloadBtn = pill("Reload")
        toolbar.addView(backBtn)
        toolbar.addView(reloadBtn)
        toolbar.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val savedNow = cookies().isNotBlank()
        val pillDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply { rightMargin = dp(6) }
        }
        val pillText = label(if (savedNow) "Saved" else "Not set", 11f, TEXT_MUTED, medium = true)
        val statePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(6), dp(11), dp(6))
            addView(pillDot)
            addView(pillText)
        }
        toolbar.addView(statePill)
        page.addView(toolbar)

        fun paintState(on: Boolean) {
            pillText.text = if (on) "Saved" else "Not set"
            pillText.setTextColor(if (on) CONTROL else TEXT_MUTED)
            statePill.background = if (on) {
                rounded(withAlpha(CONTROL, 26), 999)
            } else {
                rounded(Color.argb(14, 255, 255, 255), 999)
            }
            pillDot.background = if (on) circle(CONTROL) else circle(Color.TRANSPARENT, 1, TEXT_FAINT)
        }
        paintState(savedNow)

        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.INVISIBLE
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3),
            )
        }
        page.addView(progress)

        var closing = false
        var verifying = false
        var loadRetried = false

        val statusText = label(
            if (savedNow) {
                "Saved cookies present - complete any check below, then tap Verify & Save to refresh them."
            } else {
                "No saved cookies yet - complete any check below, then tap Verify & Save."
            },
            12f, TEXT_DIM,
        ).apply {
            setPadding(dp(20), dp(10), dp(20), 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

        val webView = WebView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.allowContentAccess = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // Keep the WebView's own user agent; overriding it makes the page's browser check fail.
        }

        val webContainer = FrameLayout(context).apply {
            setPadding(dp(12), dp(8), dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            addView(webView)
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookieManager.setAcceptThirdPartyCookies(webView, true)
        }
        // Old challenge cookies stall a fresh check; seed only the session cookies.
        for ((name, value) in parseCookieHeader(cookies())) {
            if (value.isBlank()) continue
            if (name.startsWith("cf_chl_") || name in STALE_CHALLENGE_COOKIES) continue
            cookieManager.setCookie(MkvbaseProvider.SEED, "$name=$value")
        }
        cookieManager.flush()

        val loadHeaders = mapOf("Accept-Language" to "en-US,en;q=0.9")

        fun loadSite() {
            webView.loadUrl(MkvbaseProvider.SEED, loadHeaders)
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress >= 100) {
                    progress.visibility = View.INVISIBLE
                    if (!verifying && !closing) {
                        statusText.text = "Page loaded - complete any check, then tap Verify & Save."
                    }
                }
            }

            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                Log.d("Vault", "settings: console ${message?.message()} @${message?.lineNumber()}")
                return true
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(context).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(Color.WHITE)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    view?.settings?.userAgentString?.let { settings.userAgentString = it }
                    cookieManager.setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean = false
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onCloseWindow(window: WebView?) {
                            if (window != null) {
                                runCatching { webContainer.removeView(window) }
                                runCatching { window.destroy() }
                            }
                        }
                    }
                }
                webContainer.addView(popup)
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
                if (!verifying && !closing) {
                    val shown = url?.takeIf { it.isNotBlank() }
                    statusText.text = if (shown != null) {
                        "Loading: " + if (shown.length > 56) shown.take(56) + "…" else shown
                    } else {
                        "Loading site..."
                    }
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                progress.visibility = View.INVISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loadRetried = false
                progress.visibility = View.INVISIBLE
                if (!verifying && !closing) {
                    statusText.text = "Page loaded - complete any check, then tap Verify & Save."
                }
            }

            // Let the WebView navigate so form posts and redirects keep their method and body.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame != true) return
                Log.w("Vault", "settings: page load error ${error?.errorCode}")
                if (!loadRetried && !closing) {
                    loadRetried = true
                    loadSite()
                    return
                }
                progress.visibility = View.INVISIBLE
                if (!verifying && !closing) {
                    statusText.text = "Page failed to load - tap Reload to try again."
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                if (request?.isForMainFrame != true) return
                Log.w("Vault", "settings: page http error ${errorResponse?.statusCode}")
            }
        }

        page.addView(webContainer)
        page.addView(statusText)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(32))
        }
        val clearBtn = pill("Clear")
        clearBtn.layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(10) }
        val verifyBtn = pill("Verify & Save", true)
        verifyBtn.layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        buttonRow.addView(clearBtn)
        buttonRow.addView(verifyBtn)
        page.addView(buttonRow)

        val sheet = FrameLayout(context).apply {
            background = ColorDrawable(SURFACE)
            addView(
                pages,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }

        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(
            sheet,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        fun dismissSheet() {
            if (closing) return
            closing = true
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            runCatching {
                for (i in webContainer.childCount - 1 downTo 0) {
                    val child = webContainer.getChildAt(i)
                    webContainer.removeViewAt(i)
                    (child as? WebView)?.let {
                        it.stopLoading()
                        it.destroy()
                    }
                }
            }
        }

        fun verifyNow() {
            if (verifying) return
            cookieManager.flush()
            val captured = (cookieManager.getCookie(MkvbaseProvider.SEED) ?: "").trim()
            if (captured.isBlank()) {
                statusText.text = "No cookies yet - complete any check on the page, then try again."
                return
            }
            val solvedUa = webView.settings.userAgentString.orEmpty()
            verifying = true
            verifyBtn.isEnabled = false
            verifyBtn.text = "Verifying..."
            statusText.text = "Cookies captured - verifying connection..."
            Thread {
                val result = runCatching {
                    save(context, captured)
                    saveUserAgent(solvedUa)
                    val links = runBlocking { VaultClient(MkvbaseProvider.SEED).recentLinks() }
                    if (links.isNotEmpty()) {
                        "Verified - saved cookies work (${links.size} items)."
                    } else {
                        "Saved, but verify got no items - complete any check again and retry."
                    }
                }.getOrElse { "Verify failed - could not reach the site." }
                statusText.post {
                    if (!closing) {
                        statusText.text = result
                        verifyBtn.isEnabled = true
                        verifyBtn.text = "Verify & Save"
                        paintState(cookies().isNotBlank())
                    }
                    verifying = false
                }
            }.start()
        }

        closeBtn.setOnClickListener { dismissSheet() }
        backBtn.setOnClickListener { if (webView.canGoBack()) webView.goBack() }
        reloadBtn.setOnClickListener { loadSite() }
        verifyBtn.setOnClickListener { verifyNow() }
        clearBtn.setOnClickListener {
            clear(context)
            runCatching {
                cookieManager.removeAllCookies(null)
                cookieManager.flush()
                WebStorage.getInstance().deleteAllData()
            }
            paintState(false)
            statusText.text = "Cleared. Reloading the site..."
            loadSite()
        }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(SURFACE))
            clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            setDimAmount(0f)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        dialog.show()

        webView.post {
            webView.resumeTimers()
            webView.onResume()
            webView.requestFocus()
            loadSite()
        }
    }
}
