package com.aurexstudios.spinthebottle

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ValueCallback
import android.webkit.JsPromptResult
import android.webkit.PermissionRequest
import android.widget.EditText
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val gameHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .build()
    @Volatile private var gameSocket: WebSocket? = null
    private var pendingApkUrl: String? = null
    private var activeDownloadId: Long = -1L
    private var receiverRegistered = false
    private var profilePhotoCallback: ValueCallback<Array<Uri>>? = null
    private val profilePhotoRequestCode = 2407
    private val voicePermissionRequestCode = 2410
    private var pendingVoicePermissionRequest: PermissionRequest? = null

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) != activeDownloadId) return
            installDownloadedUpdate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(8, 13, 25)
        window.navigationBarColor = android.graphics.Color.rgb(5, 8, 17)
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(5, 8, 17))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    val permissionRequest = request ?: return
                    runOnUiThread {
                        val trustedOrigin = permissionRequest.origin.toString().startsWith("file:///android_asset")
                        val wantsAudio = permissionRequest.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        if (!trustedOrigin || !wantsAudio) {
                            permissionRequest.deny()
                            return@runOnUiThread
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                        ) {
                            pendingVoicePermissionRequest?.deny()
                            pendingVoicePermissionRequest = permissionRequest
                            this@MainActivity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), voicePermissionRequestCode)
                        } else {
                            permissionRequest.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        }
                    }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                    if (pendingVoicePermissionRequest === request) pendingVoicePermissionRequest = null
                }
                override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                    val input = EditText(this@MainActivity).apply {
                        setSingleLine(true)
                        setText(defaultValue.orEmpty())
                        setSelection(text.length)
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(message ?: "Edit player name")
                        .setView(input)
                        .setPositiveButton("SAVE") { _, _ -> result?.confirm(input.text.toString()) }
                        .setNegativeButton("CANCEL") { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onShowFileChooser(
                    view: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.profilePhotoCallback?.onReceiveValue(null)
                    this@MainActivity.profilePhotoCallback = filePathCallback
                    return try {
                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                        }
                        startActivityForResult(Intent.createChooser(intent, "Choose profile photo"), profilePhotoRequestCode)
                        true
                    } catch (_: Exception) {
                        this@MainActivity.profilePhotoCallback?.onReceiveValue(null)
                        this@MainActivity.profilePhotoCallback = null
                        false
                    }
                }
            }
            addJavascriptInterface(AndroidGameBridge(), "AndroidGameBridge")
            overScrollMode = View.OVER_SCROLL_NEVER
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
        registerDownloadReceiver()
        checkForUpdate()
    }

    private fun isSupportedPlayerPhoto(photo: String): Boolean {
        if (photo.startsWith("data:image/") && photo.length <= 180000) return true
        return Regex(
            "^https://[A-Za-z0-9-]+\\.supabase\\.co/storage/v1/object/public/player-photos/.+\\.(?:jpg|jpeg|png|webp)(?:\\?.*)?$",
            RegexOption.IGNORE_CASE
        ).matches(photo) && photo.length <= 2048
    }

    private inner class AndroidGameBridge {
        @JavascriptInterface
        fun getGameServerWsUrl(): String = BuildConfig.GAME_SERVER_URL

        @JavascriptInterface
        fun getPersistentDeviceId(): String = Settings.Secure.getString(this@MainActivity.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()

        @JavascriptInterface
        fun connectGame(playerId: String, playerName: String, guestToken: String, roomId: String, photo: String): Boolean =
            connectGameWithInvite(playerId, playerName, guestToken, roomId, photo, "")

        @JavascriptInterface
        fun connectGameWithInvite(playerId: String, playerName: String, guestToken: String, roomId: String, photo: String, invitationToken: String): Boolean =
            connectGameInternal(playerId, playerName, guestToken, roomId, photo, invitationToken, "")

        @JavascriptInterface
        fun connectGameMode(playerId: String, playerName: String, guestToken: String, roomId: String, photo: String, gameMode: String): Boolean =
            connectGameInternal(playerId, playerName, guestToken, roomId, photo, "", gameMode)

        private fun connectGameInternal(playerId: String, playerName: String, guestToken: String, roomId: String, photo: String, invitationToken: String, gameMode: String): Boolean {
            val endpoint = BuildConfig.GAME_SERVER_URL.trim()
            if (!endpoint.startsWith("wss://") && !endpoint.startsWith("ws://")) {
                notifyGameStatus("GAME_SERVER_URL nuk është konfiguruar.")
                return false
            }
            return try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("Origin", BuildConfig.GAME_SERVER_ORIGIN)
                    .build()
                gameSocket?.cancel()
                gameSocket = gameHttpClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        notifyGameStatus("Lidhja me serverin u hap.")
                        val join = JSONObject()
                            .put("type", "join")
                            .put("playerId", playerId)
                            .put("playerName", playerName.take(32))
                            .put("capacity", 6)
                            .put("guestToken", guestToken)
                        if (isSupportedPlayerPhoto(photo)) join.put("photo", photo)
                        if (invitationToken.length in 32..128) join.put("invitationToken", invitationToken)
                        if (gameMode in setOf("TRUTH_OR_DARE", "TRUTH", "DARE", "MYSTERY", "SPECIAL_SPIN", "SURPRISE")) join.put("gameMode", gameMode)
                        val requestedRoomId = roomId.trim()
                        if (requestedRoomId.isNotEmpty()) {
                            try {
                                join.put("roomId", UUID.fromString(requestedRoomId).toString())
                            } catch (_: IllegalArgumentException) {
                                notifyGameStatus("ID e tavolinës nuk është UUID i vlefshëm.")
                                webSocket.close(1000, "Invalid room ID")
                                return
                            }
                        }
                        webSocket.send(join.toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        runOnUiThread {
                            if (::webView.isInitialized) {
                                webView.evaluateJavascript(
                                    "window.onAndroidGameMessage && window.onAndroidGameMessage(${JSONObject.quote(text)})",
                                    null
                                )
                            }
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (gameSocket === webSocket) {
                            gameSocket = null
                            notifyGameStatus("Lidhja me serverin u mbyll: $reason")
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                        if (gameSocket === webSocket) {
                            gameSocket = null
                            notifyGameStatus("Lidhja multiplayer dështoi: ${error.javaClass.simpleName}: ${error.message ?: "pa detaje"}" + (response?.let { " · HTTP ${it.code} ${it.message}" } ?: ""))
                        }
                    }
                })
                true
            } catch (error: Exception) {
                notifyGameStatus("Gabim në lidhjen multiplayer: ${error.message ?: "gabim"}")
                false
            }
        }

        @JavascriptInterface
        fun sendGameMessage(message: String): Boolean {
            return gameSocket?.send(message) == true
        }

        @JavascriptInterface
        fun closeGameSocket(): Boolean {
            val socket = gameSocket ?: return false
            gameSocket = null
            return socket.close(1000, "Player left")
        }

        private fun notifyGameStatus(message: String) {
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "window.onAndroidGameStatus && window.onAndroidGameStatus(${JSONObject.quote(message)})",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun getPublicRooms(): String {
            var connection: HttpURLConnection? = null
            return try {
                val websocketUrl = BuildConfig.GAME_SERVER_URL.trim()
                if (!websocketUrl.startsWith("wss://") && !websocketUrl.startsWith("ws://")) {
                    throw IllegalStateException("GAME_SERVER_URL nuk është konfiguruar.")
                }
                val httpBase = websocketUrl
                    .replaceFirst(Regex("^wss://"), "https://")
                    .replaceFirst(Regex("^ws://"), "http://")
                    .removeSuffix("/ws")
                    .trimEnd('/')
                connection = (URL("$httpBase/api/public/rooms").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    setRequestProperty("Origin", BuildConfig.GAME_SERVER_ORIGIN)
                    setRequestProperty("Accept", "application/json")
                }
                val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: JSONObject().put("error", "Serveri nuk ktheu përgjigje.").toString()
            } catch (error: Exception) {
                JSONObject().put("error", error.message ?: "Nuk u mor lista e tavolinave.").toString()
            } finally {
                connection?.disconnect()
            }
        }

        @JavascriptInterface
        fun copyText(value: String): Boolean {
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AUREX invitation", value.take(2048)))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun socialApi(method: String, path: String, body: String, guestToken: String): String {
            var connection: HttpURLConnection? = null
            return try {
                val verb = method.uppercase()
                if (verb !in setOf("GET", "POST", "PATCH", "DELETE")) throw IllegalArgumentException("Social API method not allowed.")
                if (!path.startsWith("/api/") || path.contains("..") || path.contains("\\u0000")) throw IllegalArgumentException("Social API path is invalid.")
                if (guestToken.isBlank() || guestToken.length > 256) throw IllegalArgumentException("Session token is invalid.")
                val websocketUrl = BuildConfig.GAME_SERVER_URL.trim()
                if (!websocketUrl.startsWith("wss://") && !websocketUrl.startsWith("ws://")) throw IllegalStateException("GAME_SERVER_URL nuk është konfiguruar.")
                val httpBase = websocketUrl.replaceFirst(Regex("^wss://"), "https://").replaceFirst(Regex("^ws://"), "http://").removeSuffix("/ws").trimEnd('/')
                connection = (URL(httpBase + path).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 10000
                    requestMethod = verb
                    setRequestProperty("Origin", BuildConfig.GAME_SERVER_ORIGIN)
                    setRequestProperty("Authorization", "Bearer $guestToken")
                    setRequestProperty("Accept", "application/json")
                    if (verb == "POST" || verb == "PATCH") {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                }
                if (verb == "POST" || verb == "PATCH") {
                    connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body.take(16000)) }
                }
                val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: JSONObject().put("error", "Serveri nuk ktheu përgjigje.").toString()
            } catch (error: Exception) {
                JSONObject().put("error", error.message ?: "Social API request failed.").toString()
            } finally {
                connection?.disconnect()
            }
        }

        @JavascriptInterface
        fun createGuestSession(playerName: String, guestToken: String, deviceId: String): String {
            var connection: HttpURLConnection? = null
            return try {
                val websocketUrl = BuildConfig.GAME_SERVER_URL.trim()
                if (!websocketUrl.startsWith("wss://") && !websocketUrl.startsWith("ws://")) {
                    throw IllegalStateException("GAME_SERVER_URL nuk është konfiguruar.")
                }
                val httpBase = websocketUrl
                    .replaceFirst(Regex("^wss://"), "https://")
                    .replaceFirst(Regex("^ws://"), "http://")
                    .removeSuffix("/ws")
                    .trimEnd('/')
                connection = (URL("$httpBase/api/guest/session")
                    .openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12000
                    readTimeout = 12000
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }
                val body = JSONObject()
                    .put("playerName", playerName.take(32))
                    .put("guestToken", guestToken)
                    .put("deviceId", deviceId)
                    .toString()
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body) }
                val stream = if (connection.responseCode in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: JSONObject().put("error", "Serveri nuk ktheu përgjigje.").toString()
            } catch (error: Exception) {
                JSONObject().put(
                    "error",
                    error.message ?: "Nuk u lidh dot me serverin multiplayer."
                ).toString()
            } finally {
                connection?.disconnect()
            }
        }

        @JavascriptInterface
        fun saveGuestProfile(playerName: String, avatarId: Int, photo: String, guestToken: String): String {
            var connection: HttpURLConnection? = null
            return try {
                val websocketUrl = BuildConfig.GAME_SERVER_URL.trim()
                if (!websocketUrl.startsWith("wss://") && !websocketUrl.startsWith("ws://")) {
                    throw IllegalStateException("GAME_SERVER_URL nuk është konfiguruar.")
                }
                val httpBase = websocketUrl
                    .replaceFirst(Regex("^wss://"), "https://")
                    .replaceFirst(Regex("^ws://"), "http://")
                    .removeSuffix("/ws")
                    .trimEnd('/')
                connection = (URL("$httpBase/api/guest/profile").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12000
                    readTimeout = 12000
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }
                val body = JSONObject()
                    .put("name", playerName.take(32))
                    .put("avatarId", avatarId)
                    .put("photo", if (isSupportedPlayerPhoto(photo)) photo else JSONObject.NULL)
                    .put("guestToken", guestToken)
                    .toString()
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body) }
                val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: JSONObject().put("error", "Serveri nuk ktheu përgjigje.").toString()
            } catch (error: Exception) {
                JSONObject().put("error", error.message ?: "Profili nuk u ruajt në databazë.").toString()
            } finally {
                connection?.disconnect()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == voicePermissionRequestCode) {
            val request = pendingVoicePermissionRequest
            pendingVoicePermissionRequest = null
            if (request != null) {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    request.deny()
                }
            }
        }
    }

    @Deprecated("Deprecated by Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == profilePhotoRequestCode) {
            val result = if (resultCode == Activity.RESULT_OK) data?.data?.let { arrayOf(it) } else null
            profilePhotoCallback?.onReceiveValue(result)
            profilePhotoCallback = null
        }
    }

    private fun registerDownloadReceiver() {
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(downloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(downloadReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun checkForUpdate() {
        updateExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("https://github.com/auyoupdate0898/android-spin-the-bottle/releases/latest/download/latest.json")
                    .openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    setRequestProperty("Cache-Control", "no-cache")
                }
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@execute
                val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                val latestCode = json.optInt("versionCode", 0)
                val latestName = json.optString("versionName")
                val apkUrl = json.optString("downloadUrl")
                if (latestCode > BuildConfig.VERSION_CODE && apkUrl.startsWith("https://")) {
                    runOnUiThread { showUpdateDialog(latestName, apkUrl) }
                }
            } catch (_: Exception) {
                // Update checks are optional; the game remains available offline.
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun showUpdateDialog(versionName: String, apkUrl: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Përditësim i ri")
            .setMessage("Spin the Bottle version $versionName është gati. Dëshiron ta shkarkosh?")
            .setNegativeButton("Më vonë", null)
            .setPositiveButton("Përditëso") { _, _ ->
                pendingApkUrl = apkUrl
                beginUpdateDownload()
            }
            .show()
    }

    private fun beginUpdateDownload() {
        val url = pendingApkUrl ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Lejo instalimin e aplikacioneve për të vazhduar.", Toast.LENGTH_LONG).show()
            val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            startActivity(settingsIntent)
            return
        }
        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("Spin the Bottle – përditësim")
                .setDescription("Po shkarkohet versioni i ri")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Spin-the-Bottle-update.apk")
            activeDownloadId = (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "Shkarkimi filloi.", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Nuk u shkarkua dot përditësimi.", Toast.LENGTH_LONG).show()
        }
    }

    private fun installDownloadedUpdate() {
        val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val uri = manager.getUriForDownloadedFile(activeDownloadId)
        if (uri == null) {
            Toast.makeText(this, "Shkarkimi dështoi. Provo përsëri.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(installIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "Hap APK-në e shkarkuar nga njoftimet ose Downloads.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingApkUrl != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.canRequestPackageInstalls() && activeDownloadId == -1L
        ) {
            beginUpdateDownload()
        }
    }

    @Deprecated("Deprecated by Android")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        pendingVoicePermissionRequest?.deny()
        pendingVoicePermissionRequest = null
        if (receiverRegistered) unregisterReceiver(downloadReceiver)
        updateExecutor.shutdownNow()
        gameSocket?.close(1000, "Activity destroyed")
        gameSocket = null
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
