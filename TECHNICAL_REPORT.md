# AI Hub Android — Technical & Security Architecture Report

**Package:** `io.github.simintzisxaris.aihub`  
**Version:** `1.0.0` (`versionCode = 1`)  
**Platform:** Android (`minSdk = 29`, `compileSdk = 37`, `targetSdk = 37`, Java 11)  
**License:** Apache License 2.0  

---

## 1. Purpose and Scope

AI Hub is a privacy-focused native Android client for accessing four web-based AI platforms—**DeepSeek**, **ChatGPT**, **Claude**, and **Gemini**—within a hardened, single-activity `WebView` container. Rather than acting as a minimal browser wrapper, the application implements native Android integration for isolated browsing state, origin-scoped JavaScript bridging, anti-cookie-leak HTTPS downloads, MediaStore Scoped Storage publishing, multi-file upload handling, and runtime microphone permission gating.

---

## 2. Technology Stack & Dependencies

- **Language & Build:** Kotlin, Gradle Wrapper `9.9.1`, Android Gradle Plugin `9.5.3`
- **Core Libraries:**
  - `androidx.webkit:webkit:1.18.0` (`WebMessageListener`, `addDocumentStartJavaScript`, Safe Browsing compat)
  - `androidx.activity:activity-ktx:1.13.0` (`ActivityResultContracts`, `OnBackPressedCallback`)
  - `androidx.appcompat:appcompat:1.8.0`
  - `androidx.core:core-ktx:1.19.1` (`WindowCompat`, `WindowInsetsCompat`, `WindowInsetsControllerCompat`)
  - `com.google.android.material:material:1.14.0`
  - `androidx.constraintlayout:constraintlayout:2.2.2`
- **Proprietary / Telemetry Libraries:** None. Zero analytics, crash-reporting SDKs, or advertising libraries are included.
- **Reproducible / F-Droid Build Configuration:** `dependenciesInfo { includeInApk = false; includeInBundle = false }` is configured in `app/build.gradle.kts` to omit Google Play encrypted dependency metadata blocks from release artifacts.

---

## 3. Native User Interface & Interactive Controls

`MainActivity` uses a vertical `LinearLayout` (`activity_main.xml`) pairing a compact native top toolbar with a full-height `WebView` (`layout_weight = 1`, `importantForAutofill = "no"`).

### 3.1 Top Toolbar Controls
1. **Service Selector (`serviceSpinner`, `Spinner`):**
   - Populated via `HeaderSpinnerAdapter` (`spinner_header.xml` icon header + standard dropdown items for **DeepSeek**, **ChatGPT**, **Claude**, and **Gemini**).
   - Persists the active selection in private `SharedPreferences` (`KEY_LAST_SERVICE`).
   - Selecting a different service calls `switchToService(index)`, which atomically increments `bridgeGeneration`, clears queued blob tasks and pending aborts, schedules cancellation of any active blob transfer, closes any open popup dialog, clears `WebView` back/forward history (`webView.clearHistory()`), and loads the target service URL.
2. **Status Bar Contrast Toggle (`btnStatusBar`, `ImageButton`):**
   - Toggles `lightStatusBar` and updates `WindowInsetsControllerCompat.isAppearanceLightStatusBars` (while keeping status bars visible), allowing the user to adjust system status bar icon contrast against light or dark web themes.
3. **Page Reload (`refreshButton`, `ImageButton`):**
   - Calls `webView.reload()` to refresh the active page without disturbing cookies, storage, or service selection.
4. **Clear Browsing Data (`clearDataButton`, `ImageButton`):**
   - Prompts with a confirmation `AlertDialog` before executing `clearAllBrowsingData()`: closes any popup window, halts loading (`webView.stopLoading()`), clears `WebStorage`, WebView disk/RAM cache (`clearCache(true)`), form data, SSL preferences, navigation history, HTTP auth credentials (`WebViewDatabase.clearHttpAuthUsernamePassword()`), and all cookies (`CookieManager.removeAllCookies` + `flush()`), then reloads the active service URL.

### 3.2 Additional Native Interactions
- **Back Navigation (`OnBackPressedCallback`):** Dynamically tracks `webView.canGoBack()` (updated in `doUpdateVisitedHistory` and `onPageFinished`). When `canGoBack()` is `true`, Back navigates within the active service's history; otherwise, control is handed back to `onBackPressedDispatcher` (compatible with Android Predictive Back).
- **Long-Press Image Saving (`setupImageLongPress`):** Enabled for **Gemini**; inspects `webView.hitTestResult` for `IMAGE_TYPE` or `SRC_IMAGE_ANCHOR_TYPE`, prompts via a confirmation `AlertDialog` (`confirmSaveImage`), and routes `blob:`, `data:image/`, or `https://` image sources into the corresponding download pipeline.

---

## 4. Process, Storage & WebView Security Model

