package net.kuafuai.andee.net

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import net.kuafuai.andee.BuildConfig
import net.kuafuai.andee.config.BrainConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** All task state is handled on the service's main thread. */
internal class RedbookTaskClient(
    private val context: Context,
    private val ui: Handler,
    endpoint: String,
    key: String,
    private val onModel: (BrainConfig) -> Unit,
    private val acceptBlocker: () -> String?,
    private val execute: (Long, String, Int?, Boolean, Boolean, (String, String?, String?) -> Unit) -> Unit,
    private val onLink: (Link) -> Unit = {},
) {
    /** The client↔server link, as the card's link key reads it. Main thread only. */
    enum class Link { OFF, CONNECTING, ONLINE, RETRYING, OFFLINE }

    var link: Link = Link.OFF
        private set

    private fun setLink(l: Link) {
        link = l
        ui.post { onLink(l) }
    }
    private val request = Request.Builder().url(endpoint).header("Authorization", "Bearer $key").apply {
        if (Build.VERSION.SDK_INT >= 29) header("X-Andee-Publish", "2")
    }.build()
    private data class Offer(
        val id: Long,
        val prompt: String,
        val publish: JSONObject?,
        val commentReply: Boolean,
        val maxSteps: Int?,
        val receivedAtMs: Long,
    )
    // A saved result belongs only to the same endpoint and credential.
    private val state = context.getSharedPreferences("redbook_task_state", Context.MODE_PRIVATE)
    private val journal = bindingId(endpoint, key)
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private var socket: WebSocket? = null
    private var closed = false
    private var retryDelay = 1_000L
    private var modelReady = false
    private var offered: Offer? = null
    private var accepted = false
    private var acceptedAtMs = 0L
    private var lastAcceptBlocker: String? = null
    private var running = 0L

    private val retryOffer = Runnable { tryAccept() }
    private val reconnect = Runnable { connect() }

    fun connect() {
        if (closed || socket != null) return
        debugLog("Connecting to ${request.url.host}:${request.url.port}${request.url.encodedPath}, publishSupported=${Build.VERSION.SDK_INT >= 29}")
        setLink(Link.CONNECTING)
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                debugLog("WebSocket opened, HTTP ${response.code}")
                ui.post { if (socket === webSocket) setLink(Link.ONLINE) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                ui.post {
                    if (socket === webSocket) {
                        val message = runCatching { JSONObject(text) }.getOrNull()
                        if (message != null) receive(message)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                debugLog("WebSocket closed, code=$code")
                ui.post { disconnected(webSocket, retry = code != 1008 && code != 1000) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                debugLog("WebSocket failed, HTTP=${response?.code}, error=${t.javaClass.simpleName}")
                ui.post { disconnected(webSocket, retry = response?.code !in listOf(401, 403)) }
            }
        })
    }

    fun close() {
        closed = true
        socket?.cancel()
        socket = null
        ui.removeCallbacks(reconnect)
        ui.removeCallbacks(retryOffer)
        setLink(Link.OFF)
        http.dispatcher.executorService.shutdown()
    }

    /**
     * The link key's tap: reconnect now instead of waiting out the backoff.
     * Also the way back from [Link.OFFLINE], where no retry was ever scheduled
     * (the server rejected the credential) — the user may have fixed it.
     */
    fun reconnectNow() {
        if (closed) return
        ui.removeCallbacks(reconnect)
        ui.removeCallbacks(retryOffer)
        retryDelay = 1_000L
        val old = socket
        socket = null
        modelReady = false
        offered = null
        accepted = false
        old?.cancel()
        connect()
    }

    private fun disconnected(webSocket: WebSocket, retry: Boolean) {
        if (socket !== webSocket) return
        socket = null
        modelReady = false
        offered = null
        accepted = false
        ui.removeCallbacks(retryOffer)
        setLink(if (retry) Link.RETRYING else Link.OFFLINE)
        if (!closed && retry) {
            ui.postDelayed(reconnect, retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(30_000L)
        }
    }

    private fun receive(message: JSONObject) {
        val id = message.optLong("taskId")
        val type = message.optString("type")
        debugLog("Received ${type.takeIf { it in setOf("ready", "task", "start", "cancelled", "finished", "error") } ?: "other"}, taskId=$id")
        when (type) {
            "ready" -> {
                retryDelay = 1_000L
                val model = parseModel(message)
                modelReady = model != null
                if (model != null) {
                    cacheModel(context, journal, model)
                    onModel(model)
                }
                val serverRunning = message.optLong("runningTaskId")
                debugLog("Device ready, accountId=${message.optLong("accountId")}, modelReady=$modelReady, runningTaskId=$serverRunning")
                val saved = savedResult()
                if (saved != null) send(saved)
                if (serverRunning > 0 && running != serverRunning && saved?.optLong("taskId") != serverRunning) {
                    complete(serverRunning, "UNKNOWN", null, "DEVICE_RESULT_UNKNOWN")
                }
            }
            "task" -> if (id > 0 && running == 0L) {
                offered = Offer(
                    id, message.optString("prompt"), message.optJSONObject("publish"),
                    message.optBoolean("commentReply"), message.optInt("maxSteps").takeIf { it in 1..200 },
                    SystemClock.elapsedRealtime(),
                )
                accepted = false
                lastAcceptBlocker = null
                debugLog("Task offered, taskId=$id, publish=${offered?.publish != null}")
                if (!modelReady) debugLog("Task $id cannot be accepted because model config is unavailable")
                tryAccept()
            }
            "cancelled" -> if (offered?.id == id) {
                offered = null
                accepted = false
                ui.removeCallbacks(retryOffer)
            }
            "start" -> {
                val task = offered ?: return
                if (id != task.id || !accepted || running != 0L) return
                offered = null
                accepted = false
                running = id
                debugLog("Starting taskId=$id, acceptToStartMs=${SystemClock.elapsedRealtime() - acceptedAtMs}")
                val publish = task.publish
                if (publish == null) {
                    execute(id, task.prompt, task.maxSteps, false, task.commentReply) { status, result, errorCode ->
                        ui.post { complete(id, status, result, errorCode, extendedResult = task.commentReply) }
                    }
                } else if (task.prompt.isBlank()) {
                    complete(id, "FAILED", null, "MISSING_PUBLISH_PROMPT")
                } else {
                    preparePublish(id, task.prompt, publish)
                }
            }
            "finished" -> if (savedResult()?.optLong("taskId") == id) {
                state.edit().remove(journal).commit()
            }
        }
    }

    private fun preparePublish(id: Long, prompt: String, publish: JSONObject) {
        http.dispatcher.executorService.execute {
            val resolver = context.contentResolver
            val images = mutableListOf<android.net.Uri>()
            var stage = "read_payload"
            var imageIndex = -1
            val prepared = runCatching {
                val attachments = publish.getJSONArray("images")
                check(attachments.length() > 0)
                for (index in 0 until attachments.length()) {
                    imageIndex = index
                    stage = "read_payload"
                    val attachment = attachments.getJSONObject(index)
                    val name = attachment.getString("name")
                    check(name == "redbook-$id-${index + 1}.jpg")
                    stage = "validate_https_url"
                    val url = attachment.getString("url").toHttpUrlOrNull()
                        ?.takeIf { it.isHttps } ?: error("Invalid publish image URL")
                    stage = "download"
                    val bytes = http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (!response.isSuccessful) {
                            debugLog("Publish image download failed, taskId=$id, imageIndex=$index, HTTP=${response.code}")
                            error("Publish image download failed")
                        }
                        val source = checkNotNull(response.body).source()
                        val limit = MAX_PUBLISH_IMAGE_BYTES
                        stage = "check_size_limit"
                        check(!source.request(limit + 1))
                        stage = "read_image_bytes"
                        source.readByteArray()
                    }
                    stage = "decode_image"
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    check(options.outWidth > 0 && options.outHeight > 0)
                    val longestSide = maxOf(options.outWidth, options.outHeight)
                    options.inSampleSize = 1
                    while (longestSide / options.inSampleSize > MAX_PUBLISH_IMAGE_EDGE) {
                        options.inSampleSize *= 2
                    }
                    options.inJustDecodeBounds = false
                    val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
                    try {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Andee")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        stage = "insert_media_store"
                        val image = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
                        images.add(image)
                        stage = "write_jpeg"
                        checkNotNull(resolver.openOutputStream(image)).use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output))
                        }
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        stage = "finalize_media_store"
                        check(resolver.update(image, values, null, null) == 1)
                        stage = "verify_media_store"
                        val columns = arrayOf(
                            MediaStore.Images.Media.DISPLAY_NAME,
                            MediaStore.Images.Media.RELATIVE_PATH,
                            MediaStore.Images.Media.IS_PENDING,
                            MediaStore.Images.Media.SIZE,
                        )
                        resolver.query(image, columns, null, null, null).use { row ->
                            check(row != null && row.moveToFirst())
                            check(row.getString(0) == name && row.getString(1) == "Pictures/Andee/")
                            check(row.getInt(2) == 0 && row.getLong(3) > 0)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            }.onFailure {
                debugLog("Publish image preparation failed, taskId=$id, imageIndex=$imageIndex, stage=$stage, error=${it.javaClass.simpleName}")
            }.isSuccess
            ui.post {
                if (closed || !prepared) {
                    images.forEach { runCatching { resolver.delete(it, null, null) } }
                    if (!closed) complete(id, "FAILED", null, "IMAGE_PREPARATION_FAILED")
                } else {
                    val verifiedPrompt = """
                        手机端已核对 Pictures/Andee 内本次任务的 ${images.size} 张图片的文件名、顺序和入库状态。
                        若 Andee 相册可见图片数量完全一致且顺序可确认，直接选图。配图已在任务下发前审核，无需比较图片和文案内容。
                        若相册中无法唯一匹配本次素材，则停止发布并报告。
                    """.trimIndent()
                    execute(id, "$verifiedPrompt\n\n$prompt", PUBLISH_MAX_STEPS, true, false) { status, result, errorCode ->
                        ui.post {
                            images.forEach { runCatching { resolver.delete(it, null, null) } }
                            complete(id, status, result, errorCode)
                        }
                    }
                }
            }
        }
    }

    private fun tryAccept() {
        val task = offered ?: return
        if (!modelReady || accepted || running != 0L) return
        val blocker = acceptBlocker()
        if (blocker == null) {
            acceptedAtMs = SystemClock.elapsedRealtime()
            accepted = send(JSONObject().put("type", "accept").put("taskId", task.id))
            if (accepted) debugLog("Accepted taskId=${task.id}, receiptToAcceptMs=${acceptedAtMs - task.receivedAtMs}")
        } else {
            if (blocker != lastAcceptBlocker) {
                debugLog("Waiting to accept taskId=${task.id}, reason=$blocker")
                lastAcceptBlocker = blocker
            }
            // Retry only local readiness for this already-pushed task.
            ui.removeCallbacks(retryOffer)
            ui.postDelayed(retryOffer, 500)
        }
    }

    private fun complete(id: Long, status: String, result: String?, errorCode: String?, extendedResult: Boolean = false) {
        if (running == id) running = 0L
        debugLog("Task execution finished, taskId=$id, status=$status")
        val resultText = result.orEmpty()
        val limit = if (extendedResult) 16_000 else 4_000
        val truncated = extendedResult && resultText.length > limit
        val summary = if (truncated) "评论任务回执超过长度限制" else resultText.take(limit)
        val reportedStatus = if (truncated) "FAILED" else status
        val frame = JSONObject().put("type", "finish").put("taskId", id)
            .put("status", reportedStatus).put("result", summary)
            .put("error_code", if (truncated) "RESULT_TOO_LARGE" else errorCode ?: JSONObject.NULL)
        state.edit().putString(journal, frame.toString()).commit()
        send(frame)
    }

    private fun savedResult(): JSONObject? = state.getString(journal, null)?.let { JSONObject(it) }

    private fun send(frame: JSONObject): Boolean {
        val queued = socket?.send(frame.toString()) == true
        debugLog("Sending ${frame.optString("type")}, taskId=${frame.optLong("taskId")}, queued=$queued")
        return queued
    }

    private fun debugLog(message: String) {
        if (BuildConfig.DEBUG) Log.d("AndeeRedbookWs", message)
    }

    data class Setup(val key: String, val model: BrainConfig)

    companion object {
        private const val PUBLISH_MAX_STEPS = 100
        private const val MAX_PUBLISH_IMAGE_BYTES = 32L * 1024 * 1024
        private const val MAX_PUBLISH_IMAGE_EDGE = 4096


        private fun bindingId(endpoint: String, key: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest("$endpoint\n$key".toByteArray()).joinToString("") { "%02x".format(it) }

        private fun modelCache(context: Context) =
            context.getSharedPreferences("redbook_model_cache", Context.MODE_PRIVATE)

        fun cachedModel(context: Context, endpoint: String, key: String): BrainConfig? {
            if (!validCredentials(endpoint, key)) return null
            val saved = modelCache(context).getString(bindingId(endpoint, key), null) ?: return null
            return runCatching { parseModel(JSONObject(saved)) }.getOrNull()
        }

        fun cacheModel(context: Context, endpoint: String, key: String, model: BrainConfig) =
            cacheModel(context, bindingId(endpoint, key), model)

        private fun cacheModel(context: Context, binding: String, model: BrainConfig) {
            val frame = JSONObject().put("model", JSONObject()
                .put("baseUrl", model.baseUrl)
                .put("apiKey", model.apiKey)
                .put("model", model.model))
            val cache = modelCache(context)
            val value = frame.toString()
            if (cache.getString(binding, null) != value) {
                cache.edit().clear().putString(binding, value).apply()
            }
        }

        private val configHttp = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).build()

        fun isPairingCode(value: String): Boolean = value.length == 6 && value.all { it in '0'..'9' }

        fun loadSetup(endpoint: String, credential: String, ui: Handler, done: (Setup?) -> Unit) {
            val pairing = isPairingCode(credential)
            val authorization = if (pairing) "Pairing $credential" else "Bearer $credential"
            val base = Request.Builder().url(endpoint).build().url
            val url = base.newBuilder().addPathSegment("config").build()
            val request = Request.Builder().url(url).header("Authorization", authorization).build()
            var finished = false
            lateinit var socket: WebSocket
            fun finish(setup: Setup?) {
                if (finished) return
                finished = true
                socket.cancel()
                done(setup)
            }
            val timeout = Runnable { finish(null) }
            fun complete(setup: Setup?) {
                ui.post {
                    ui.removeCallbacks(timeout)
                    finish(setup)
                }
            }
            socket = configHttp.newWebSocket(request, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = runCatching { JSONObject(text) }.getOrNull()
                    if (frame?.optString("type") != "config") return
                    val key = if (pairing) frame.optString("key") else credential
                    val model = parseModel(frame)
                    complete(if (model != null && validCredentials(endpoint, key)) Setup(key, model) else null)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    complete(null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    complete(null)
                }
            })
            ui.postDelayed(timeout, 12_000)
        }

        private fun parseModel(frame: JSONObject): BrainConfig? {
            val model = frame.optJSONObject("model") ?: return null
            val url = model.optString("baseUrl").toHttpUrlOrNull() ?: return null
            val name = model.optString("model")
            val key = model.optString("apiKey")
            if ((!url.isHttps && !BuildConfig.DEBUG) || name.isBlank() || key.isBlank()) return null
            return BrainConfig(BrainConfig.BRAIN_LOCAL, key, url.toString().trimEnd('/'), name,
                BrainConfig.THINKING_AUTO, BrainConfig.EFFORT_AUTO)
        }


        const val PRODUCTION_ENDPOINT = "wss://redbook-api.gcsgcs.com/andee-device"
        const val DEVELOPMENT_ENDPOINT = "ws://192.168.31.90:8080/andee-device"

        fun validCredentials(endpoint: String, key: String): Boolean {
            val uri = runCatching { java.net.URI(endpoint) }.getOrNull()
            val supported = uri?.scheme == "wss" || endpoint == DEVELOPMENT_ENDPOINT ||
                (BuildConfig.DEBUG && uri?.scheme == "ws")
            return supported && uri?.host != null && uri.userInfo == null &&
                uri.fragment == null && key.matches(Regex("[A-Za-z0-9_-]{16,64}")) &&
                runCatching { Request.Builder().url(endpoint).build() }.isSuccess
        }
    }
}
