package com.github.kr328.clash

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {

    private var proxyWebView: WebView? = null
    private var lastTotalTraffic: Long = 0L

    override suspend fun main() {
        val design = MainDesign(this)
        setContentDesign(design)
        attach505WebView()

        design.fetch()
        syncWebViewState()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart,
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> {
                            design.fetch()
                            syncWebViewState()
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning) stopClashService() else design.startClash()
                        }
                        MainDesign.Request.OpenProxy -> startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles -> startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders -> startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs -> {
                            if (LogcatService.running) startActivity(LogcatActivity::class.intent)
                            else startActivity(LogsActivity::class.intent)
                        }
                        MainDesign.Request.OpenSettings -> startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.OpenHelp -> startActivity(HelpActivity::class.intent)
                        MainDesign.Request.OpenAbout -> design.showAbout(queryAppVersionName())
                    }
                }
                if (clashRunning) {
                    ticker.onReceive {
                        design.fetchTraffic()
                        val total = withClash { queryTrafficTotal() }
                        val delta = (total - lastTotalTraffic).coerceAtLeast(0L)
                        lastTotalTraffic = total
                        emitJs("window.__onNativeTraffic && window.__onNativeTraffic(${delta / 4}, ${(delta * 3) / 4});")
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun attach505WebView() {
        if (proxyWebView != null) return
        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    launch { syncWebViewState() }
                }
            }
            addJavascriptInterface(Proxy505Bridge(), "Proxy505Bridge")
            loadUrl("file:///android_asset/www/index.html")
        }

        ViewCompat.setOnApplyWindowInsetsListener(wv) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        val root = findViewById<ViewGroup>(android.R.id.content)
        root.addView(
            wv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        proxyWebView = wv

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val web = proxyWebView
                if (web == null) {
                    finish()
                    return
                }
                web.evaluateJavascript("window.__handleBackPress ? window.__handleBackPress() : false;") { handled ->
                    if (handled != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    private fun emitJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                proxyWebView?.evaluateJavascript(script, null)
            }
        }
    }

    private suspend fun syncWebViewState() {
        val state = withClash { queryTunnelState() }
        val activeName = withProfile { queryActive()?.name }
        val modeStr = state.mode.name
        val quotedName = if (activeName != null) JSONObject.quote(activeName) else "null"
        emitJs("window.__onNativeState && window.__onNativeState($clashRunning, ${JSONObject.quote(modeStr)}, $quotedName);")

        val profiles = withProfile { queryAll() }
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(JSONObject().apply {
                put("uuid", p.uuid.toString())
                put("name", p.name)
                put("url", p.source)
            })
        }
        emitJs("window.__onNativeProfiles && window.__onNativeProfiles($arr);")
    }

    inner class Proxy505Bridge {
        @JavascriptInterface
        fun setSystemTheme(isDark: Boolean) {
            runOnUiThread {
                val bg = Color.parseColor(if (isDark) "#0D1117" else "#F2F4F7")
                window.statusBarColor = bg
                window.navigationBarColor = bg
                proxyWebView?.setBackgroundColor(bg)
                WindowInsetsControllerCompat(window, proxyWebView ?: return@runOnUiThread).apply {
                    isAppearanceLightStatusBars = !isDark
                    isAppearanceLightNavigationBars = !isDark
                }
            }
        }

        @JavascriptInterface
        fun toggleClash() {
            launch {
                if (clashRunning) {
                    stopClashService()
                    emitJs("window.__onNativeState && window.__onNativeState(false, null, null);")
                } else {
                    val active = withProfile { queryActive() }
                    if (active == null || !active.imported) {
                        emitJs("window.__onNativeToast && window.__onNativeToast('请先添加并导入密钥');")
                        return@launch
                    }
                    val vpnRequest = startClashService()
                    if (vpnRequest != null) {
                        val result = startActivityForResult(
                            ActivityResultContracts.StartActivityForResult(),
                            vpnRequest
                        )
                        if (result.resultCode == RESULT_OK) startClashService()
                    }
                }
            }
        }

        @JavascriptInterface
        fun setMode(mode: String) {
            launch {
                val target = if (mode.equals("global", true)) TunnelState.Mode.Global else TunnelState.Mode.Rule
                withClash {
                    val ov = queryOverride(Clash.OverrideSlot.Session)
                    ov.mode = target
                    patchOverride(Clash.OverrideSlot.Session, ov)
                }
            }
        }

        @JavascriptInterface
        fun importKeyUrl(name: String, url: String) {
            runOnUiThread {
                val encodedUrl = URLEncoder.encode(url, "UTF-8")
                val encodedName = URLEncoder.encode(name, "UTF-8")
                val uri = Uri.parse("clashmeta://install-config?url=$encodedUrl&name=$encodedName")
                startActivity(Intent(Intent.ACTION_VIEW, uri).setClassName(this@MainActivity, ExternalControlActivity::class.java.name))
            }
        }

        @JavascriptInterface
        fun openNativeSettings() {
            runOnUiThread { startActivity(SettingsActivity::class.intent) }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)
        val state = withClash { queryTunnelState() }
        val providers = withClash { queryProviders() }
        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())
        withProfile { setProfileName(queryActive()?.name) }
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash { setForwarded(queryTrafficTotal()) }
    }

    private suspend fun MainDesign.startClash() {
        val active = withProfile { queryActive() }
        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) { startActivity(ProfilesActivity::class.intent) }
            }
            return
        }
        val vpnRequest = startClashService()
        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )
                if (result.resultCode == RESULT_OK) startClashService()
            }
        } catch (e: Exception) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName + "\n" + Bridge.nativeCoreVersion().replace("_", "-")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()) { }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        if (uiStore.hideAppIcon) return
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }
}
