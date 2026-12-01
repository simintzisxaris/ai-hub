package io.github.simintzisxaris.aihub

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.Insets
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Defines per-service host trust boundaries:
 * - [allowedHosts]: HTTPS navigation, popups, and file downloads.
 * - [bridgeHosts]: Exact origins allowed to use AIHubBridge and request microphone access.
 * - [imageHosts]: Additional CDN hosts permitted for long-press image saving.
 */
data class AiService(
    val displayName: String,
    val url: String,
    val allowedHosts: List<String>,
    val bridgeHosts: List<String> = emptyList(),
    val imageHosts: List<String> = emptyList()
)

class MainActivity : AppCompatActivity() {
    private var lightStatusBar = false

    private val diagnosticFileName = "AIHub-errors.txt"

    private val diagnosticRelativePath =
        "${Environment.DIRECTORY_DOWNLOADS}/AI Hub/"

    private fun getDiagnosticEnvironmentInfo(): String {
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val appVersion = packageInfo.versionName ?: "Unknown"

        @Suppress("DEPRECATION")
        val appVersionCode = packageInfo.versionCode

        val androidVersion = Build.VERSION.RELEASE
        val androidApi = Build.VERSION.SDK_INT

        val webViewPackage = WebView.getCurrentWebViewPackage()
        val webViewName = webViewPackage?.packageName ?: "Unknown"
        val webViewVersion = webViewPackage?.versionName ?: "Unknown"

        return """
            ===== AI HUB DIAGNOSTICS =====

            Application:
            Version: $appVersion
            Version Code: $appVersionCode

            Android:
            Version: $androidVersion
            API Level: $androidApi

            WebView:
            Package: $webViewName
            Version: $webViewVersion

            =============================

        """.trimIndent()
    }

