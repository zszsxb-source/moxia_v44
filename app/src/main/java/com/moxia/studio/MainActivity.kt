package com.moxia.studio

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.*
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressTime = 0L
    private var safeTopPx = 0
    private var safeBottomPx = 0
    private var kbHeightPx = 0
    private var pendingSaveContent: String = ""

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data!!
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } ?: data.data?.let { uris.add(it) }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val saveDocLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(pendingSaveContent.toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "文件已保存成功", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
        pendingSaveContent = ""
    }

    private fun enableHighRefreshRate() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val modes = display?.supportedModes ?: return
                val bestMode = modes.maxByOrNull { it.refreshRate } ?: return
                val lp = window.attributes
                lp.preferredDisplayModeId = bestMode.modeId
                lp.preferredRefreshRate = bestMode.refreshRate
                window.attributes = lp
            }
        } catch (_: Exception) {}
    }

    private fun injectSafeAreaInsets() {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val topDp = (safeTopPx / density).toInt()
        val bottomDp = (safeBottomPx / density).toInt()
        val kbDp = (kbHeightPx / density).toInt()
        val isKbOpen = kbDp > 60
        webView.evaluateJavascript(
            "document.documentElement.style.setProperty('--safe-top','${topDp}px');" +
            "document.documentElement.style.setProperty('--safe-bottom','${bottomDp}px');" +
            "document.documentElement.style.setProperty('--kb-height','${kbDp}px');" +
            "document.body.classList.toggle('kb-open', $isKbOpen);" +
            "window.dispatchEvent(new CustomEvent('moxia-ime',{detail:{height:${kbDp},open:$isKbOpen}}));",
            null
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Linear smooth open transition
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.app_open_enter, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.app_open_enter, 0)
        }

        enableHighRefreshRate()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#F3F5FA"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            safeTopPx = sysBars.top
            safeBottomPx = sysBars.bottom
            kbHeightPx = if (ime.bottom > sysBars.bottom) ime.bottom else 0
            injectSafeAreaInsets()
            insets
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportZoom(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(MoxiaJsBridge(), "MoxiaAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val path = request.url.path ?: ""
                if (path.startsWith("/pdf_page/")) {
                    val parts = path.removePrefix("/pdf_page/").split("/")
                    if (parts.size >= 2) {
                        val bookId = parts[0].replace(Regex("[^a-zA-Z0-9_-]"), "")
                        val pageIdx = parts[1].toIntOrNull() ?: 0
                        val zoom = (request.url.getQueryParameter("zoom")?.toFloatOrNull() ?: 1.6f).coerceIn(0.8f, 3.0f)
                        val pngBytes = renderPdfPageToPng(bookId, pageIdx, zoom)
                        if (pngBytes != null) {
                            return WebResourceResponse("image/png", null, ByteArrayInputStream(pngBytes))
                        }
                    }
                }
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectSafeAreaInsets()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "选择文件"))
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(typeof window.handleAndroidBack === 'function') ? window.handleAndroidBack() : 'exit'"
                ) { res ->
                    if (res?.contains("exit") == true) {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000) {
                            finishWithSmoothAnim()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(this@MainActivity, "再滑一次退出墨匣", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    private fun finishWithSmoothAnim() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, R.anim.app_close_exit)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, R.anim.app_close_exit)
        }
    }

    private fun resolveTargetPackage(target: String): String? {
        return when (target.lowercase()) {
            "wechat" -> "com.tencent.mm"
            "qq" -> "com.tencent.mobileqq"
            "baidu" -> "com.baidu.netdisk"
            "aliyun" -> "com.alicloud.databox"
            "quark" -> "com.quark.browser"
            else -> null
        }
    }

    private val pdfLock = Any()

    private fun renderPdfPageToPng(bookId: String, pageIdx: Int, zoom: Float): ByteArray? {
        synchronized(pdfLock) {
            return try {
                val pdfFile = File(File(filesDir, "pdfs"), "$bookId.pdf")
                if (!pdfFile.exists()) return null
                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        if (renderer.pageCount <= 0) return null
                        val safeIdx = pageIdx.coerceIn(0, renderer.pageCount - 1)
                        renderer.openPage(safeIdx).use { page ->
                            val w = (page.width * zoom).toInt().coerceIn(300, 2200)
                            val h = (page.height * zoom).toInt().coerceIn(300, 3200)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            val canvas = Canvas(bmp)
                            canvas.drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val baos = ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.PNG, 92, baos)
                            bmp.recycle()
                            baos.toByteArray()
                        }
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }

        private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), "_").trim()
        return if (cleaned.isEmpty()) "moxia_export.txt" else cleaned.take(80)
    }

    private fun triggerPulse(ms: Long, amp: Int) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null && vib.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createOneShot(ms, amp))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(ms)
                }
            }
        } catch (_: Exception) {}
    }

    inner class MoxiaJsBridge {
        @JavascriptInterface
        fun haptic() { hapticLight() }

        @JavascriptInterface
        fun hapticLight() {
            runOnUiThread {
                val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1)
                    HapticFeedbackConstants.TEXT_HANDLE_MOVE else HapticFeedbackConstants.KEYBOARD_TAP
                webView.performHapticFeedback(flag)
            }
        }

        @JavascriptInterface
        fun hapticMedium() {
            runOnUiThread {
                val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
                webView.performHapticFeedback(flag)
            }
        }

        @JavascriptInterface
        fun hapticHeavy() {
            runOnUiThread {
                webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                triggerPulse(22, 160)
            }
        }

        @JavascriptInterface
        fun hapticWarning() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    webView.performHapticFeedback(HapticFeedbackConstants.REJECT)
                }
                triggerPulse(36, 220)
            }
        }

        @JavascriptInterface
        fun setStatusBarDark(darkBg: Boolean) {
            runOnUiThread {
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkBg
                    isAppearanceLightNavigationBars = !darkBg
                }
            }
        }

        @JavascriptInterface
        fun savePdfBase64(bookId: String, b64Data: String): Int {
            return try {
                val cleanB64 = if (b64Data.contains(",")) b64Data.substringAfter(",") else b64Data
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                val dir = File(filesDir, "pdfs").apply { mkdirs() }
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val outFile = File(dir, "$safeId.pdf")
                outFile.writeBytes(bytes)
                ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { it.pageCount }
                }
            } catch (_: Exception) {
                0
            }
        }

                @JavascriptInterface
        fun shareText(title: String, text: String, targetApp: String): String {
            runOnUiThread {
                try {
                    val pkg = resolveTargetPackage(targetApp)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, text)
                        if (pkg != null) setPackage(pkg)
                    }
                    if (pkg != null && intent.resolveActivity(packageManager) != null) {
                        startActivity(intent)
                    } else {
                        if (pkg != null) {
                            Toast.makeText(this@MainActivity, "未检测到该应用，已打开系统分享面板", Toast.LENGTH_SHORT).show()
                        }
                        intent.setPackage(null)
                        startActivity(Intent.createChooser(intent, "分享到"))
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "分享失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }

        @JavascriptInterface
        fun shareFile(filename: String, content: String, mimeType: String, targetApp: String): String {
            runOnUiThread {
                try {
                    val dir = File(cacheDir, "shared_exports").apply { mkdirs() }
                    val safeName = sanitizeFileName(filename)
                    val outFile = File(dir, safeName)
                    outFile.writeText(content, Charsets.UTF_8)

                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${applicationContext.packageName}.fileprovider",
                        outFile
                    )
                    val pkg = resolveTargetPackage(targetApp)
                    val mime = if (mimeType.isBlank()) "text/plain" else mimeType
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, safeName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (pkg != null) setPackage(pkg)
                    }
                    if (pkg != null && intent.resolveActivity(packageManager) != null) {
                        startActivity(intent)
                    } else {
                        if (pkg != null) {
                            Toast.makeText(this@MainActivity, "未检测到该应用，已为你打开系统分享/网盘列表", Toast.LENGTH_SHORT).show()
                        }
                        intent.setPackage(null)
                        startActivity(Intent.createChooser(intent, "上传或分享文件"))
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "文件导出分享失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }

        @JavascriptInterface
        fun saveFileToDevice(filename: String, content: String, mimeType: String): String {
            runOnUiThread {
                try {
                    pendingSaveContent = content
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (mimeType.isBlank()) "text/plain" else mimeType
                        putExtra(Intent.EXTRA_TITLE, sanitizeFileName(filename))
                    }
                    saveDocLauncher.launch(intent)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "无法打开系统保存窗口: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }


        @JavascriptInterface
        fun saveVaultFile(subDir: String, filename: String, content: String): String {
            return try {
                val safeSub = subDir.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "notes" }
                val dir = File(File(filesDir, "MoxiaVault"), safeSub).apply { mkdirs() }
                val safeName = sanitizeFileName(filename)
                val outFile = File(dir, safeName)
                outFile.writeText(content, Charsets.UTF_8)
                JSONObject()
                    .put("ok", true)
                    .put("name", safeName)
                    .put("subDir", safeSub)
                    .put("size", outFile.length())
                    .put("lastModified", outFile.lastModified())
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "保存失败").toString()
            }
        }

        @JavascriptInterface
        fun listVaultFiles(subDir: String): String {
            return try {
                val root = File(filesDir, "MoxiaVault").apply { mkdirs() }
                val arr = org.json.JSONArray()
                val dirs = if (subDir.isBlank() || subDir == "all") {
                    listOf("notes", "exports", "backups", "memos").map { File(root, it) }
                } else {
                    listOf(File(root, subDir.replace(Regex("[^a-zA-Z0-9_-]"), "")))
                }
                for (d in dirs) {
                    if (!d.exists() || !d.isDirectory) continue
                    d.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                        if (f.isFile) {
                            arr.put(
                                JSONObject()
                                    .put("name", f.name)
                                    .put("subDir", d.name)
                                    .put("size", f.length())
                                    .put("lastModified", f.lastModified())
                            )
                        }
                    }
                }
                JSONObject().put("ok", true).put("files", arr).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "读取目录失败").toString()
            }
        }

        @JavascriptInterface
        fun readVaultFile(subDir: String, filename: String): String {
            return try {
                val safeSub = subDir.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "notes" }
                val f = File(File(File(filesDir, "MoxiaVault"), safeSub), sanitizeFileName(filename))
                if (!f.exists()) return JSONObject().put("error", "文件不存在").toString()
                JSONObject().put("ok", true).put("content", f.readText(Charsets.UTF_8)).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "读取失败").toString()
            }
        }

        @JavascriptInterface
        fun deleteVaultFile(subDir: String, filename: String): String {
            return try {
                val safeSub = subDir.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "notes" }
                val f = File(File(File(filesDir, "MoxiaVault"), safeSub), sanitizeFileName(filename))
                val deleted = if (f.exists()) f.delete() else false
                JSONObject().put("ok", deleted).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "删除失败").toString()
            }
        }

        @JavascriptInterface
        fun getVaultStats(): String {
            return try {
                val root = File(filesDir, "MoxiaVault").apply { mkdirs() }
                var count = 0
                var bytes = 0L
                root.walkTopDown().forEach {
                    if (it.isFile) { count++; bytes += it.length() }
                }
                val pdfDir = File(filesDir, "pdfs")
                var pdfBytes = 0L
                if (pdfDir.exists()) pdfDir.walkTopDown().forEach { if (it.isFile) pdfBytes += it.length() }
                JSONObject()
                    .put("ok", true)
                    .put("fileCount", count)
                    .put("vaultBytes", bytes)
                    .put("pdfBytes", pdfBytes)
                    .put("vaultPath", root.absolutePath)
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "统计失败").toString()
            }
        }


        @JavascriptInterface
        fun httpRequestBase64(urlStr: String, method: String, headersJson: String, bodyStr: String): String {
            return try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 25000
                    readTimeout = 90000
                    val hdrs = JSONObject(headersJson)
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        setRequestProperty(k, hdrs.optString(k))
                    }
                    if (method != "GET" && method != "DELETE" && bodyStr.isNotEmpty()) {
                        doOutput = true
                        OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(bodyStr) }
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val bytes = stream?.readBytes() ?: ByteArray(0)
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                JSONObject()
                    .put("status", code)
                    .put("contentType", conn.contentType ?: "audio/mpeg")
                    .put("base64", b64)
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "音频请求失败").toString()
            }
        }

        @JavascriptInterface
        fun httpRequest(urlStr: String, method: String, headersJson: String, bodyStr: String): String {
            return try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 25000
                    readTimeout = 90000
                    val hdrs = JSONObject(headersJson)
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        setRequestProperty(k, hdrs.optString(k))
                    }
                    if (method != "GET" && method != "DELETE" && bodyStr.isNotEmpty()) {
                        doOutput = true
                        OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(bodyStr) }
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val respBody = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
                JSONObject().put("status", code).put("body", respBody).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "网络请求失败").toString()
            }
        }
    }
}