### 4.1 Process & Data Isolation
- `MainActivity` runs in a dedicated private application process (`android:process=":isolated_browser"` in `AndroidManifest.xml`).
- `WebView.setDataDirectorySuffix("isolated_browser")` is executed in `onCreate()` before `WebView.setWebContentsDebuggingEnabled(...)` and before any `WebView` inflation, ensuring isolated WebView storage initialization without `IllegalStateException`.
- `android:allowBackup="false"` and `android:usesCleartextTraffic="false"` are enforced at the manifest level.
- Remote WebView debugging (`setWebContentsDebuggingEnabled`) is enabled **only** when `ApplicationInfo.FLAG_DEBUGGABLE` is set (`false` in release builds).

### 4.2 WebView Hardening
Configured identically for the primary `WebView` and modal popup `WebView`:
- `allowFileAccess = false`, `allowContentAccess = false`, `allowFileAccessFromFileURLs = false`, `allowUniversalAccessFromFileURLs = false`
- `mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW`
- `setGeolocationEnabled(false)`
- `CookieManager.setAcceptThirdPartyCookies(..., false)`
- `javaScriptCanOpenWindowsAutomatically = false`
- `WebSettingsCompat.setSafeBrowsingEnabled(..., true)` (when supported by the WebView)
- `savePassword = false`, `saveFormData = false` (plus `clearFormData()`)
- No `addJavascriptInterface` is used anywhere in the codebase.

### 4.3 Trust Boundaries & Navigation Policy
Each `AiService` entry defines three separated host lists:
1. **`allowedHosts`:** Controls internal HTTPS navigation, OAuth popup navigation, and HTTPS file downloads (matching exact host or subdomain suffix `.host`).
2. **`bridgeHosts`:** Strict **exact-match** FQDNs (`chat.deepseek.com`, `chatgpt.com`, `claude.ai`, `gemini.google.com`) permitted to inject the bridge script, communicate via `AIHubBridge`, and request microphone access.
3. **`imageHosts`:** Extra CDN hosts (`googleusercontent.com` for Gemini) permitted specifically for long-press HTTPS image downloads.

Non-allowlisted `http://` / `https://` URLs are delegated to an external browser via `Intent.ACTION_VIEW` (`CATEGORY_BROWSABLE`). Non-HTTP(S) schemes (except internal `blob:` handling) are blocked.

---

## 5. JavaScript Bridge Architecture (`AIHubBridge`)

- **Mechanism:** AndroidX `WebViewCompat.addWebMessageListener` (injected preferentially via `addDocumentStartJavaScript`, with fallback injection in `onPageStarted`/`onPageFinished`).
- **Validation:** Every incoming message is accepted **only** when:
  - `isMainFrame == true`
  - `sourceOrigin.scheme == "https"` and `sourceOrigin.port == -1`
  - `sourceOrigin.host` matches an exact `bridgeHosts` entry of the currently active service.
- **Concurrency & Generation Binding:**
  - Switching services (`switchToService`) increments `@Volatile bridgeGeneration` under `bridgeStateLock`, clears queued tasks and pending aborts, and schedules cleanup of any prior active transfer.
  - `start`, `chunk`, and `end` validate both transfer ID (`<= 64` chars) and `generation`.
  - `bridgeStateLock` is never held across MediaStore I/O.
- **Transfer Limits & Backpressure:**
  - Maximum Blob size: `512 MiB` (checked both from declared size and cumulative decoded byte count).
  - Chunk size: `512 KiB` binary (`MAX_BRIDGE_PAYLOAD_LENGTH` bounded prior to queueing).
  - Sequential chunk index verification (`nextIndex`) with per-chunk `ack:` / `fail:` backpressure and 30s JS timeout.
- **Sandboxed Gemini Workarounds:**
  - Tracks in-page `Blob` objects via `URL.createObjectURL` / `Blob` proxy because Android `DownloadListener` cannot natively fetch `blob:` URLs (especially sandboxed `blob:null/` downloads for generated images, PDFs, and code blocks).

---

## 6. Download Pipelines & MediaStore Integrity

All file writes use Android Scoped Storage (`MediaStore.Downloads`, `VOLUME_EXTERNAL_PRIMARY`) without legacy storage permissions.

### 6.1 App-Managed HTTPS Downloader (Anti-Cookie-Leak Design)
Android's `DownloadManager` was replaced by an app-managed `HttpURLConnection` downloader (`openFileDownloadConnection`) because `DownloadManager` can forward session cookies across HTTP redirects to third-party hosts:
- `instanceFollowRedirects = false` with manual redirect traversal (up to `3` hops).
- Every hop is validated for `https` and `allowedHosts` **before** opening the connection.
- Cookies are queried fresh from `CookieManager` for each validated hop's exact URL (`connectTimeout = 15s`, `readTimeout = 30s`, `512 MiB` limit).
- Incomplete downloads stage in `Download/.pending/` with `IS_PENDING = 1` and are atomically moved/published to `Download/` (`IS_PENDING = 0`) only upon full completion; failures delete the pending MediaStore row.

