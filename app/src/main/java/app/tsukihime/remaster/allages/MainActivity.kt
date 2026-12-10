package app.tsukihime.remaster.allages

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var assetServer: SpaAssetServer
    private lateinit var saveBridge: SaveBridge

    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExportBytes: ByteArray? = null
    private var pendingExportName: String = "tsukihime_backup.thfull"

    private var pageLoadedOnce = false
    private var pendingExternalSaveUri: Uri? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // 1. Native <input type="file"> chooser for in-game "Import Data (.thfull / .thweb)"
    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback
        pendingFilePathCallback = null
        if (callback == null) return@registerForActivityResult

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data
        val uris = mutableListOf<Uri>()
        val clip = data?.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data?.data?.let { uris.add(it) }
        }

        callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
    }

    // 2. Native SAF file saver for in-game "Export Data (.thfull / .thweb)" & snapshot exports
    private val saveExportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val bytes = pendingExportBytes
        val name = pendingExportName
        pendingExportBytes = null

        if (bytes == null) return@registerForActivityResult

        val targetUri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (targetUri != null) {
            try {
                contentResolver.openOutputStream(targetUri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                }
                showToast("存档已导出保存：$name")
            } catch (e: Exception) {
                showToast("写入文件失败：${e.localizedMessage ?: "未知错误"}")
            }
        } else {
            showToast("已取消外部另存（应用内部 exports 目录已自动保留副本）")
        }
    }

    // 3. Quick save importer from Android Back-key menu
    private val quickImportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                importSaveFromUri(uri)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveFullscreen()

        assetServer = SpaAssetServer(this)
        saveBridge = SaveBridge(
            context = this,
            onRequestSaveExportFile = { fileName, bytes ->
                promptSaveExportedFile(fileName, bytes)
            },
            onToastMessage = { msg ->
                showToast(msg)
            }
        )

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(webView)
        setContentView(container)

        configureWebView()
        setupBackNavigation()

        handleIncomingIntent(intent)
        webView.loadUrl("${SpaAssetServer.BASE_ORIGIN}/")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun configureWebView() {
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // Essential so character voice lines & BGM play seamlessly without tap gating
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Lock text zoom to 100% so system font scaling never breaks visual novel textbox layout
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.addJavascriptInterface(saveBridge, SaveBridge.JS_BRIDGE_NAME)

        // Inject hook script before any page module script runs so window.launchQueue
        // and Blob download hooks are active at millisecond 0.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                SaveBridge.CLIENT_HOOK_SCRIPT,
                setOf(SpaAssetServer.BASE_ORIGIN)
            )
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null) return null
                return assetServer.handleRequest(request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(SaveBridge.CLIENT_HOOK_SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(SaveBridge.CLIENT_HOOK_SCRIPT, null)
                pageLoadedOnce = true

                pendingExternalSaveUri?.let { extUri ->
                    pendingExternalSaveUri = null
                    confirmAndImportExternalUri(extUri)
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                if (url.host.equals(SpaAssetServer.VIRTUAL_HOST, ignoreCase = true)) {
                    return false
                }
                // Open external reference links (e.g. GitHub credits) in external browser safely
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // Cancel any stale callback so WebView <input type="file"> never locks up
                pendingFilePathCallback?.onReceiveValue(null)
                pendingFilePathCallback = filePathCallback

                val allowMultiple =
                    fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                // IMPORTANT: Use "*/*" instead of ".thfull"/".thweb" MIME filter because Android's
                // DocumentUI disables unknown custom file extensions when MIME is restricted.
                val openIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    if (allowMultiple) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }

                return try {
                    webFileChooserLauncher.launch(openIntent)
                    true
                } catch (e: Exception) {
                    pendingFilePathCallback = null
                    showToast("无法打开系统文件选择器：${e.localizedMessage ?: ""}")
                    false
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    showQuickGameMenu()
                }
            }
        })
    }

    private fun showQuickGameMenu() {
        val hasAutoBackup = saveBridge.readLatestAutoBackup() != null
        val options = mutableListOf(
            "继续游戏",
            "导入外部存档 (.thfull / 全量快照)",
            "导出全量存档快照备份",
        )
        if (hasAutoBackup) {
            options.add("恢复最近一次自动备份")
        }
        options.add("保存并退出游戏")

        AlertDialog.Builder(this)
            .setTitle("月姬 · 重制版（存档与菜单）")
            .setItems(options.toTypedArray()) { dialog, which ->
                val choice = options[which]
                when (choice) {
                    "继续游戏" -> {
                        dialog.dismiss()
                        applyImmersiveFullscreen()
                    }
                    "导入外部存档 (.thfull / 全量快照)" -> {
                        launchQuickImportPicker()
                    }
                    "导出全量存档快照备份" -> {
                        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date())
                        val fileName = "${stamp}_tsukihime_fullbackup.json"
                        val escaped = JSONObject.quote(fileName)
                        webView.evaluateJavascript(
                            "window.__tsukiCollectLocalStorageSnapshot && window.__tsukiCollectLocalStorageSnapshot($escaped);",
                            null
                        )
                    }
                    "恢复最近一次自动备份" -> {
                        confirmRestoreLatestAutoBackup()
                    }
                    "保存并退出游戏" -> {
                        triggerSilentAutoBackup()
                        mainHandler.postDelayed({ finish() }, 180L)
                    }
                }
            }
            .setOnDismissListener {
                applyImmersiveFullscreen()
            }
            .show()
    }

    private fun launchQuickImportPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            quickImportLauncher.launch(intent)
        } catch (e: Exception) {
            showToast("无法打开文件选择器：${e.localizedMessage ?: ""}")
        }
    }

    private fun promptSaveExportedFile(fileName: String, bytes: ByteArray) {
        pendingExportBytes = bytes
        pendingExportName = fileName

        val createIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        try {
            saveExportLauncher.launch(createIntent)
        } catch (e: Exception) {
            pendingExportBytes = null
            showToast("存档已保存至应用专属 exports 目录：$fileName")
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return
            if (pageLoadedOnce) {
                confirmAndImportExternalUri(uri)
            } else {
                pendingExternalSaveUri = uri
            }
        }
    }

    private fun confirmAndImportExternalUri(uri: Uri) {
        val displayName = resolveDisplayName(uri) ?: "external_save.thfull"
        AlertDialog.Builder(this)
            .setTitle("发现外部存档文件")
            .setMessage("是否导入并继承存档文件「$displayName」？\n（提示：导入全量存档会覆盖当前进度）")
            .setPositiveButton("立即导入") { _, _ ->
                importSaveFromUri(uri)
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener { applyImmersiveFullscreen() }
            .show()
    }

    private fun importSaveFromUri(uri: Uri) {
        try {
            val displayName = resolveDisplayName(uri) ?: "imported_save.thfull"
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) {
                showToast("所选存档文件为空或无法读取")
                return
            }
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val jsName = JSONObject.quote(displayName)
            val jsB64 = JSONObject.quote(b64)
            webView.evaluateJavascript(
                "window.__tsukiHandleExternalSaveBase64 && window.__tsukiHandleExternalSaveBase64($jsName, $jsB64);",
                null
            )
        } catch (e: Exception) {
            showToast("读取存档失败：${e.localizedMessage ?: "权限或格式错误"}")
        }
    }

    private fun confirmRestoreLatestAutoBackup() {
        val backupJson = saveBridge.readLatestAutoBackup()
        if (backupJson == null) {
            showToast("未找到可用的自动备份")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("恢复自动备份")
            .setMessage("确定要从最近一次自动落盘备份恢复存档与设置吗？")
            .setPositiveButton("确定恢复") { _, _ ->
                val b64 = Base64.encodeToString(backupJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                val jsB64 = JSONObject.quote(b64)
                webView.evaluateJavascript(
                    "window.__tsukiHandleExternalSaveBase64 && window.__tsukiHandleExternalSaveBase64('autobackup.json', $jsB64);",
                    null
                )
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener { applyImmersiveFullscreen() }
            .show()
    }

    private fun triggerSilentAutoBackup() {
        if (!pageLoadedOnce) return
        webView.evaluateJavascript(
            "window.__tsukiCollectLocalStorageSnapshot && window.__tsukiCollectLocalStorageSnapshot(null);",
            null
        )
    }

    private fun resolveDisplayName(uri: Uri): String? {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) {
                                val name = cursor.getString(idx)
                                if (!name.isNullOrBlank()) return name
                            }
                        }
                    }
            } catch (_: Exception) {
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    override fun onPause() {
        triggerSilentAutoBackup()
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        applyImmersiveFullscreen()
    }

    override fun onDestroy() {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
