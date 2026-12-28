
package app.floatphone.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Float 小手机安卓壳：全屏 WebView 直接加载线上站点。
 * 网页每次部署即时生效，本壳只负责原生能力。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        val SITE_URL: String = BuildConfig.SITE_URL
        const val VERSION = "1.0.0"
        const val EXTRA_OPEN_URL = "open_url"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    // 沉浸式全屏及摄像头挖孔适配
    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val params = window.attributes
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = params
        }

        WindowCompat.getInsetsController(
            window,
            window.decorView
        ).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        if (hasFocus) {
            enableImmersiveMode()
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
            ?: return@registerForActivityResult

        filePathCallback = null

        val data = result.data?.data

        callback.onReceiveValue(
            if (data != null) arrayOf(data)
            else emptyArray()
        )
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) PushService.start(this)
    }

    private var pendingWebPermissionRequest:
        android.webkit.PermissionRequest? = null

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->

        val request = pendingWebPermissionRequest
            ?: return@registerForActivityResult

        pendingWebPermissionRequest = null

        val granted = request.resources.filter { resource ->
            webResourcePermissions(resource).all {
                ContextCompat.checkSelfPermission(
                    this, it
                ) == PackageManager.PERMISSION_GRANTED
            }
        }

        if (granted.isEmpty()) {
            request.deny()
        } else {
            request.grant(granted.toTypedArray())
        }
    }

    private fun webResourcePermissions(resource: String): List<String> =
        when (resource) {
            android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                listOf(Manifest.permission.RECORD_AUDIO)

            android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                listOf(Manifest.permission.CAMERA)

            else -> emptyList()
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 启用真正的沉浸式全屏
        enableImmersiveMode()

        // 音量键默认控制媒体音量
        volumeControlStream = AudioManager.STREAM_MUSIC

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            userAgentString = "$userAgentString FloatShell/$VERSION"
        }

        CookieManager.getInstance().setAcceptCookie(true)

        CookieManager.getInstance()
            .setAcceptThirdPartyCookies(webView, false)

        webView.addJavascriptInterface(
            ShellBridge(),
            "AndroidShell"
        )

        webView.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {

                val url = request.url
                val scheme = url.scheme ?: return false

                // 站内导航留在壳里，外链交给系统
                if (scheme == "http" || scheme == "https") {

                    if (url.host == Uri.parse(SITE_URL).host) {
                        return false
                    }

                    return runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, url)
                        )
                        true
                    }.getOrDefault(true)
                }

                return runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, url)
                    )
                    true
                }.getOrDefault(true)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {

            override fun onPermissionRequest(
                request: android.webkit.PermissionRequest
            ) {

                val supported = request.resources.filter {
                    webResourcePermissions(it).isNotEmpty()
                }

                if (supported.isEmpty()) {
                    request.deny()
                    return
                }

                val missing = supported
                    .flatMap { webResourcePermissions(it) }
                    .distinct()
                    .filter {
                        ContextCompat.checkSelfPermission(
                            this@MainActivity, it
                        ) != PackageManager.PERMISSION_GRANTED
                    }

                if (missing.isEmpty()) {
                    request.grant(supported.toTypedArray())
                    return
                }

                if (pendingWebPermissionRequest != null) {
                    request.deny()
                    return
                }

                pendingWebPermissionRequest = request

                webPermissionLauncher.launch(
                    missing.toTypedArray()
                )
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {

                filePathCallback?.onReceiveValue(emptyArray())
                filePathCallback = callback

                return runCatching {
                    fileChooserLauncher.launch(
                        params.createIntent()
                    )
                    true
                }.getOrElse {
                    filePathCallback = null
                    false
                }
            }
        }

        // 文件下载及备份导出
        webView.setDownloadListener(
            DownloadListener {
                url, userAgent, contentDisposition, mimeType, _ ->

                runCatching {

                    if (
                        url.startsWith("blob:") ||
                        url.startsWith("data:")
                    ) {
                        Toast.makeText(
                            this,
                            "正在导出…",
                            Toast.LENGTH_SHORT
                        ).show()

                        return@DownloadListener
                    }

                    val request = DownloadManager.Request(
                        Uri.parse(url)
                    ).apply {

                        addRequestHeader(
                            "User-Agent",
                            userAgent
                        )

                        addRequestHeader(
                            "Cookie",
                            CookieManager.getInstance()
                                .getCookie(url) ?: ""
                        )

                        setNotificationVisibility(
                            DownloadManager.Request
                                .VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )

                        setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            android.webkit.URLUtil.guessFileName(
                                url,
                                contentDisposition,
                                mimeType
                            )
                        )
                    }

                    (
                        getSystemService(Context.DOWNLOAD_SERVICE)
                            as DownloadManager
                    ).enqueue(request)

                    Toast.makeText(
                        this,
                        "已开始下载到「下载」目录",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {

                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        moveTaskToBack(true)
                    }
                }
            }
        )

        // 原作者网页加载逻辑
        webView.loadUrl(
            consumeOpenUrl(intent) ?: SITE_URL
        )

        ensurePushService()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val target = consumeOpenUrl(intent) ?: return

        webView.loadUrl(target)
    }

    private fun consumeOpenUrl(intent: Intent?): String? {

        val target = intent?.getStringExtra(EXTRA_OPEN_URL)
            ?: return null

        intent.removeExtra(EXTRA_OPEN_URL)

        return target.takeIf {
            it.startsWith(SITE_URL)
        }
    }

    private fun ensurePushService() {

        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else {
            PushService.start(this)
        }
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }

    // 暴露给网页的原生桥
    inner class ShellBridge {

        @JavascriptInterface
        fun getVersion(): String = VERSION

        @JavascriptInterface
        fun openAppSettings() {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    ).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                )
            }
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun requestIgnoreBatteryOptimization() {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    ).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                )
            }
        }
    }
}
