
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

class MainActivity : AppCompatActivity() {

    companion object {
        val SITE_URL: String = BuildConfig.SITE_URL
        const val VERSION = "1.0.1"
        const val EXTRA_OPEN_URL = "open_url"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: android.webkit.PermissionRequest? = null

    // 原生沉浸式全屏
    private fun enterFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterFullscreen()
    }

    override fun onResume() {
        super.onResume()
        enterFullscreen()
    }

    private fun isTrustedUrl(uri: Uri): Boolean {
        val site = Uri.parse(SITE_URL)

        fun port(value: Uri): Int {
            return if (value.port != -1) value.port
            else if (value.scheme == "https") 443
            else 80
        }

        return uri.scheme == "https" &&
            uri.host.equals(site.host, ignoreCase = true) &&
            port(uri) == port(site)
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
            ?: return@registerForActivityResult

        filePathCallback = null

        callback.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(
                result.resultCode,
                result.data
            )
        )
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) PushService.start(this)
    }

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val request = pendingWebPermissionRequest
            ?: return@registerForActivityResult

        pendingWebPermissionRequest = null

        val granted = request.resources.filter { resource ->
            val permissions = webResourcePermissions(resource)

            permissions.isNotEmpty() &&
                permissions.all {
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

        enterFullscreen()

        volumeControlStream = AudioManager.STREAM_MUSIC

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true

            mediaPlaybackRequiresUserGesture = false

            allowFileAccess = false
            allowContentAccess = true

            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false

            mixedContentMode =
                android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW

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
                val scheme = url.scheme ?: return true

                // 可信站点始终在 APK 内打开
                if (isTrustedUrl(url)) return false

                // 禁止子框架主动唤起外部应用
                if (!request.isForMainFrame) return true

                // 仅允许用户主动点击外链
                if (
                    request.hasGesture() &&
                    scheme in listOf(
                        "http",
                        "https",
                        "mailto",
                        "tel",
                        "shortcuts"
                    )
                ) {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, url)
                        )
                    }
                }

                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {

            override fun onPermissionRequest(
                request: android.webkit.PermissionRequest
            ) {
                if (!isTrustedUrl(request.origin)) {
                    request.deny()
                    return
                }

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

            override fun onPermissionRequestCanceled(
                request: android.webkit.PermissionRequest
            ) {
                if (pendingWebPermissionRequest == request) {
                    pendingWebPermissionRequest = null
                }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {

                filePathCallback?.onReceiveValue(null)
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
                            "暂不支持此类网页文件导出",
                            Toast.LENGTH_SHORT
                        ).show()

                        return@DownloadListener
                    }

                    val uri = Uri.parse(url)

                    if (!isTrustedUrl(uri)) {
                        Toast.makeText(
                            this,
                            "已阻止非本站下载",
                            Toast.LENGTH_SHORT
                        ).show()

                        return@DownloadListener
                    }

                    val request = DownloadManager.Request(uri).apply {

                        addRequestHeader(
                            "User-Agent", userAgent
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
                        "已开始下载到下载目录",
                        Toast.LENGTH_SHORT
                    ).show()

                }.onFailure {
                    Toast.makeText(
                        this,
                        "下载失败",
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

        // 启动时直接加载站点
        webView.loadUrl(
            consumeOpenUrl(intent) ?: SITE_URL
        )

        ensurePushService()
        enterFullscreen()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val target = consumeOpenUrl(intent) ?: return

        webView.loadUrl(target)
        enterFullscreen()
    }

    private fun consumeOpenUrl(intent: Intent?): String? {
        val target = intent?.getStringExtra(EXTRA_OPEN_URL)
            ?: return null

        intent.removeExtra(EXTRA_OPEN_URL)

        return target.takeIf {
            isTrustedUrl(Uri.parse(it))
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
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null

        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = null

        CookieManager.getInstance().flush()

        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("AndroidShell")
            webView.stopLoading()
            webView.destroy()
        }

        super.onDestroy()
    }

    inner class ShellBridge {

        @JavascriptInterface
        fun getVersion(): String = VERSION

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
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
        }

        @JavascriptInterface
        @SuppressLint("BatteryLife")
        fun requestIgnoreBatteryOptimization() {
            runOnUiThread {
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
}