    private fun findDiagnosticLogUri(collection: Uri): Uri? =
        contentResolver.query(
            collection,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
            arrayOf(diagnosticFileName, diagnosticRelativePath),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                Uri.withAppendedPath(collection, cursor.getLong(0).toString())
            } else {
                null
            }
        }

    private fun saveDiagnosticLog(content: String) {
        val resolver = contentResolver
        val collection =
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val existingUri = findDiagnosticLogUri(collection)

        if (existingUri != null) {
            try {
                resolver.openOutputStream(existingUri, "wt")
                    ?.bufferedWriter(Charsets.UTF_8)
                    ?.use { it.write(content) }
                    ?: throw IllegalStateException("Cannot open diagnostic file")

                return
            } catch (_: Exception) {
                // Try creating a new diagnostic file.
            }
        }

        val newUri = resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, diagnosticFileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    diagnosticRelativePath
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ) ?: throw IllegalStateException("Cannot create diagnostic file")

        try {
            resolver.openOutputStream(newUri, "w")
                ?.bufferedWriter(Charsets.UTF_8)
                ?.use { it.write(content) }
                ?: throw IllegalStateException("Cannot open diagnostic file")

            val updatedRows = resolver.update(
                newUri,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                },
                null,
                null
            )

            if (updatedRows <= 0) {
                throw IllegalStateException("Cannot publish diagnostic file")
            }
        } catch (e: Exception) {
            runCatching { resolver.delete(newUri, null, null) }
            throw e
        }
    }

    // Records only app/OS/WebView versions, timestamp, and exception class name
    // to Download/AI Hub/AIHub-errors.txt (capped at 256 KiB). Never logs URLs, cookies, or user content.
    private fun logDiagnosticError(
        category: String,
        lineNumber: Int? = null
    ) {
        try {
            diagnosticExecutor.execute {
                var showToast = false
                var showSaveFailureToast = false

                synchronized(diagnosticLogLock) {
                    try {
                        val collection =
                            MediaStore.Downloads.getContentUri(
                                MediaStore.VOLUME_EXTERNAL_PRIMARY
                            )

                        val existingContent = contentResolver.query(
                            collection,
                            arrayOf(
                                MediaStore.Downloads._ID,
                                MediaStore.MediaColumns.SIZE
                            ),
                            "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
                            arrayOf(diagnosticFileName, diagnosticRelativePath),
                            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val fileSize =
                                    if (cursor.isNull(1)) -1L else cursor.getLong(1)

                                if (fileSize !in 0..MAX_DIAGNOSTIC_LOG_SIZE.toLong()) {
                                    null
                                } else {
                                    val uri = Uri.withAppendedPath(
                                        collection,
                                        cursor.getLong(0).toString()
                                    )

                                    contentResolver.openInputStream(uri)?.use { input ->
                                        val output = ByteArrayOutputStream()
                                        val buffer = ByteArray(8192)
                                        var totalBytesRead = 0

                                        while (true) {
                                            val remainingBytes =
                                                MAX_DIAGNOSTIC_LOG_SIZE - totalBytesRead

                                            val bytesToRead = minOf(
                                                buffer.size,
                                                remainingBytes + 1
                                            )

                                            val bytesRead =
                                                input.read(buffer, 0, bytesToRead)

                                            if (bytesRead == -1) break

                                            totalBytesRead += bytesRead

                                            if (totalBytesRead > MAX_DIAGNOSTIC_LOG_SIZE) {
                                                throw IllegalStateException(
                                                    "Diagnostic file exceeds maximum size"
                                                )
                                            }

                                            output.write(buffer, 0, bytesRead)
                                        }

                                        String(output.toByteArray(), Charsets.UTF_8)
                                    } ?: throw IllegalStateException(
                                        "Cannot read diagnostic file"
                                    )
                                }
                            } else {
                                null
                            }
                        }

                        val timestamp = SimpleDateFormat(
                            "yyyy-MM-dd HH:mm:ss",
                            Locale.US
                        ).format(Date())

                        val entry = buildString {
                            append("[$timestamp] [$category]")
                            if (lineNumber != null) {
                                append(" [Line: $lineNumber]")
                            }
                            append("\n")
                        }

                        val environmentInfo = getDiagnosticEnvironmentInfo()

                        var content = if (existingContent.isNullOrEmpty()) {
                            "$environmentInfo\n$entry"
                        } else {
                            "$existingContent$entry"
                        }

                        if (
                            content.toByteArray(Charsets.UTF_8).size >
                            MAX_DIAGNOSTIC_LOG_SIZE
                        ) {
                            content = "$environmentInfo\n$entry"
                        }

                        saveDiagnosticLog(content)

                        if (!diagnosticToastShown) {
                            diagnosticToastShown = true
                            showToast = true
                        }
                    } catch (_: Exception) {
                        if (!diagnosticSaveFailureToastShown) {
                            diagnosticSaveFailureToastShown = true
                            showSaveFailureToast = true
                        }
                    }
                }

                if (showToast || showSaveFailureToast) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread

                        if (showToast) {
                            Toast.makeText(
                                this,
                                "An error was recorded. The file is located in Download/AI Hub/$diagnosticFileName",
                                Toast.LENGTH_LONG
                            ).show()
                        }

                        if (showSaveFailureToast) {
                            Toast.makeText(
                                this,
                                "Unable to save the diagnostic file.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Executor has already terminated.
        }
    }

    private lateinit var webView: WebView
    private lateinit var serviceSpinner: Spinner
    private lateinit var allowlistWebViewClient: AllowlistWebViewClient
    private lateinit var backCallback: OnBackPressedCallback

    private var usesDocumentStartScript = false

    private var popupWebView: WebView? = null
    private var popupDialog: AlertDialog? = null

    // Bounded single-thread executors serialize MediaStore writes and prevent unbounded queueing.
    // bridgeGeneration + bridgeStateLock drop stale async messages after switching AI services;
    // bridgeStateLock is never held during MediaStore I/O.
    private val blobExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(8),
        { runnable ->
            Thread(runnable, "AIHub-BlobSave").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    private data class PendingBlobAbort(
        val id: String,
        val generation: Long
    )

    private val pendingBlobAbortIds =
        ConcurrentHashMap.newKeySet<PendingBlobAbort>()

    private val bridgeStateLock = Any()

    @Volatile
    private var bridgeGeneration = 0L

    private var activeBlobTransfer: BlobTransfer? = null

    private val imageExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(5),
        { runnable ->
            Thread(runnable, "AIHub-ImageSave").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    private val imageConnectionLock = Any()

    private var activeImageConnection: HttpURLConnection? = null

    private var imageDownloadsCancelled = false

    private val fileDownloadExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(3),
        { runnable ->
            Thread(runnable, "AIHub-FileDownload").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    private val fileDownloadLock = Any()
    private val downloadNameLock = Any()

    private var activeFileDownloadConnection: HttpURLConnection? = null

    private var fileDownloadsCancelled = false

    // Keep navigation/OAuth hosts separate from exact bridgeHosts to limit JS bridge exposure.
    private val aiServices = listOf(
        AiService(
            "DeepSeek",
            "https://chat.deepseek.com",
            listOf(
                "deepseek.com",
                "accounts.google.com",
                "appleid.apple.com"
            ),
            listOf("chat.deepseek.com")
        ),
        AiService(
            "ChatGPT",
            "https://chatgpt.com",
            listOf(
                "chatgpt.com",
                "openai.com",
                "oaistatic.com",
                "accounts.google.com",
                "appleid.apple.com"
            ),
            listOf("chatgpt.com")
        ),
        AiService(
            "Claude",
            "https://claude.ai",
            listOf(
                "claude.ai",
                "anthropic.com",
                "google.com",
                "appleid.apple.com"
            ),
            listOf("claude.ai")
        ),
        AiService(
            "Gemini",
            "https://gemini.google.com",
            listOf(
                "gemini.google.com",
                "google.com",
                "appleid.apple.com"
            ),
            listOf("gemini.google.com"),
            listOf("googleusercontent.com")
        )
    )

    private var currentServiceIndex = 0

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var fileChooserWebView: WebView? = null
    private var fileChooserInFlight = false

    private var pendingPermissionRequest: PermissionRequest? = null
    private var micPermissionInFlight = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback

        filePathCallback = null
        fileChooserWebView = null
        fileChooserInFlight = false

        // WebChromeClient.FileChooserParams.parseResult() only reads Intent.getData(),
        // so multi-file selections returned in ClipData must be extracted explicitly.
        val uris = runCatching {
            val data = result.data
            val clipData = data?.clipData

            if (result.resultCode == RESULT_OK && clipData != null) {
                val selected = mutableListOf<Uri>()
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { selected.add(it) }
                }
                if (selected.isNotEmpty()) {
                    selected.toTypedArray()
                } else {
                    WebChromeClient.FileChooserParams.parseResult(
                        result.resultCode,
                        data
                    )
                }
            } else {
                WebChromeClient.FileChooserParams.parseResult(
                    result.resultCode,
                    data
                )
            }
        }.getOrNull()

        callback?.let {
            runCatching {
                it.onReceiveValue(uris)
            }
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        micPermissionInFlight = false

        val pending = pendingPermissionRequest
        pendingPermissionRequest = null

        if (pending == null || isFinishing || isDestroyed) {
            return@registerForActivityResult
        }

        if (isGranted) {
            pending.grant(
                arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
            )
        } else {
            pending.deny()
            Toast.makeText(
                this,
                "Microphone permission is required.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    companion object {
        private var dataDirectorySuffixSet = false

        private const val PREFS_NAME = "ai_hub_prefs"
        private const val KEY_LAST_SERVICE = "last_service_index"
        private const val KEY_PENDING_BLOB_URI = "pending_blob_uri"
        private const val KEY_MIC_PERMISSION_IN_FLIGHT =
            "mic_permission_in_flight"
        private const val KEY_FILE_CHOOSER_IN_FLIGHT =
            "file_chooser_in_flight"

        private const val BRIDGE_OBJECT_NAME = "AIHubBridge"

        private const val BLOB_CHUNK_SIZE_BYTES = 512 * 1024
        private const val MAX_BLOB_CHUNK_BASE64_LENGTH =
            (BLOB_CHUNK_SIZE_BYTES + 2) / 3 * 4 + 4
        private const val MAX_BRIDGE_PAYLOAD_LENGTH =
            MAX_BLOB_CHUNK_BASE64_LENGTH + 4096
        private const val MAX_BLOB_SIZE_BYTES = 512L * 1024 * 1024
        private const val MAX_BLOB_ID_LENGTH = 64

        private const val MAX_IMAGE_SIZE_BYTES = 50L * 1024 * 1024
        private const val IMAGE_RELATIVE_PATH = "Download/AI Hub/"

        private const val DOWNLOAD_RELATIVE_PATH = "Download/"
        private const val FILE_DOWNLOAD_RELATIVE_PATH =
            DOWNLOAD_RELATIVE_PATH
        private const val FILE_DOWNLOAD_PENDING_PATH =
            "Download/.pending/"
        private const val MAX_FILE_DOWNLOAD_SIZE_BYTES =
            512L * 1024 * 1024
        private const val MAX_FILE_DOWNLOAD_REDIRECTS = 3
        private const val FILE_DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000
        private const val FILE_DOWNLOAD_READ_TIMEOUT_MS = 30_000

        private const val IMAGE_FILE_PREFIX = "AIHub-image-"
        private const val MAX_IMAGE_DATA_URL_LENGTH = 70_000_000
        private const val MAX_IMAGE_REDIRECTS = 3
        private const val IMAGE_CONNECT_TIMEOUT_MS = 15_000
        private const val IMAGE_READ_TIMEOUT_MS = 30_000

        private val BLOB_MIME_TYPE_REGEX = Regex(
            """^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$"""
        )

        private val diagnosticLogLock = Any()

        private val diagnosticExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AIHub-Diagnostics").apply {
                isDaemon = true
            }
        }

        private var diagnosticToastShown = false
        private const val MAX_DIAGNOSTIC_LOG_SIZE = 256 * 1024
        private var diagnosticSaveFailureToastShown = false

        // Process-wide coordination so recreated Activities wait for prior blob cleanup
        // and never delete in-flight HTTPS downloads belonging to an outgoing instance.
        private val blobCleanupTrackingLock = Any()
        private var pendingBlobCleanupLatch:
                java.util.concurrent.CountDownLatch? = null
        private val inProcessFileDownloadUris =
            ConcurrentHashMap.newKeySet<String>()

    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        micPermissionInFlight = savedInstanceState?.getBoolean(
            KEY_MIC_PERMISSION_IN_FLIGHT,
            false
        ) ?: false

        fileChooserInFlight = savedInstanceState?.getBoolean(
            KEY_FILE_CHOOSER_IN_FLIGHT,
            false
        ) ?: false

        // Run orphaned MediaStore recovery off the main thread; single-thread executors
        // guarantee recovery completes before any new download starts.
        runCatching {
            blobExecutor.execute {
                val prevLatch = synchronized(blobCleanupTrackingLock) {
                    pendingBlobCleanupLatch
                }
                runCatching {
                    prevLatch?.await(5, TimeUnit.SECONDS)
                }
                recoverPendingBlobTransfer()
            }
        }
        runCatching {
            imageExecutor.execute {
                recoverPendingImageDownloads()
            }
        }
        runCatching {
            fileDownloadExecutor.execute {
                recoverPendingFileDownloads()
            }
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)

        WindowCompat.setDecorFitsSystemWindows(window, false)

        val controller = WindowInsetsControllerCompat(
            window,
            window.decorView
        )

        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_DEFAULT

        controller.show(WindowInsetsCompat.Type.statusBars())

        // Must run once before any WebView creation or setWebContentsDebuggingEnabled(),
        // otherwise Chromium throws IllegalStateException.
        if (!dataDirectorySuffixSet) {
            WebView.setDataDirectorySuffix("isolated_browser")
            dataDirectorySuffixSet = true
        }

        // Enable WebView DevTools only in debuggable builds.
        WebView.setWebContentsDebuggingEnabled(
            (applicationInfo.flags and
                    android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        )


        setContentView(R.layout.activity_main)

        val btnStatusBar = findViewById<ImageButton>(R.id.btnStatusBar)

        val statusBarController =
            WindowInsetsControllerCompat(window, window.decorView)

        statusBarController.isAppearanceLightStatusBars = lightStatusBar

        btnStatusBar.setOnClickListener {
            lightStatusBar = !lightStatusBar

            statusBarController.isAppearanceLightStatusBars = lightStatusBar

            statusBarController.show(WindowInsetsCompat.Type.statusBars())
        }

        WindowInsetsControllerCompat(window, window.decorView).apply {
            show(WindowInsetsCompat.Type.statusBars())
            isAppearanceLightStatusBars = lightStatusBar
        }

        window.decorView.post {
            val controller = WindowInsetsControllerCompat(
                window,
                window.decorView
            )

            controller.show(WindowInsetsCompat.Type.statusBars())

        }

        webView = findViewById(R.id.webView)
        serviceSpinner = findViewById(R.id.serviceSpinner)

        configureWebView()
        setupBackNavigation()
        setupWebChromeClient()
        setupDownloadListener()
        setupWebMessageListener()
        setupDocumentStartScript()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedIndex = prefs.getInt(KEY_LAST_SERVICE, 0)

        currentServiceIndex = savedIndex.coerceIn(
            0,
            aiServices.size - 1
        )

        setupSpinner()
        setupClearDataButton()
        setupRefreshButton()
        setupImageLongPress()
        setupWindowInsets()

        if (savedInstanceState == null) {
            webView.loadUrl(aiServices[currentServiceIndex].url)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }


    private fun processPendingBlobAborts() {
        val pendingAborts = pendingBlobAbortIds.toList()

        pendingAborts.forEach { pending ->
            if (pendingBlobAbortIds.remove(pending)) {
                abortActiveBlobTransfer(
                    onlyIfId = pending.id,
                    onlyIfGeneration = pending.generation
                )
            }
        }
    }


    private fun requestPendingBlobAbortProcessing() {
        try {
            blobExecutor.execute {
                processPendingBlobAborts()
            }
        } catch (_: RejectedExecutionException) {
            // If the queue is full, an already queued task
            // will process the pending aborts.
        }
    }

    private fun setupDocumentStartScript() {
        if (usesDocumentStartScript) return

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return
        }

        val allowedOrigins = mutableSetOf<String>()

        aiServices.forEach { service ->
            service.bridgeHosts.forEach { host ->
                allowedOrigins.add("https://$host")
            }
        }

        try {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                getBridgeScript(),
                allowedOrigins
            )

            usesDocumentStartScript = true
        } catch (_: Exception) {
        }
    }

    private fun setupWindowInsets() {
        val rootLayout = findViewById<View>(R.id.rootLayout)

        val initialLeft = rootLayout.paddingLeft
        val initialTop = rootLayout.paddingTop
        val initialRight = rootLayout.paddingRight
        val initialBottom = rootLayout.paddingBottom

        // Include IME insets so the WebView resizes above the soft keyboard under edge-to-edge.
        val handledTypes = WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, windowInsets ->
            val insets = windowInsets.getInsets(handledTypes)

            view.updatePadding(
                left = initialLeft + insets.left,
                top = initialTop + insets.top,
                right = initialRight + insets.right,
                bottom = initialBottom + insets.bottom
            )

            WindowInsetsCompat.Builder(windowInsets)
                .setInsets(handledTypes, Insets.NONE)
                .build()
        }
        ViewCompat.requestApplyInsets(rootLayout)
    }

    private fun setupSpinner() {
        val modelNames = aiServices.map { it.displayName }

        val adapter = HeaderSpinnerAdapter(this, modelNames)

        serviceSpinner.adapter = adapter
        serviceSpinner.setSelection(currentServiceIndex, false)

        serviceSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (position != currentServiceIndex) {
                        switchToService(position)
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
    }

    private fun setupRefreshButton() {
        findViewById<ImageButton>(R.id.refreshButton).setOnClickListener {
            webView.reload()
        }
    }

    private fun setupImageLongPress() {
        webView.setOnLongClickListener {
            if (aiServices[currentServiceIndex].displayName != "Gemini") {
                return@setOnLongClickListener false
            }
            val result = webView.hitTestResult

            val isImage = result.type == WebView.HitTestResult.IMAGE_TYPE ||
                    result.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE

            val imageUrl = result.extra

            if (isImage && !imageUrl.isNullOrBlank()) {
                confirmSaveImage(imageUrl)
                true
            } else {
                false
            }
        }
    }

    private fun confirmSaveImage(url: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.save_image_title)
            .setMessage(R.string.save_image_message)
            .setPositiveButton(R.string.save_image_confirm) { _, _ ->
                saveImage(url)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveImage(url: String) {
        val service = aiServices[currentServiceIndex]

        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val baseName =
            "AIHub-image-${android.os.Process.myPid()}-$timestamp-${UUID.randomUUID()}"

        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                if (url.startsWith("blob:null/", ignoreCase = true)) {
                    showLongToast(
                        "The image was created in an isolated Gemini environment and cannot be accessed by the app. Try taking a screenshot or opening Gemini in an external browser."
                    )
                    return
                }

                webView.evaluateJavascript(
                    """
                    (typeof window.downloadBlob === 'function') &&
                        window.downloadBlob(
                            ${JSONObject.quote(url)},
                            ${JSONObject.quote(baseName)},
                            ''
                        );
                    """.trimIndent(),
                    null
                )
            }

            url.startsWith("data:image/", ignoreCase = true) -> {
                submitImageTask {
                    saveDataUrlImage(url, baseName)
                }
            }

            url.startsWith("https://", ignoreCase = true) -> {
                val allowedHosts = service.allowedHosts + service.imageHosts
                val userAgent = webView.settings.userAgentString

                submitImageTask {
                    saveHttpsImage(url, baseName, userAgent, allowedHosts)
                }
            }

            else -> showLongToast("Saving this image is not supported.")
        }
    }

    private fun saveHttpsImage(
        url: String,
        baseName: String,
        userAgent: String,
        allowedHosts: List<String>
    ) {
        val connection = openImageConnection(url, userAgent, allowedHosts)

        try {
            val mimeType = connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                .orEmpty()

            val extension = imageExtensionFor(mimeType)
                ?: throw BlobRejectedException("The file is not a supported image format.")

            if (connection.contentLengthLong > MAX_IMAGE_SIZE_BYTES) {
                throw BlobRejectedException("The image is too large to save.")
            }

            val fileName = "$baseName.$extension"

            connection.inputStream.use { input ->
                saveStreamToDownloads(fileName, mimeType, MAX_IMAGE_SIZE_BYTES, input)
            }

            showLongToast("Image saved: $fileName")
        } finally {
            connection.disconnect()
            clearImageConnection(connection)
        }
    }

    private fun saveDataUrlImage(url: String, baseName: String) {
        if (url.length > MAX_IMAGE_DATA_URL_LENGTH) {
            throw BlobRejectedException("The image is too large to save.")
        }

        val commaIndex = url.indexOf(',')

        if (commaIndex < 0) {
            throw BlobRejectedException("Invalid image data.")
        }

        val header = url.substring(0, commaIndex)

        if (!header.endsWith(";base64", ignoreCase = true)) {
            throw BlobRejectedException("Saving this image is not supported.")
        }

        val rawMime = header.substringBefore(';').trim()
        val mimeType = if (rawMime.startsWith("data:", ignoreCase = true)) {
            rawMime.substring(5).trim().lowercase()
        } else {
            rawMime.lowercase()
        }

        val extension = imageExtensionFor(mimeType)
            ?: throw BlobRejectedException(
                "The file is not a supported image format."
            )

        // Stream ASCII base64 directly from the URL string to avoid allocating
        // duplicate ~70 MB substring/byte-array buffers on low-RAM devices.
        val streamStartIndex = commaIndex + 1
        val encodedStream = object : InputStream() {
            private var position = streamStartIndex
            private val end = url.length

            override fun read(): Int {
                return if (position < end) {
                    url[position++].code and 0xFF
                } else {
                    -1
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (position >= end) return -1
                val available = end - position
                val toRead = minOf(len, available)
                for (i in 0 until toRead) {
                    b[off + i] = (url[position + i].code and 0xFF).toByte()
                }
                position += toRead
                return toRead
            }

            override fun available(): Int = maxOf(0, end - position)
        }

        val decodedStream = android.util.Base64InputStream(
            encodedStream,
            Base64.DEFAULT
        )

        val fileName = "$baseName.$extension"

        decodedStream.use { input ->
            saveStreamToDownloads(
                fileName,
                mimeType,
                MAX_IMAGE_SIZE_BYTES,
                input
            )
        }

        showLongToast("Image saved: $fileName")
    }

    private fun registerImageConnection(
        connection: HttpURLConnection
    ): Boolean {
        synchronized(imageConnectionLock) {
            if (
                imageDownloadsCancelled ||
                Thread.currentThread().isInterrupted
            ) {
                connection.disconnect()
                return false
            }

            activeImageConnection = connection
            return true
        }
    }

    private fun clearImageConnection(connection: HttpURLConnection) {
        synchronized(imageConnectionLock) {
            if (activeImageConnection === connection) {
                activeImageConnection = null
            }
        }
    }

    private fun cancelImageDownloads() {
        synchronized(imageConnectionLock) {
            imageDownloadsCancelled = true

            activeImageConnection?.disconnect()
            activeImageConnection = null

            imageExecutor.shutdownNow()
        }
    }

    private fun openImageConnection(
        startUrl: String,
        userAgent: String,
        allowedHosts: List<String>
    ): HttpURLConnection {

        var current = URL(startUrl)

        for (attempt in 0..MAX_IMAGE_REDIRECTS) {

            if (Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException(
                    "Image download cancelled"
                )
            }

            val host = current.host.lowercase()

            if (
                current.protocol != "https" ||
                host.isBlank() ||
                !hostMatches(host, allowedHosts)
            ) {
                throw BlobRejectedException(
                    "Image download from an unauthorized address was blocked."
                )
            }

            val connection =
                current.openConnection() as HttpURLConnection

            if (!registerImageConnection(connection)) {
                throw java.io.InterruptedIOException(
                    "Image download cancelled"
                )
            }

            try {

                connection.connectTimeout = IMAGE_CONNECT_TIMEOUT_MS
                connection.readTimeout = IMAGE_READ_TIMEOUT_MS
                connection.instanceFollowRedirects = false

                connection.setRequestProperty(
                    "User-Agent",
                    userAgent
                )

                CookieManager.getInstance()
                    .getCookie(current.toString())
                    ?.let {
                        connection.setRequestProperty("Cookie", it)
                    }

                val code = connection.responseCode

                if (Thread.currentThread().isInterrupted) {
                    throw java.io.InterruptedIOException(
                        "Image download cancelled"
                    )
                }

                if (code in 300..399) {

                    val location =
                        connection.getHeaderField("Location")

                    connection.disconnect()
                    clearImageConnection(connection)

                    if (location.isNullOrBlank()) {
                        throw IOException("Redirect without location")
                    }

                    current = URL(current, location)

                    continue
                }

                if (code !in 200..299) {
                    throw IOException("HTTP status $code")
                }

                return connection

            } catch (e: Exception) {

                connection.disconnect()
                clearImageConnection(connection)

                throw e
            }
        }

        throw IOException("Too many redirects")
    }


    private fun saveStreamToDownloads(
        fileName: String,
        mimeType: String,
        maxBytes: Long,
        source: InputStream
    ) {
        val resolver = contentResolver

        val collection =
            MediaStore.Downloads.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )

        val uri = resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    IMAGE_RELATIVE_PATH
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ) ?: throw IllegalStateException(
            "MediaStore insert returned null"
        )

        try {
            var total = 0L

            resolver.openOutputStream(uri, "w")?.use { output ->
                val buffer = ByteArray(16 * 1024)

                while (true) {

                    if (Thread.currentThread().isInterrupted) {
                        throw java.io.InterruptedIOException(
                            "Image download cancelled"
                        )
                    }

                    val read = source.read(buffer)

                    if (read == -1) break

                    total += read

                    if (total > maxBytes) {
                        throw BlobRejectedException(
                            "The image is too large to save."
                        )
                    }

                    output.write(buffer, 0, read)
                }
            } ?: throw IllegalStateException(
                "Cannot open output stream"
            )

            if (Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException(
                    "Image download cancelled"
                )
            }

            val updatedRows = resolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                },
                null,
                null
            )

            if (updatedRows <= 0) {
                throw IllegalStateException(
                    "Cannot publish downloaded file"
                )
            }

        } catch (e: Exception) {

            val deletedRows = runCatching {
                resolver.delete(uri, null, null)
            }.getOrNull()

            if (deletedRows == null || deletedRows == 0) {
                logDiagnosticError(
                    "Image cleanup: ${e.javaClass.simpleName}"
                )
            }

            throw e
        }
    }

    private fun recoverPendingImageDownloads() {

        val collection =
            MediaStore.Downloads.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )

        val currentPid = android.os.Process.myPid()

        val selection = """
        ${MediaStore.MediaColumns.IS_PENDING} = 1
        AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?
        AND ${MediaStore.MediaColumns.DISPLAY_NAME} NOT LIKE ?
        AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?
    """.trimIndent()

        val selectionArgs = arrayOf(
            "$IMAGE_FILE_PREFIX%",
            "$IMAGE_FILE_PREFIX$currentPid-%",
            IMAGE_RELATIVE_PATH
        )

        try {

            val pendingUris = mutableListOf<Uri>()

            val cursor = contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                selectionArgs,
                null
            ) ?: throw IllegalStateException(
                "Cannot query pending image downloads"
            )

            cursor.use {
                val idIndex = it.getColumnIndexOrThrow(
                    MediaStore.MediaColumns._ID
                )

                while (it.moveToNext()) {
                    val id = it.getLong(idIndex)

                    pendingUris.add(
                        Uri.withAppendedPath(
                            collection,
                            id.toString()
                        )
                    )
                }
            }

            pendingUris.forEach { uri ->

                val deletedRows = contentResolver.delete(
                    uri,
                    null,
                    null
                )

                if (deletedRows <= 0) {
                    logDiagnosticError(
                        "Image recovery: unable to delete pending entry"
                    )
                }
            }

        } catch (e: Exception) {

            logDiagnosticError(
                "Image recovery: ${e.javaClass.simpleName}"
            )
        }
    }

    private fun imageExtensionFor(mimeType: String): String? = when (mimeType) {
        "image/png" -> "png"
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/avif" -> "avif"
        "image/bmp" -> "bmp"
        "image/svg+xml" -> "svg"
        else -> null
    }

    private fun submitImageTask(task: () -> Unit) {
        synchronized(imageConnectionLock) {
            if (imageDownloadsCancelled || imageExecutor.isShutdown) {
                return
            }

            try {
                imageExecutor.execute {
                    runImageTask(task)
                }
            } catch (_: RejectedExecutionException) {
                if (!imageExecutor.isShutdown) {
                    showLongToast(
                        "Too many image downloads are queued. Please try again later."
                    )
                }
            }
        }
    }

    private fun runImageTask(task: () -> Unit) {
        try {
            task()
        } catch (e: BlobRejectedException) {
            showLongToast(e.message ?: "Download rejected.")
        } catch (_: OutOfMemoryError) {
            logDiagnosticError("Image: OutOfMemoryError")
            showLongToast("The image is too large for available memory.")
        } catch (e: Exception) {
            logDiagnosticError(
                "Image: ${e.javaClass.simpleName}"
            )

            showLongToast("Image saving failed.")
        }
    }

    private fun showLongToast(message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread

            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun hostMatches(host: String, rules: List<String>): Boolean =
        rules.any { host == it || host.endsWith(".$it") }

    private fun setupClearDataButton() {
        findViewById<View>(R.id.clearDataButton).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.clear_data_title)
                .setMessage(R.string.clear_data_message)
                .setPositiveButton(R.string.clear_data_confirm) { _, _ ->
                    clearAllBrowsingData()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun clearAllBrowsingData() {
        closePopupWindow()
        webView.stopLoading()

        WebStorage.getInstance().deleteAllData()

        webView.clearCache(true)

        webView.clearFormData()

        webView.clearSslPreferences()

        webView.clearHistory()

        WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()

        val cookieManager = CookieManager.getInstance()

        cookieManager.removeAllCookies {
            cookieManager.flush()

            if (isFinishing || isDestroyed) return@removeAllCookies

            webView.loadUrl(aiServices[currentServiceIndex].url)

            Toast.makeText(
                this,
                R.string.clear_data_done,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // Increment bridgeGeneration and drain queued tasks so late messages
    // from the previous service cannot interfere with the newly selected one.
    private fun switchToService(index: Int) {
        synchronized(bridgeStateLock) {
            currentServiceIndex = index
            bridgeGeneration++
        }

        // Discard queued messages from the previous service.
        pendingBlobAbortIds.clear()
        blobExecutor.queue.clear()

        // Abort any transfer still active after the running task finishes.
        if (!blobExecutor.isShutdown) {
            try {
                blobExecutor.execute {
                    abortActiveBlobTransfer()
                }
            } catch (_: RejectedExecutionException) {
                logDiagnosticError("Blob service-switch cleanup rejected")
            }
        }

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putInt(KEY_LAST_SERVICE, index)
        }

        closePopupWindow()

        webView.clearHistory()
        webView.loadUrl(aiServices[index].url)
    }

    // Harden WebView: block local file/content URIs, mixed content, third-party cookies,
    // and geolocation; JS bridge uses WebMessageListener instead of addJavascriptInterface.
    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val settings = webView.settings

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true

        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false

        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false

        settings.setGeolocationEnabled(false)
        settings.mediaPlaybackRequiresUserGesture = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        @Suppress("DEPRECATION")
        settings.savePassword = false

        @Suppress("DEPRECATION")
        settings.saveFormData = false

        webView.clearFormData()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, false)
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(settings, true)
        }

        allowlistWebViewClient = AllowlistWebViewClient()
        webView.webViewClient = allowlistWebViewClient

    }

    private fun setupBackNavigation() {
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    private fun updateBackNavigationState() {
        if (::backCallback.isInitialized && ::webView.isInitialized) {
            backCallback.isEnabled = webView.canGoBack()
        }
    }

    private fun showFileChooser(
        source: WebView?,
        callback: ValueCallback<Array<Uri>>?,
        params: WebChromeClient.FileChooserParams?
    ): Boolean {
        if (callback == null) return false

        // Reject overlapping picker requests.
        if (fileChooserInFlight) {
            runCatching {
                callback.onReceiveValue(null)
            }
            return true
        }

        val intent = try {
            params?.createIntent()
        } catch (_: Exception) {
            null
        }

        if (intent == null) {
            runCatching {
                callback.onReceiveValue(null)
            }
            return true
        }

        filePathCallback = callback
        fileChooserWebView = source
        fileChooserInFlight = true

        return try {
            fileChooserLauncher.launch(intent)
            true
        } catch (_: Exception) {
            val pendingCallback = filePathCallback

            filePathCallback = null
            fileChooserWebView = null
            fileChooserInFlight = false

            pendingCallback?.let {
                runCatching {
                    it.onReceiveValue(null)
                }
            }

            Toast.makeText(
                this,
                "Unable to open the file picker.",
                Toast.LENGTH_SHORT
            ).show()

            true
        }
    }

    private fun cancelFileChooserCallbackFor(source: WebView? = null) {
        if (source != null && fileChooserWebView !== source) {
            return
        }

        val callback = filePathCallback

        filePathCallback = null
        fileChooserWebView = null

        // Keep fileChooserInFlight until the external picker returns.

        callback?.let {
            runCatching {
                it.onReceiveValue(null)
            }
        }
    }

    private fun setupWebChromeClient() {
        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean = openPopupWindow(resultMsg)

            override fun onCloseWindow(window: WebView?) {
                if (window != null && window === popupWebView) {
                    window.post { closePopupWindow() }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean = showFileChooser(
                webView ?: this@MainActivity.webView,
                callback,
                fileChooserParams
            )

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return

                val origin = request.origin
                val host = origin.host?.lowercase()

                val isAllowedOrigin = origin.scheme == "https" &&
                        origin.port == -1 &&
                        host != null &&
                        isBridgeHostAllowed(host)

                if (!isAllowedOrigin) {
                    request.deny()
                    return
                }

                if (
                    request.resources.size == 1 &&
                    request.resources[0] == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                ) {
                    val granted = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED

                    if (granted) {
                        request.grant(
                            arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        )
                    } else {
                        if (micPermissionInFlight ||
                            pendingPermissionRequest != null
                        ) {
                            request.deny()
                            return
                        }

                        pendingPermissionRequest = request
                        micPermissionInFlight = true

                        micPermissionLauncher.launch(
                            Manifest.permission.RECORD_AUDIO
                        )
                    }
                } else {
                    request.deny()
                }
            }

            override fun onPermissionRequestCanceled(
                request: PermissionRequest
            ) {
                if (pendingPermissionRequest === request) {
                    pendingPermissionRequest = null
                    micPermissionInFlight = false
                }
            }
        }
    }

    // Single modal popup WebView (mainly for OAuth flows), restricted to allowlisted HTTPS URLs.
    private fun openPopupWindow(resultMsg: Message?): Boolean {
        if (resultMsg == null || isFinishing || isDestroyed) return false

        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false

        closePopupWindow()

        val popup = WebView(this)
        configurePopupWebView(popup)

        popup.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.85).toInt()
        )

        val dialog = AlertDialog.Builder(this)
            .setView(popup)
            .setOnDismissListener { destroyPopup(popup) }
            .create()

        popupWebView = popup
        popupDialog = dialog

        dialog.show()

        transport.webView = popup
        resultMsg.sendToTarget()

        return true
    }

    private fun closePopupWindow() {
        popupDialog?.dismiss()
    }

    private fun destroyPopup(popup: WebView) {
        cancelFileChooserCallbackFor(popup)

        if (popupWebView === popup) {
            popupWebView = null
            popupDialog = null
        }

        popup.stopLoading()
        (popup.parent as? ViewGroup)?.removeView(popup)
        popup.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurePopupWebView(popup: WebView) {
        val s = popup.settings

        s.javaScriptEnabled = true
        s.domStorageEnabled = true

        s.allowFileAccess = false
        s.allowContentAccess = false
        s.allowFileAccessFromFileURLs = false
        s.allowUniversalAccessFromFileURLs = false

        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        s.setSupportMultipleWindows(false)
        s.javaScriptCanOpenWindowsAutomatically = false

        s.setGeolocationEnabled(false)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(s, true)
        }

        CookieManager.getInstance().setAcceptThirdPartyCookies(popup, false)

        popup.webViewClient = PopupWebViewClient()
        popup.webChromeClient = object : WebChromeClient() {

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean = showFileChooser(
                webView ?: popup,
                callback,
                fileChooserParams
            )

            override fun onCloseWindow(window: WebView?) {
                popup.post { closePopupWindow() }
            }
        }
    }

    private fun isPopupUrlAllowed(uri: Uri): Boolean {
        val host = uri.host?.lowercase()

        return uri.scheme == "https" &&
                host != null &&
                isHostAllowed(host)
    }

    private fun openExternally(uri: Uri) {
        try {
            val intent = Intent(
                Intent.ACTION_VIEW,
                uri
            ).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }

            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "No application was found to open this link.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // Register an origin-scoped WebMessageListener instead of addJavascriptInterface.
    // Only main-frame HTTPS messages on default port (-1) from exact bridgeHosts are accepted.
    private fun setupWebMessageListener() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            Toast.makeText(
                this,
                "This device does not support the secure WebView bridge (an updated WebView is required).",
                Toast.LENGTH_LONG
            ).show()

            return
        }

        val allowedOrigins = mutableSetOf<String>()

        aiServices.forEach { service ->
            service.bridgeHosts.forEach { host ->
                allowedOrigins.add("https://$host")
            }
        }

        val listener =
            WebViewCompat.WebMessageListener { _, message, sourceOrigin, isMainFrame, replyProxy ->

                val bridgeState = synchronized(bridgeStateLock) {
                    currentServiceIndex to bridgeGeneration
                }

                val serviceIndex = bridgeState.first
                val generation = bridgeState.second

                val originHost = sourceOrigin.host?.lowercase()

                val isOriginAllowed = sourceOrigin.scheme == "https" &&
                        sourceOrigin.port == -1 &&
                        originHost != null &&
                        aiServices[serviceIndex].bridgeHosts.any { allowed ->
                            originHost == allowed
                        }

                if (!isOriginAllowed || !isMainFrame) {
                    return@WebMessageListener
                }

                val payload = message.data ?: return@WebMessageListener

                if (payload.length > MAX_BRIDGE_PAYLOAD_LENGTH) {
                    val transferId = runCatching {
                        JSONObject(payload).optString("id")
                    }.getOrDefault("")

                    if (transferId.isNotBlank() &&
                        transferId.length <= MAX_BLOB_ID_LENGTH
                    ) {
                        pendingBlobAbortIds.add(
                            PendingBlobAbort(transferId, generation)
                        )
                        requestPendingBlobAbortProcessing()
                        replyToPage(replyProxy, "fail:$transferId")
                    }

                    return@WebMessageListener
                }

                try {
                    blobExecutor.execute {
                        try {
                            val isCurrentGeneration = synchronized(bridgeStateLock) {
                                currentServiceIndex == serviceIndex &&
                                        bridgeGeneration == generation
                            }

                            if (isCurrentGeneration) {
                                handleBridgeMessage(
                                    payload,
                                    replyProxy,
                                    generation
                                )
                            }
                        } finally {
                            processPendingBlobAborts()
                        }
                    }
                } catch (_: RejectedExecutionException) {

                    if (blobExecutor.isShutdown) {
                        return@WebMessageListener
                    }

                    val transferId = runCatching {
                        JSONObject(payload).optString("id")
                    }.getOrDefault("")

                    if (transferId.isNotBlank() &&
                        transferId.length <= MAX_BLOB_ID_LENGTH
                    ) {
                        pendingBlobAbortIds.add(
                            PendingBlobAbort(transferId, generation)
                        )
                        requestPendingBlobAbortProcessing()
                        replyToPage(replyProxy, "fail:$transferId")
                    }
                }
            }

        WebViewCompat.addWebMessageListener(
            webView,
            BRIDGE_OBJECT_NAME,
            allowedOrigins,
            listener
        )
    }

    private fun sanitizeFileName(fileName: String): String {
        val cleanedFileName = fileName
            .replace(Regex("""[/\\:*?"<>|\p{Cc}]"""), "_")
            .trim()
            .replace(Regex("""^\.+"""), "")
            .trimEnd('.', ' ')

        if (cleanedFileName.isBlank()) {
            return "download"
        }

        val extensionStart = cleanedFileName.lastIndexOf('.')

        val extension = if (
            extensionStart > 0 &&
            cleanedFileName.length - extensionStart <= 20
        ) {
            cleanedFileName.substring(extensionStart)
        } else {
            ""
        }

        val baseName = if (extension.isNotEmpty()) {
            cleanedFileName.substring(0, extensionStart)
        } else {
            cleanedFileName
        }

        val maxBaseLength = 150 - extension.length

        val safeFileName = baseName
            .take(maxBaseLength)
            .trimEnd('.', ' ')

        return (safeFileName + extension)
            .ifBlank { "download" }
    }

    private class BlobTransfer(
        val id: String,
        val generation: Long,
        val uri: Uri,
        val output: OutputStream,
        val fileName: String
    ) {
        var nextIndex = 0
        var written = 0L
    }

    private class BlobRejectedException(message: String) : Exception(message)

    private fun handleBridgeMessage(
        payload: String,
        replyProxy: JavaScriptReplyProxy,
        generation: Long
    ) {
        var transferId = ""

        try {
            val json = JSONObject(payload)
            val method = json.optString("method")

            transferId = json.optString("id")

            if (transferId.isBlank() || transferId.length > MAX_BLOB_ID_LENGTH) {
                return
            }

            when (method) {
                "start" -> {
                    startBlobTransfer(json, transferId, generation)
                    replyToPage(replyProxy, "ack:$transferId:start")
                }

                "chunk" -> {
                    val index = appendBlobChunk(json, transferId, generation)
                    replyToPage(replyProxy, "ack:$transferId:$index")
                }

                "end" -> {
                    finishBlobTransfer(transferId, generation)
                    replyToPage(replyProxy, "ack:$transferId:end")
                }

                "abort" -> abortActiveBlobTransfer(
                    onlyIfId = transferId,
                    onlyIfGeneration = generation
                )

                "failed" -> {
                    abortActiveBlobTransfer(
                        onlyIfId = transferId,
                        onlyIfGeneration = generation
                    )

                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread

                        Toast.makeText(
                            this,
                            "Download transfer failed. Please try again.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                "unsupported" -> {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread

                        Toast.makeText(
                            this,
                            "The file was created in an isolated Gemini environment and cannot be accessed by the app. Try copying it or opening Gemini in an external browser.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                else -> return
            }
        } catch (e: BlobRejectedException) {
            abortActiveBlobTransfer(
                onlyIfId = transferId,
                onlyIfGeneration = generation
            )

            if (transferId.isNotBlank()) {
                replyToPage(replyProxy, "fail:$transferId")
            }

            runOnUiThread {
                Toast.makeText(
                    this,
                    e.message ?: "Download rejected.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {

            abortActiveBlobTransfer(
                onlyIfId = transferId,
                onlyIfGeneration = generation
            )

            if (transferId.isNotBlank()) {
                replyToPage(replyProxy, "fail:$transferId")
            }

            logDiagnosticError(
                "FileSave: ${e.javaClass.simpleName}"
            )

            runOnUiThread {
                Toast.makeText(
                    this,
                    "File saving failed.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun replyToPage(replyProxy: JavaScriptReplyProxy, text: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread

            runCatching { replyProxy.postMessage(text) }
        }
    }

    private fun startBlobTransfer(
        json: JSONObject,
        id: String,
        generation: Long
    ) {
        if (!abortActiveBlobTransfer()) {
            throw IllegalStateException(
                "Previous blob transfer could not be cleaned up"
            )
        }

        val pendingUri = getSharedPreferences(
            PREFS_NAME,
            MODE_PRIVATE
        ).getString(KEY_PENDING_BLOB_URI, null)

        if (pendingUri != null) {
            throw IllegalStateException(
                "Previous blob transfer requires recovery"
            )
        }

        val declaredSize = json.optLong("size", -1L)

        if (declaredSize > MAX_BLOB_SIZE_BYTES) {
            throw BlobRejectedException(
                "The file is too large to be saved by the app."
            )
        }

        val requestedFileName = sanitizeFileName(
            json.optString("fileName", "download")
        )

        val safeMimeType = json.optString("mimeType", "application/octet-stream")
            .takeIf { BLOB_MIME_TYPE_REGEX.matches(it) }
            ?: "application/octet-stream"

        val normalizedMimeType =
            safeMimeType.substringBefore(';').trim().lowercase()

        val imageExtension = imageExtensionFor(normalizedMimeType)

        val safeFileName = when {
            imageExtension != null -> {
                val baseName = if (requestedFileName.contains('.')) {
                    requestedFileName.substringBeforeLast('.')
                } else {
                    requestedFileName
                }
                "$baseName.$imageExtension"
            }

            normalizedMimeType == "application/zip" ||
                    normalizedMimeType == "application/x-zip-compressed" -> {
                if (
                    !requestedFileName.contains('.') ||
                    requestedFileName.endsWith(".bin", ignoreCase = true)
                ) {
                    val baseName = if (requestedFileName.contains('.')) {
                        requestedFileName.substringBeforeLast('.')
                    } else {
                        requestedFileName
                    }
                    "$baseName.zip"
                } else {
                    requestedFileName
                }
            }

            else -> requestedFileName
        }

        val resolver = contentResolver

        val collection =
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        // text/plain files with their own extension (for example Gemini's
        // gemini-code.py): MediaStore appends ".txt" when the MIME type does
        // not match the extension. Derive the MIME type from the extension;
        // null lets MediaStore resolve it from the name when it is unknown.
        val extensionForMime = safeFileName
            .substringAfterLast('.', "")
            .lowercase()

        val insertMimeType: String? =
            if (
                normalizedMimeType == "text/plain" &&
                extensionForMime.isNotEmpty() &&
                extensionForMime != "txt"
            ) {
                MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(extensionForMime)
            } else {
                safeMimeType
            }

        val (uri, finalFileName) = insertUniqueDownload(
            safeFileName,
            insertMimeType,
            DOWNLOAD_RELATIVE_PATH
        )

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        val saved = prefs.edit()
            .putString(KEY_PENDING_BLOB_URI, uri.toString())
            .commit()

        if (!saved) {
            runCatching { resolver.delete(uri, null, null) }
            throw IllegalStateException("Cannot record pending blob transfer")
        }

        val output = try {
            resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Cannot open output stream")
        } catch (e: Exception) {
            val deletedRows = runCatching {
                resolver.delete(uri, null, null)
            }.getOrNull()

            val fileRemoved = when {
                deletedRows != null && deletedRows > 0 -> true

                deletedRows == 0 -> {
                    runCatching {
                        val cursor = resolver.query(
                            uri,
                            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                            null,
                            null,
                            null
                        ) ?: throw IllegalStateException(
                            "Cannot verify deleted blob"
                        )

                        cursor.use {
                            !it.moveToFirst()
                        }
                    }.getOrDefault(false)
                }

                else -> false
            }

            if (fileRemoved) {
                if (prefs.getString(KEY_PENDING_BLOB_URI, null) == uri.toString()) {
                    prefs.edit()
                        .remove(KEY_PENDING_BLOB_URI)
                        .commit()
                }
            }

            throw e
        }

        activeBlobTransfer = BlobTransfer(
            id,
            generation,
            uri,
            output,
            finalFileName
        )
    }

    private fun appendBlobChunk(
        json: JSONObject,
        id: String,
        generation: Long
    ): Int {
        val transfer = activeBlobTransfer?.takeIf {
            it.id == id && it.generation == generation
        }
            ?: throw IllegalStateException("No active transfer")

        val index = json.optInt("index", -1)

        if (index != transfer.nextIndex) {
            throw IllegalStateException("Unexpected chunk index")
        }

        val base64Chunk = json.optString("base64", "")

        if (base64Chunk.length > MAX_BLOB_CHUNK_BASE64_LENGTH) {
            throw IllegalStateException("Chunk too large")
        }

        val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)

        if (transfer.written + bytes.size > MAX_BLOB_SIZE_BYTES) {
            throw BlobRejectedException(
                "The file is too large to be saved by the app."
            )
        }

        transfer.output.write(bytes)
        transfer.written += bytes.size
        transfer.nextIndex++

        return index
    }

    private fun finishBlobTransfer(id: String, generation: Long) {
        val transfer = activeBlobTransfer?.takeIf {
            it.id == id && it.generation == generation
        }
            ?: throw IllegalStateException("No active transfer")

        transfer.output.close()

        val updatedRows = contentResolver.update(
            transfer.uri,
            ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            },
            null,
            null
        )

        if (updatedRows <= 0) {
            throw IllegalStateException("Cannot publish downloaded file")
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        if (prefs.getString(KEY_PENDING_BLOB_URI, null) == transfer.uri.toString()) {
            prefs.edit()
                .remove(KEY_PENDING_BLOB_URI)
                .commit()
        }

        activeBlobTransfer = null

        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread

            Toast.makeText(
                this,
                "File saved: ${transfer.fileName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun abortActiveBlobTransfer(
        onlyIfId: String? = null,
        onlyIfGeneration: Long? = null
    ): Boolean {
        val transfer = activeBlobTransfer ?: return true

        if (onlyIfId != null && transfer.id != onlyIfId) return true

        if (
            onlyIfGeneration != null &&
            transfer.generation != onlyIfGeneration
        ) return true

        activeBlobTransfer = null

        runCatching { transfer.output.close() }

        val deletedRows = runCatching {
            contentResolver.delete(transfer.uri, null, null)
        }.getOrNull()

        val fileRemoved = when {
            deletedRows != null && deletedRows > 0 -> true

            deletedRows == 0 -> {
                runCatching {
                    val cursor = contentResolver.query(
                        transfer.uri,
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                        null,
                        null,
                        null
                    ) ?: throw IllegalStateException(
                        "Cannot verify deleted blob"
                    )

                    cursor.use {
                        !it.moveToFirst()
                    }
                }.getOrDefault(false)
            }

            else -> false
        }

        if (!fileRemoved) return false

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        if (prefs.getString(KEY_PENDING_BLOB_URI, null) == transfer.uri.toString()) {
            val cleared = prefs.edit()
                .remove(KEY_PENDING_BLOB_URI)
                .commit()

            if (!cleared) return false
        }

        return true
    }

    private fun recoverPendingBlobTransfer() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        val uriString = prefs.getString(KEY_PENDING_BLOB_URI, null)
            ?: return

        val uri = Uri.parse(uriString)

        try {
            val cursor = contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.IS_PENDING),
                null,
                null,
                null
            ) ?: return

            val pending = cursor.use {
                if (!it.moveToFirst()) {
                    null
                } else {
                    val columnIndex = it.getColumnIndex(
                        MediaStore.MediaColumns.IS_PENDING
                    )

                    if (columnIndex < 0) {
                        throw IllegalStateException(
                            "IS_PENDING column not available"
                        )
                    }

                    it.getInt(columnIndex)
                }
            }

            when (pending) {
                null, 0 -> {
                    prefs.edit()
                        .remove(KEY_PENDING_BLOB_URI)
                        .commit()
                }

                1 -> {
                    val deletedRows = contentResolver.delete(
                        uri,
                        null,
                        null
                    )

                    val fileRemoved = when {
                        deletedRows > 0 -> true

                        deletedRows == 0 -> {
                            val checkCursor = contentResolver.query(
                                uri,
                                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                                null,
                                null,
                                null
                            ) ?: return

                            checkCursor.use {
                                !it.moveToFirst()
                            }
                        }

                        else -> false
                    }

                    if (fileRemoved) {
                        prefs.edit()
                            .remove(KEY_PENDING_BLOB_URI)
                            .commit()
                    }
                }
            }
        } catch (e: Exception) {
            logDiagnosticError(
                "Blob recovery: ${e.javaClass.simpleName}"
            )
        }
    }

    private fun getBridgeScript(): String = """
        (function() {

            if (window.__aiHubBridgeInjected) return;
            window.__aiHubBridgeInjected = true;

            const CHUNK_SIZE = $BLOB_CHUNK_SIZE_BYTES;
            const ACK_TIMEOUT_MS = 30000;

            // Track in-page Blob objects because Android DownloadListener cannot fetch blob: URLs natively.
            const origCreateObjectURL = URL.createObjectURL;
            const origRevokeObjectURL = URL.revokeObjectURL;

            window.__aiHubBlobs = new Map();
            
const origBlob = window.Blob;

window.Blob = new Proxy(origBlob, {
    construct(target, args) {
        const blob = Reflect.construct(target, args);

        if (blob.type === 'application/pdf') {
            window.__aiHubRecentPdfBlob = blob;
        }

        return blob;
    }
});

window.addEventListener('click', function(event) {
    const button = event.target.closest(
        'download-generated-image-button'
    );

    if (!button) {
        return;
    }

    const imageContainer = button.closest('single-image');

    if (!imageContainer) {
        return;
    }

    const images = imageContainer.querySelectorAll('img');

    if (images.length !== 1) {
        return;
    }

    const image = images[0];
    const url = image.currentSrc || image.src;

    if (
        !url ||
        !url.startsWith('blob:https://gemini.google.com/')
    ) {
        return;
    }

    const blob = window.__aiHubBlobs.get(url);

    if (!blob || !blob.type.startsWith('image/')) {
        return;
    }

    window.__aiHubPendingGeminiImage = {
        url: url,
        timestamp: Date.now()
    };


}, true);

URL.createObjectURL = function(blob) {
    const url = origCreateObjectURL.call(URL, blob);

    window.__aiHubBlobs.set(url, blob);
    
    return url;
};


            URL.revokeObjectURL = function(url) {
                const result = origRevokeObjectURL.call(URL, url);

                setTimeout(() => {
                    if (window.__aiHubBlobs.has(url)) {
                        window.__aiHubBlobs.delete(url);
                    }
                }, 60000);

                return result;
            };

            const pending = new Map();

            if (window.AIHubBridge) {
                window.AIHubBridge.onmessage = function(event) {
                    const data = String(event.data);

                    if (data.startsWith('ack:')) {
                        const key = data.substring(4);
                        const entry = pending.get(key);

                        if (entry) {
                            pending.delete(key);
                            clearTimeout(entry.timer);
                            entry.resolve();
                        }
                    } else if (data.startsWith('fail:')) {
                        const id = data.substring(5);

                        pending.forEach(function(entry, key) {
                            if (key.startsWith(id + ':')) {
                                pending.delete(key);
                                clearTimeout(entry.timer);

                                const error = new Error('Native save failed');
                                error.nativeFailure = true;
                                entry.reject(error);
                            }
                        });
                    }
                };
            }

            function newId() {
                return Date.now().toString(36) +
                    Math.random().toString(36).substring(2, 10);
            }

            function post(message) {
                if (!window.AIHubBridge) {
                    throw new Error('AIHubBridge is unavailable');
                }

                window.AIHubBridge.postMessage(JSON.stringify(message));
            }

            function request(message, ackKey) {
                const ack = new Promise(function(resolve, reject) {
                    const timer = setTimeout(function() {
                        pending.delete(ackKey);
                        reject(new Error('Timed out waiting for the app'));
                    }, ACK_TIMEOUT_MS);

                    pending.set(ackKey, {
                        resolve: resolve,
                        reject: reject,
                        timer: timer
                    });
                });

                try {
                    post(message);
                } catch (e) {
                    const entry = pending.get(ackKey);

                    if (entry) {
                        clearTimeout(entry.timer);
                        pending.delete(ackKey);
                    }

                    return Promise.reject(e);
                }

                return ack;
            }

            function readChunk(blob, start, end) {
                return new Promise(function(resolve, reject) {
                    const reader = new FileReader();

                    reader.onload = function() {
                        const result = reader.result;
                        resolve(result.substring(result.indexOf(',') + 1));
                    };

                    reader.onerror = function() {
                        reject(reader.error || new Error('FileReader error'));
                    };

                    reader.readAsDataURL(blob.slice(start, end));
                });
            }

async function detectBlobMimeType(blob, fallbackMimeType) {
    if (blob.type && blob.type.startsWith('image/')) {
        return blob.type;
    }

    const declaredMimeType = blob.type || '';


    const buffer = await blob.slice(0, 16).arrayBuffer();
    const bytes = new Uint8Array(buffer);

    // JPEG
    if (
        bytes[0] === 0xFF &&
        bytes[1] === 0xD8 &&
        bytes[2] === 0xFF
    ) {
        return 'image/jpeg';
    }

    // PNG
    if (
        bytes[0] === 0x89 &&
        bytes[1] === 0x50 &&
        bytes[2] === 0x4E &&
        bytes[3] === 0x47
    ) {
        return 'image/png';
    }

    // GIF
    if (
        bytes[0] === 0x47 &&
        bytes[1] === 0x49 &&
        bytes[2] === 0x46
    ) {
        return 'image/gif';
    }

    // WEBP
    if (
        bytes[0] === 0x52 &&
        bytes[1] === 0x49 &&
        bytes[2] === 0x46 &&
        bytes[3] === 0x46 &&
        bytes[8] === 0x57 &&
        bytes[9] === 0x45 &&
        bytes[10] === 0x42 &&
        bytes[11] === 0x50
    ) {
        return 'image/webp';
    }

    // SVG
    const text = new TextDecoder()
        .decode(bytes)
        .replace(/^\uFEFF/, '')
        .trimStart();
    if (/<svg[\s>]/i.test(text)) {
        return 'image/svg+xml';
    }

    // ZIP: local file header, empty archive EOCD, or data descriptor.
    if (
        bytes[0] === 0x50 &&
        bytes[1] === 0x4B &&
        (
            (bytes[2] === 0x03 && bytes[3] === 0x04) ||
            (bytes[2] === 0x05 && bytes[3] === 0x06) ||
            (bytes[2] === 0x07 && bytes[3] === 0x08)
        )
    ) {
        return 'application/zip';
    }

    if (
        declaredMimeType &&
        declaredMimeType !== 'application/octet-stream'
    ) {
        return declaredMimeType;
    }

    return fallbackMimeType || declaredMimeType || 'application/octet-stream';
}
            async function sendBlob(blob, fileName, fallbackMimeType) {
                const id = newId();
                const total = blob.size;

                try {
                    await request({
                        method: 'start',
                        id: id,
                        fileName: fileName,
                        size: total,
                        mimeType: await detectBlobMimeType(blob, fallbackMimeType)
                    }, id + ':start');

                    let index = 0;

                    for (let offset = 0; offset < total; offset += CHUNK_SIZE) {
                        const chunk = await readChunk(
                            blob,
                            offset,
                            Math.min(offset + CHUNK_SIZE, total)
                        );

                        await request({
                            method: 'chunk',
                            id: id,
                            index: index,
                            base64: chunk
                        }, id + ':' + index);

                        index++;
                    }

                    await request({ method: 'end', id: id }, id + ':end');
                } catch (e) {

                    try {
                        post({
                            method: e && e.nativeFailure ? 'abort' : 'failed',
                            id: id
                        });
                    } catch (ignored) {}
                }
            }

window.downloadBlob = function(blobUrl, fileName, mimeType) {

    const stored = window.__aiHubBlobs.get(blobUrl);

    if (stored) {
        sendBlob(stored, fileName, mimeType)
            .catch(function(e) {
            });

        return;
    }

if (blobUrl.indexOf('blob:null/') === 0) {

    // Gemini image download
    const pending = window.__aiHubPendingGeminiImage;

    if (
        pending &&
        Date.now() - pending.timestamp < 5000
    ) {
        window.__aiHubPendingGeminiImage = null;

        const imageBlob = window.__aiHubBlobs.get(pending.url);

        if (
            imageBlob &&
            imageBlob.type.startsWith('image/')
        ) {
            sendBlob(imageBlob, fileName, imageBlob.type)
                .catch(function(e) {
                });

            return;
        }
    }

    // Existing PDF download
    if (window.__aiHubRecentPdfBlob) {
        const pdf = window.__aiHubRecentPdfBlob;
        window.__aiHubRecentPdfBlob = null;

        sendBlob(pdf, fileName, mimeType)
            .catch(function(e) {
            });

        return;
    }


    try {
        post({ method: 'unsupported', id: newId() });
    } catch (ignored) {}

    return;
}


    try {
        post({ method: 'unsupported', id: newId() });
    } catch (ignored) {}
};

// Capture Gemini code downloads, including nested and non-semantic controls.
// Sandboxed Blob URLs are reconstructed from the visible code block.

if (location.hostname === 'gemini.google.com') {
    document.addEventListener('click', function(event) {
        const target = event.target;
        if (!target) return;

        const initialNode = target.nodeType === 1
            ? target
            : target.parentElement;

        if (!initialNode || !initialNode.closest) return;

        // Never interfere with Gemini image downloads.
        if (initialNode.closest('download-generated-image-button, single-image')) {
            return;
        }

        // Preserve normal Blob anchor downloads through the bridge.
        const anchor = initialNode.closest('a[download]');
        if (anchor) {
            const href = anchor.href || '';
            const blob = window.__aiHubBlobs.get(href);

            if (blob) {
                event.preventDefault();
                event.stopPropagation();
                event.stopImmediatePropagation();

                sendBlob(
                    blob,
                    anchor.getAttribute('download') || 'download',
                    blob.type || ''
                );

                return;
            }
        }

        // Gemini may place the actual control inside span/div wrappers.
        let clickable = null;
        let node = initialNode;

        for (let depth = 0; depth < 14 && node; depth++) {
            if (
                node.matches &&
                node.matches(
                    'button, [role="button"], a, [tabindex], span, div'
                )
            ) {
                const accessibleLabel = [
                    node.getAttribute('aria-label') || '',
                    node.getAttribute('title') || '',
                    node.getAttribute('data-tooltip') || '',
                    node.getAttribute('mattooltip') || ''
                ].join(' ');

                const visibleLabel = (
                    node.innerText ||
                    node.textContent ||
                    ''
                );

                const label = (
                    accessibleLabel + ' ' + visibleLabel
                ).trim().toLowerCase();

                // JS \b is ASCII-only, so it never matches Greek words.
                // Strip diacritics and use indexOf for Greek labels.
                const normalizedLabel = label
                    .normalize('NFD')
                    .replace(/[\u0300-\u036f]/g, '');

                if (
                    (normalizedLabel.indexOf('download') !== -1 ||
                     normalizedLabel.indexOf('ληψη') !== -1) &&
                    label.length < 200
                ) {
                    clickable = node;
                    break;
                }
            }

            node = node.parentElement;
        }

        if (!clickable) return;

        // Search the clicked control and its ancestors for its code block.
        let container = clickable;
        let pre = null;
        let codeText = '';

        for (let depth = 0; depth < 12 && container; depth++) {
            const candidate = (
                container.matches && container.matches('pre')
            ) ? container : (
                container.querySelector
                    ? container.querySelector('pre')
                    : null
            );

            if (candidate && candidate.textContent.trim().length > 0) {
                pre = candidate;
                codeText = candidate.textContent.replace(/\s+$/, '') + '\n';
                break;
            }

            container = container.parentElement;
        }

        if (!pre || !codeText) return;

        // Read language metadata from attributes, classes and nearby header.
        const languageSources = [];
        const codeElement = pre.querySelector('code');

        [codeElement, pre].forEach(function(element) {
            if (!element) return;

            languageSources.push(
                element.getAttribute('data-language') || '',
                element.getAttribute('data-lang') || '',
                element.getAttribute('aria-label') || '',
                element.getAttribute('title') || '',
                typeof element.className === 'string'
                    ? element.className
                    : ''
            );
        });

        let metadataNode = pre.parentElement;

        for (let depth = 0; depth < 8 && metadataNode; depth++) {
            languageSources.push(
                metadataNode.getAttribute('data-language') || '',
                metadataNode.getAttribute('data-lang') || '',
                metadataNode.getAttribute('aria-label') || '',
                metadataNode.getAttribute('title') || '',
                typeof metadataNode.className === 'string'
                    ? metadataNode.className
                    : '',
                (metadataNode.innerText || '').substring(0, 300)
            );

            metadataNode = metadataNode.parentElement;
        }

        const languageText = languageSources.join(' ').toLowerCase();

        const languagePatterns = [
            [/\bpython\b|language-python\b|lang-python\b/, 'py'],
            [/\btypescript\b|language-typescript\b/, 'ts'],
            [/\bjavascript\b|language-javascript\b/, 'js'],
            [/\bkotlin\b|language-kotlin\b/, 'kt'],
            [/\bjava\b|language-java\b/, 'java'],
            [/\bc\+\+\b|language-cpp\b/, 'cpp'],
            [/\bc#\b|language-csharp\b/, 'cs'],
            [/\brust\b|language-rust\b/, 'rs'],
            [/\bswift\b|language-swift\b/, 'swift'],
            [/\bjson\b|language-json\b/, 'json'],
            [/\bhtml\b|language-html\b/, 'html'],
            [/\bcss\b|language-css\b/, 'css'],
            [/\bsql\b|language-sql\b/, 'sql'],
            [/\bbash\b|\bshell\b|language-bash\b/, 'sh'],
            [/\byaml\b|language-yaml\b/, 'yaml'],
            [/\bxml\b|language-xml\b/, 'xml'],
            [/\bphp\b|language-php\b/, 'php'],
            [/\bruby\b|language-ruby\b/, 'rb'],
            [/\bgolang\b|\blanguage-go\b/, 'go'],
            [/\bdart\b|language-dart\b/, 'dart']
        ];

        let extension = 'txt';

        for (const entry of languagePatterns) {
            if (entry[0].test(languageText)) {
                extension = entry[1];
                break;
            }
        }

        let fileName =
            clickable.getAttribute('data-filename') ||
            pre.getAttribute('data-filename') ||
            (anchor && anchor.getAttribute('download')) ||
            'gemini-code.' + extension;

        event.preventDefault();
        event.stopPropagation();
        event.stopImmediatePropagation();

        sendBlob(
            new Blob([codeText], {
                type: 'text/plain'
            }),
            fileName,
            'text/plain'
        );
    }, true);
}
        })();
    """.trimIndent()

    private fun injectWebMessageBridgeScript() {
        if (usesDocumentStartScript) return

        webView.evaluateJavascript(getBridgeScript(), null)
    }


    private fun submitFileDownload(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        suggestedMimeType: String?,
        allowedHosts: List<String>
    ): Boolean {
        return synchronized(fileDownloadLock) {
            if (fileDownloadsCancelled || fileDownloadExecutor.isShutdown) {
                false
            } else {
                try {
                    fileDownloadExecutor.execute {
                        runFileDownloadTask {
                            downloadFile(
                                url,
                                userAgent,
                                contentDisposition,
                                suggestedMimeType,
                                allowedHosts
                            )
                        }
                    }
                    true
                } catch (_: RejectedExecutionException) {
                    if (!fileDownloadExecutor.isShutdown) {
                        showLongToast(
                            "Too many downloads are queued. Please try again later."
                        )
                    }
                    false
                }
            }
        }
    }

    private fun runFileDownloadTask(task: () -> Unit) {
        try {
            task()
        } catch (e: BlobRejectedException) {
            showLongToast(e.message ?: "Download rejected.")
        } catch (e: Exception) {
            logDiagnosticError(
                "File download: ${e.javaClass.simpleName}"
            )
            showLongToast("File download failed.")
        }
    }

    private fun registerFileDownloadConnection(
        connection: HttpURLConnection
    ): Boolean {
        synchronized(fileDownloadLock) {
            if (
                fileDownloadsCancelled ||
                Thread.currentThread().isInterrupted
            ) {
                connection.disconnect()
                return false
            }

            activeFileDownloadConnection = connection
            return true
        }
    }

    private fun clearFileDownloadConnection(
        connection: HttpURLConnection
    ) {
        synchronized(fileDownloadLock) {
            if (activeFileDownloadConnection === connection) {
                activeFileDownloadConnection = null
            }
        }
    }

    private fun cancelFileDownloads() {
        synchronized(fileDownloadLock) {
            fileDownloadsCancelled = true

            activeFileDownloadConnection?.disconnect()
            activeFileDownloadConnection = null

            fileDownloadExecutor.shutdownNow()
        }
    }

    // App-managed HTTPS downloader replaces DownloadManager so redirects are validated
    // per hop (HTTPS + allowlist) and cookies are fetched separately per validated host.
    private fun openFileDownloadConnection(
        startUrl: String,
        userAgent: String,
        allowedHosts: List<String>
    ): HttpURLConnection {

        var current = URL(startUrl)

        for (attempt in 0..MAX_FILE_DOWNLOAD_REDIRECTS) {

            if (Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException(
                    "File download cancelled"
                )
            }

            val host = current.host.lowercase()

            if (
                !current.protocol.equals("https", ignoreCase = true) ||
                host.isBlank() ||
                !hostMatches(host, allowedHosts)
            ) {
                throw BlobRejectedException(
                    "Download from an unauthorized address was blocked."
                )
            }

            val connection =
                current.openConnection() as HttpURLConnection

            if (!registerFileDownloadConnection(connection)) {
                throw java.io.InterruptedIOException(
                    "File download cancelled"
                )
            }

            try {
                connection.connectTimeout =
                    FILE_DOWNLOAD_CONNECT_TIMEOUT_MS
                connection.readTimeout =
                    FILE_DOWNLOAD_READ_TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"

                connection.setRequestProperty(
                    "User-Agent",
                    userAgent
                )

                // Cookies are obtained separately for each validated host.
                CookieManager.getInstance()
                    .getCookie(current.toString())
                    ?.let {
                        connection.setRequestProperty("Cookie", it)
                    }

                val code = connection.responseCode

                if (Thread.currentThread().isInterrupted) {
                    throw java.io.InterruptedIOException(
                        "File download cancelled"
                    )
                }

                if (code in 300..399) {
                    val location =
                        connection.getHeaderField("Location")

                    connection.disconnect()
                    clearFileDownloadConnection(connection)

                    if (location.isNullOrBlank()) {
                        throw IOException("Redirect without location")
                    }

                    current = URL(current, location)
                    continue
                }

                if (code !in 200..299) {
                    throw IOException("HTTP status $code")
                }

                return connection

            } catch (e: Exception) {
                connection.disconnect()
                clearFileDownloadConnection(connection)
                throw e
            }
        }

        throw IOException("Too many redirects")
    }

    private fun extractDownloadFileName(
        contentDisposition: String?
    ): String? {
        val header = contentDisposition.orEmpty()

        // RFC 5987 / RFC 6266 extended filename parameter.
        val extendedName = Regex(
            """(?:^|;)\s*filename\*\s*=\s*([^;]+)""",
            RegexOption.IGNORE_CASE
        ).find(header)?.groupValues?.get(1)?.trim()

        if (!extendedName.isNullOrBlank()) {
            val decoded = runCatching {
                val value = extendedName.trim('"')
                val encoded = Regex(
                    """^([^']*)'[^']*'(.*)$"""
                ).matchEntire(value)

                if (encoded != null) {
                    val charset = encoded.groupValues[1]
                    if (!charset.equals("UTF-8", ignoreCase = true)) {
                        return@runCatching null
                    }

                    URLDecoder.decode(
                        encoded.groupValues[2].replace("+", "%2B"),
                        "UTF-8"
                    )
                } else {
                    URLDecoder.decode(
                        value.replace("+", "%2B"),
                        "UTF-8"
                    )
                }
            }.getOrNull()

            if (!decoded.isNullOrBlank()) return decoded
        }

        // Standard quoted or unquoted filename parameter.
        val plainName = Regex(
            """(?:^|;)\s*filename\s*=\s*(?:"((?:\\.|[^"\\])*)"|([^;]*))""",
            RegexOption.IGNORE_CASE
        ).find(header)

        val result = plainName?.let {
            (it.groupValues[1].ifBlank { it.groupValues[2] })
                .trim()
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }

        return result?.takeIf { it.isNotBlank() }
    }

    private fun downloadFile(
        url: String,
        userAgent: String,
        originalContentDisposition: String?,
        suggestedMimeType: String?,
        allowedHosts: List<String>
    ) {
        val connection = openFileDownloadConnection(
            url,
            userAgent,
            allowedHosts
        )

        try {
            val declaredSize = connection.contentLengthLong

            if (declaredSize > MAX_FILE_DOWNLOAD_SIZE_BYTES) {
                throw BlobRejectedException(
                    "The file exceeds the 512 MB download limit."
                )
            }

            val responseMimeType = connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()

            val fallbackMimeType = suggestedMimeType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()

            val mimeType = sequenceOf(
                responseMimeType,
                fallbackMimeType
            ).firstOrNull {
                !it.isNullOrBlank() &&
                        BLOB_MIME_TYPE_REGEX.matches(it)
            } ?: "application/octet-stream"

            val disposition =
                connection.getHeaderField("Content-Disposition")
                    ?: originalContentDisposition

            val extractedName =
                extractDownloadFileName(disposition)

            val guessedName = URLUtil.guessFileName(
                url,
                disposition,
                mimeType
            )

            val fileName = sanitizeFileName(
                extractedName ?: guessedName
            )

            val savedFileName = connection.inputStream.use { input ->
                saveFileStreamToDownloads(
                    fileName,
                    mimeType,
                    MAX_FILE_DOWNLOAD_SIZE_BYTES,
                    input
                )
            }

            showLongToast("Download completed: $savedFileName")

        } finally {
            connection.disconnect()
            clearFileDownloadConnection(connection)
        }
    }

    private fun insertUniqueDownload(
        requestedFileName: String,
        mimeType: String?,
        targetRelativePath: String
    ): Pair<Uri, String> {
        val resolver = contentResolver

        val collection = MediaStore.Downloads.getContentUri(
            MediaStore.VOLUME_EXTERNAL_PRIMARY
        )

        // Derive MIME from the extension for generic text/plain or octet-stream responses
        // so MediaStore does not append .txt or .bin to files like .py or .pdf.
        val extensionForMime = requestedFileName
            .substringAfterLast('.', "")
            .lowercase()
        val normalizedMimeType = mimeType
            ?.substringBefore(';')?.trim()?.lowercase()
        val resolvedMimeType: String? = when (normalizedMimeType) {
            "text/plain" -> if (extensionForMime.isNotEmpty() && extensionForMime != "txt") {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(extensionForMime)
            } else mimeType

            "application/octet-stream" -> if (extensionForMime.isNotEmpty() && extensionForMime != "bin") {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(extensionForMime)
            } else mimeType

            else -> mimeType
        }

        return synchronized(downloadNameLock) {
            val dotIndex = requestedFileName.lastIndexOf('.')

            val extension = if (dotIndex > 0) {
                requestedFileName.substring(dotIndex)
            } else {
                ""
            }

            val baseName = if (extension.isNotEmpty()) {
                requestedFileName.substring(0, dotIndex)
            } else {
                requestedFileName
            }

            var index = 0

            while (index < 10000) {
                val suffix = if (index == 0) {
                    ""
                } else {
                    " ($index)"
                }

                val maxBaseLength = 150 - extension.length - suffix.length

                if (maxBaseLength <= 0) {
                    throw IllegalStateException("Filename is too long")
                }

                val candidate = baseName
                    .take(maxBaseLength)
                    .trimEnd('.', ' ') + suffix + extension

                val selection = """
                ${MediaStore.MediaColumns.DISPLAY_NAME} = ?
                AND (
                    ${MediaStore.MediaColumns.RELATIVE_PATH} = ?
                    OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?
                )
            """.trimIndent()

                val exists = resolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    selection,
                    arrayOf(
                        candidate,
                        DOWNLOAD_RELATIVE_PATH,
                        FILE_DOWNLOAD_PENDING_PATH
                    ),
                    null
                )?.use { cursor ->
                    cursor.moveToFirst()
                } ?: throw IllegalStateException(
                    "Cannot check existing download filename"
                )

                if (!exists) {
                    val uri = resolver.insert(
                        collection,
                        ContentValues().apply {
                            put(
                                MediaStore.Downloads.DISPLAY_NAME,
                                candidate
                            )
                            if (resolvedMimeType != null) {
                                put(
                                    MediaStore.Downloads.MIME_TYPE,
                                    resolvedMimeType
                                )
                            }
                            put(
                                MediaStore.MediaColumns.RELATIVE_PATH,
                                targetRelativePath
                            )
                            put(
                                MediaStore.MediaColumns.IS_PENDING,
                                1
                            )
                        }
                    ) ?: throw IllegalStateException(
                        "MediaStore insert returned null"
                    )

                    return@synchronized Pair(uri, candidate)
                }

                index++
            }

            throw IllegalStateException(
                "Cannot reserve a unique download filename"
            )
        }
    }

    private fun saveFileStreamToDownloads(
        fileName: String,
        mimeType: String,
        maxBytes: Long,
        source: InputStream
    ): String {
        val resolver = contentResolver

        val collection =
            MediaStore.Downloads.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )

        // Keep incomplete downloads in a dedicated directory.
        // Recovery can therefore identify them without changing
        // the final user-visible filename.
        val (uri, finalFileName) = insertUniqueDownload(
            fileName,
            mimeType,
            FILE_DOWNLOAD_PENDING_PATH
        )

        val activeFileKey = uri.lastPathSegment ?: uri.toString()
        inProcessFileDownloadUris.add(activeFileKey)

        try {
            var total = 0L

            resolver.openOutputStream(uri, "w")?.use { output ->
                val buffer = ByteArray(16 * 1024)

                while (true) {
                    if (Thread.currentThread().isInterrupted) {
                        throw java.io.InterruptedIOException(
                            "File download cancelled"
                        )
                    }

                    val read = source.read(buffer)

                    if (read == -1) break

                    total += read

                    if (total > maxBytes) {
                        throw BlobRejectedException(
                            "The file exceeds the 512 MB download limit."
                        )
                    }

                    output.write(buffer, 0, read)
                }
            } ?: throw IllegalStateException(
                "Cannot open output stream"
            )

            if (Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException(
                    "File download cancelled"
                )
            }

            // Move to the final directory and publish atomically.
            val updatedRows = resolver.update(
                uri,
                ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        FILE_DOWNLOAD_RELATIVE_PATH
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                },
                null,
                null
            )

            if (updatedRows <= 0) {
                throw IllegalStateException(
                    "Cannot publish downloaded file"
                )
            }

            return finalFileName

        } catch (e: Exception) {
            val deletedRows = runCatching {
                resolver.delete(uri, null, null)
            }.getOrNull()

            if (deletedRows == null || deletedRows == 0) {
                logDiagnosticError(
                    "File download cleanup: ${e.javaClass.simpleName}"
                )
            }

            throw e
        } finally {
            inProcessFileDownloadUris.remove(activeFileKey)
        }
    }

    private fun recoverPendingFileDownloads() {
        val collection =
            MediaStore.Downloads.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )

        try {
            val pendingUris = mutableListOf<Uri>()

            val selection = """
            ${MediaStore.MediaColumns.IS_PENDING} = 1
            AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?
        """.trimIndent()

            val cursor = contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                arrayOf(FILE_DOWNLOAD_PENDING_PATH),
                null
            ) ?: throw IllegalStateException(
                "Cannot query pending file downloads"
            )

            cursor.use {
                val idIndex = it.getColumnIndexOrThrow(
                    MediaStore.MediaColumns._ID
                )

                while (it.moveToNext()) {
                    pendingUris.add(
                        Uri.withAppendedPath(
                            collection,
                            it.getLong(idIndex).toString()
                        )
                    )
                }
            }

            pendingUris.forEach { uri ->
                val pendingKey = uri.lastPathSegment ?: uri.toString()
                if (inProcessFileDownloadUris.contains(pendingKey)) {
                    return@forEach
                }

                val deletedRows = contentResolver.delete(
                    uri,
                    null,
                    null
                )

                if (deletedRows <= 0) {
                    logDiagnosticError(
                        "File download recovery: unable to delete pending entry"
                    )
                }
            }

        } catch (e: Exception) {
            logDiagnosticError(
                "File download recovery: ${e.javaClass.simpleName}"
            )
        }
    }

    private fun setupDownloadListener() {
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->

            if (url.startsWith("blob:", ignoreCase = true)) {

                if (url.startsWith("blob:null/", ignoreCase = true)) {
                    // Always try the bridge path, regardless of MIME type.
                    // If the Blob is inaccessible (sandboxed environment), JavaScript sends
                    // 'unsupported' and the corresponding message is displayed by the native side.
                    val guessedFileName = URLUtil.guessFileName(
                        url,
                        contentDisposition,
                        mimetype
                    )

                    val fileName = sanitizeFileName(
                        if (
                            guessedFileName.endsWith(".bin", ignoreCase = true) &&
                            mimetype?.startsWith("image/") == true
                        ) {
                            "download-file.${imageExtensionFor(mimetype) ?: "png"}"
                        } else {
                            guessedFileName
                        }
                    )

                    val js = """
        window.downloadBlob(
            ${JSONObject.quote(url)},
            ${JSONObject.quote(fileName)},
            ${JSONObject.quote(mimetype ?: "application/octet-stream")}
        );
    """.trimIndent()

                    webView.evaluateJavascript(js, null)
                    return@setDownloadListener
                }

                val guessedFileName = URLUtil.guessFileName(
                    url,
                    contentDisposition,
                    mimetype
                )

                val extractedFileName =
                    extractDownloadFileName(contentDisposition)

                val fileName = sanitizeFileName(
                    extractedFileName ?: guessedFileName
                )

                val js = """
        window.downloadBlob(
            ${JSONObject.quote(url)},
            ${JSONObject.quote(fileName)},
            ${JSONObject.quote(mimetype)}
        );
    """.trimIndent()

                webView.evaluateJavascript(js, null)

                return@setDownloadListener
            }

            val downloadUri = runCatching {
                URL(url)
            }.getOrNull()

            val downloadHost = downloadUri?.host?.lowercase()
            val allowedHosts =
                aiServices[currentServiceIndex].allowedHosts.toList()

            if (
                downloadUri == null ||
                !downloadUri.protocol.equals("https", ignoreCase = true) ||
                downloadHost.isNullOrBlank() ||
                !hostMatches(downloadHost, allowedHosts)
            ) {
                showLongToast("Unauthorized download blocked.")
                return@setDownloadListener
            }

            val accepted = submitFileDownload(
                url,
                userAgent,
                contentDisposition,
                mimetype,
                allowedHosts
            )

            if (accepted) {
                showLongToast("Download queued.")
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(
            KEY_MIC_PERMISSION_IN_FLIGHT,
            micPermissionInFlight
        )
        outState.putBoolean(
            KEY_FILE_CHOOSER_IN_FLIGHT,
            fileChooserInFlight
        )
        webView.saveState(outState)
    }

    private class HeaderSpinnerAdapter(
        context: Context,
        items: List<String>
    ) : ArrayAdapter<String>(
        context,
        android.R.layout.simple_spinner_item,
        items
    ) {
        init {
            setDropDownViewResource(
                android.R.layout.simple_spinner_dropdown_item
            )
        }

        override fun getView(
            position: Int,
            convertView: View?,
            parent: ViewGroup
        ): View {
            return convertView ?: LayoutInflater
                .from(context)
                .inflate(R.layout.spinner_header, parent, false)
        }
    }

    private fun isHostAllowed(host: String): Boolean {
        val allowed = aiServices[currentServiceIndex].allowedHosts

        return allowed.any {
            host == it || host.endsWith(".$it")
        }
    }

    private fun isBridgeHostAllowed(host: String): Boolean {
        return aiServices[currentServiceIndex].bridgeHosts.any {
            host == it
        }
    }

    private inner class AllowlistWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean = handleUrl(request.url)

        override fun doUpdateVisitedHistory(
            view: WebView?,
            url: String?,
            isReload: Boolean
        ) {
            super.doUpdateVisitedHistory(view, url, isReload)
            updateBackNavigationState()
        }

        override fun onPageStarted(
            view: WebView?,
            url: String?,
            favicon: Bitmap?
        ) {
            super.onPageStarted(view, url, favicon)

            if (usesDocumentStartScript) return

            val uri = url?.toUri() ?: return
            val host = uri.host?.lowercase() ?: return

            if (uri.scheme == "https" && isBridgeHostAllowed(host)) {
                injectWebMessageBridgeScript()
            }
        }

        override fun onPageFinished(
            view: WebView?,
            url: String?
        ) {
            super.onPageFinished(view, url)

            updateBackNavigationState()

            val uri = url?.toUri() ?: return
            val host = uri.host?.lowercase() ?: return

            if (!usesDocumentStartScript &&
                uri.scheme == "https" &&
                isBridgeHostAllowed(host)
            ) {
                injectWebMessageBridgeScript()
            }
        }

        private fun handleUrl(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()

            if (scheme == "blob") {
                return false
            }

            if (
                scheme == "https" &&
                host != null &&
                isHostAllowed(host)
            ) {
                return false
            }

            if (scheme == "https" || scheme == "http") {
                openExternally(uri)
                return true
            }

            Toast.makeText(
                this@MainActivity,
                "Blocked: ${uri.scheme}",
                Toast.LENGTH_SHORT
            ).show()

            return true
        }
    }

    private inner class PopupWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean = handlePopupUrl(request.url)

        override fun onPageStarted(
            view: WebView?,
            url: String?,
            favicon: Bitmap?
        ) {
            super.onPageStarted(view, url, favicon)

            val uri = url?.toUri() ?: return

            if (uri.scheme != "about") {
                handlePopupUrl(uri)
            }
        }

        private fun handlePopupUrl(uri: Uri): Boolean {
            if (isPopupUrlAllowed(uri)) {
                return false
            }

            val scheme = uri.scheme?.lowercase()

            if (scheme == "https" || scheme == "http") {
                openExternally(uri)
            }

            popupWebView?.post { closePopupWindow() }

            return true
        }
    }

    override fun onPause() {
        super.onPause()

        if (::webView.isInitialized) {
            webView.onPause()
        }

        popupWebView?.onPause()
    }

    // ActivityResult callbacks always fire before onResume; clear orphaned flags
    // if no callback remains pending (e.g. cancelled external dialog or recreation).
    override fun onResume() {
        super.onResume()

        if (filePathCallback == null) {
            fileChooserInFlight = false
        }
        if (pendingPermissionRequest == null) {
            micPermissionInFlight = false
        }

        if (::webView.isInitialized) {
            webView.onResume()
        }

        popupWebView?.onResume()
    }

    override fun onDestroy() {

        // Cancel callback tied to the old WebView.
        // Preserve in-flight state across Activity recreation.
        cancelFileChooserCallbackFor()

        if (isFinishing) {
            fileChooserInFlight = false
        }

        // Deny pending microphone permission request.
        pendingPermissionRequest?.let { request ->
            runCatching {
                request.deny()
            }
        }
        pendingPermissionRequest = null

        // Close and destroy popup WebView.
        popupWebView?.let { destroyPopup(it) }
        popupDialog?.dismiss()
        popupDialog = null

        // Clean up the main WebView.
        if (::webView.isInitialized) {

            webView.stopLoading()

            if (WebViewFeature.isFeatureSupported(
                    WebViewFeature.WEB_MESSAGE_LISTENER
                )
            ) {
                runCatching {
                    WebViewCompat.removeWebMessageListener(
                        webView,
                        BRIDGE_OBJECT_NAME
                    )
                }
            }

            (webView.parent as? ViewGroup)?.removeView(webView)

            webView.destroy()
        }

        // Clean up any active blob transfer on the worker thread
        // before shutting down, coordinated with recreated instances.
        val blobCleanupLatch = java.util.concurrent.CountDownLatch(1)
        val previousBlobCleanupLatch: java.util.concurrent.CountDownLatch?
        synchronized(blobCleanupTrackingLock) {
            previousBlobCleanupLatch = pendingBlobCleanupLatch
            pendingBlobCleanupLatch = blobCleanupLatch
        }

        pendingBlobAbortIds.clear()
        blobExecutor.queue.clear()

        var cleanupQueued = false
        if (!blobExecutor.isShutdown) {
            try {
                blobExecutor.execute {
                    try {
                        runCatching {
                            previousBlobCleanupLatch?.await(5, TimeUnit.SECONDS)
                        }
                        abortActiveBlobTransfer()
                    } finally {
                        synchronized(blobCleanupTrackingLock) {
                            if (pendingBlobCleanupLatch === blobCleanupLatch) {
                                pendingBlobCleanupLatch = null
                            }
                        }
                        blobCleanupLatch.countDown()
                    }
                }
                cleanupQueued = true
            } catch (_: RejectedExecutionException) {
            }
        }

        blobExecutor.shutdown()

        if (!cleanupQueued) {
            synchronized(blobCleanupTrackingLock) {
                if (pendingBlobCleanupLatch === blobCleanupLatch) {
                    pendingBlobCleanupLatch = null
                }
            }
            blobCleanupLatch.countDown()
        }

        // Cancel active and queued image downloads.
        cancelImageDownloads()

        // Cancel active and queued regular file downloads.
        cancelFileDownloads()

        super.onDestroy()
    }
}