### 6.2 Blob & Image Download Pipelines
- **Executors:** Three isolated single-thread bounded `ThreadPoolExecutor`s (`AbortPolicy`) serialize MediaStore writes and prevent unbounded memory/task queues:
  - `blobExecutor` (queue capacity `8`)
  - `imageExecutor` (queue capacity `5`)
  - `fileDownloadExecutor` (queue capacity `3`)
- **Image Long-Press (Gemini):** Supports `https://` (max `50 MiB`, max 3 validated redirects, saved to `Download/AI Hub/`), `data:image/;base64` (max `70,000,000` chars, streamed directly via an `InputStream` over the `CharSequence` to avoid duplicating ~70 MB heap buffers, plus `OutOfMemoryError` protection), and `blob:` (routed through `AIHubBridge` to `Download/`).

### 6.3 Filename Sanitization, Collision Handling & MIME Resolution
- RFC 5987/6266 `filename*=` and `filename=` parsing (with non-backtracking regex `[^"\\]`), followed by `sanitizeFileName` (strips path separators, control characters, leading dots, enforces 150-char limit).
- `insertUniqueDownload` synchronizes under `downloadNameLock` to auto-number duplicates (`file.ext`, `file (1).ext`, ...) across `Download/` and `Download/.pending/`.
- For generic `text/plain` or `application/octet-stream` responses where the filename carries an explicit extension (e.g., `.py`, `.pdf`), MIME types are derived via `MimeTypeMap` (or omitted so MediaStore resolves by filename), preventing unwanted `.txt` or `.bin` suffixes.

---

## 7. Lifecycle, Android Integration & Edge Cases

- **Startup Recovery & Activity Recreation Coordination:**
  - `recoverPendingBlobTransfer()`, `recoverPendingImageDownloads()`, and `recoverPendingFileDownloads()` execute asynchronously on their respective single-thread executors in `onCreate()`, eliminating main-thread MediaStore I/O.
  - `onDestroy()` schedules active blob abort on `blobExecutor` before `shutdown()`, synchronized via `pendingBlobCleanupLatch` (`CountDownLatch`) so recreated Activity instances wait in the background for prior cleanup.
  - `inProcessFileDownloadUris` prevents a recreated instance's startup recovery from deleting an active or winding-down HTTPS download in the same process; image recovery scopes cleanup by excluding the current PID.
- **File Chooser (`onShowFileChooser`):** Extracts multi-file selections from `Intent.getClipData()` (which `FileChooserParams.parseResult()` omits) with fallback for single-file selections and cancellation.
- **Permissions & State Guards:** `RECORD_AUDIO` is requested only for `RESOURCE_AUDIO_CAPTURE` from exact `bridgeHosts` over HTTPS. `MODIFY_AUDIO_SETTINGS` is declared because Chromium's WebRTC `AudioManagerAndroid` stack requires it alongside `RECORD_AUDIO`. Orphaned `fileChooserInFlight` / `micPermissionInFlight` flags are safely cleared in `onPermissionRequestCanceled()` and `onResume()` when no callback remains pending.
- **Edge-to-Edge & Keyboard (IME):** `WindowCompat.setDecorFitsSystemWindows(window, false)` paired with `android:windowSoftInputMode="adjustResize"` and `WindowInsetsCompat.Type.systemBars() or displayCutout() or ime()` resizes the `WebView` cleanly above the soft keyboard from Android 10 through Android 17.
- **Popup WebView:** Supports a single non-nested modal `AlertDialog` `WebView` (for OAuth flows) with matching security settings, Safe Browsing, allowlisted HTTPS enforcement, and synchronous teardown in `onDestroy()`.

---

## 8. Privacy, Diagnostics & Known Trade-Offs

### 8.1 Privacy & User Data Clearing
- One-tap **Clear Browsing Data** (`clearAllBrowsingData`) closes popups, stops loading, wipes `WebStorage`, WebView cache, form data, SSL preferences, navigation history, HTTP auth credentials, and all cookies (`removeAllCookies` + `flush()`).
- Diagnostic logging (`Download/AI Hub/AIHub-errors.txt`, max `256 KiB`) records only app version, Android OS/API version, WebView package/version, timestamp, and error category / exception class name—never URLs, cookies, or user prompts.

### 8.2 Intentional Design Trade-Offs
- **Foreground-Bound Downloads:** Downloads intentionally run within the `MainActivity` lifecycle without a foreground service or persistent notification; active transfers cancel cleanly on `onDestroy()`.
- **External Service Dependency (`NonFreeNet`):** Because DeepSeek, ChatGPT, Claude, and Gemini are proprietary cloud services requiring accounts on external servers, F-Droid distribution requires the `NonFreeNet` Anti-Feature classification.
