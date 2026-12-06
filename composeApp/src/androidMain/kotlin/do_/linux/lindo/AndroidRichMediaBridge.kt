package do_.linux.lindo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.LruCache
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.ui.AudioPlaybackState
import do_.linux.lindo.ui.PlatformAudioController
import do_.linux.lindo.ui.VideoPreviewMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

internal suspend fun saveImageToAndroidGallery(
    context: Context,
    imageUrl: String,
    suggestedFileName: String
): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        val bytes = fetchImageBytes(imageUrl)
            ?: error("下载图片失败，请稍后重试")
        val cleanName = suggestedFileName
            .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
            .ifBlank { "lindo_${System.currentTimeMillis()}.jpg" }
        val mime = when (cleanName.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        val finalName = if (cleanName.contains('.')) cleanName else "$cleanName.jpg"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, finalName)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LinDo")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法写入系统相册")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: error("无法打开相册输出流")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "LinDo"
            ).apply { mkdirs() }
            val outFile = File(dir, finalName)
            outFile.writeBytes(bytes)
        }
        "已保存到相册 Pictures/LinDo"
    }
}

private suspend fun fetchImageBytes(rawUrl: String): ByteArray? {
    val webViewBin = runCatching {
        UserApiKeyAuthManager.webViewBinaryFetcher?.invoke(rawUrl)
    }.getOrNull()
    if (webViewBin != null && webViewBin.status in 200..299 && webViewBin.bytes.isNotEmpty()) {
        return webViewBin.bytes
    }

    return runCatching {
        val conn = URL(rawUrl).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 25_000
        conn.instanceFollowRedirects = true
        val host = runCatching { URI(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        val cookies = CookieSentinel.buildCookieHeader(targetHost = host.ifBlank { "linux.do" })
        if (cookies.isNotBlank()) conn.setRequestProperty("Cookie", cookies)
        UserApiKeyAuthManager.customUserAgent?.takeIf { it.isNotBlank() }?.let {
            conn.setRequestProperty("User-Agent", it)
        }
        try {
            if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

internal class AndroidMediaPlayerAudioController(
    private val context: Context
) : PlatformAudioController {
    private val _state = mutableStateOf(AudioPlaybackState())
    override val state: State<AudioPlaybackState> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: MediaPlayer? = null
    private var preparedUrl: String? = null
    private var progressJob: Job? = null

    override fun togglePlayPause(url: String) {
        val current = player
        if (current != null && preparedUrl == url && !_state.value.isPreparing) {
            runCatching {
                if (current.isPlaying) {
                    current.pause()
                    progressJob?.cancel()
                    _state.value = _state.value.copy(
                        isPlaying = false,
                        positionMs = current.currentPosition.toLong()
                    )
                } else {
                    current.start()
                    _state.value = _state.value.copy(isPlaying = true, error = null)
                    startProgressTicker()
                }
            }.onFailure { err ->
                _state.value = _state.value.copy(isPlaying = false, error = err.message ?: "音频播放失败")
            }
            return
        }

        releasePlayerOnly()
        preparedUrl = url
        _state.value = AudioPlaybackState(isPreparing = true)
        runCatching {
            val headers = buildMediaHeaders(url)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(context, Uri.parse(url), headers)
                setOnPreparedListener { ready ->
                    _state.value = AudioPlaybackState(
                        isPlaying = true,
                        isPreparing = false,
                        positionMs = 0L,
                        durationMs = ready.duration.coerceAtLeast(0).toLong()
                    )
                    ready.start()
                    startProgressTicker()
                }
                setOnCompletionListener { finished ->
                    progressJob?.cancel()
                    _state.value = _state.value.copy(
                        isPlaying = false,
                        positionMs = finished.duration.coerceAtLeast(0).toLong()
                    )
                }
                setOnErrorListener { _, _, _ ->
                    progressJob?.cancel()
                    _state.value = AudioPlaybackState(error = "无法播放此音频，请点击右侧外部打开")
                    true
                }
                prepareAsync()
            }
            player = mp
        }.onFailure {
            _state.value = AudioPlaybackState(error = "无法初始化音频播放器")
        }
    }

    override fun seekTo(positionMs: Long) {
        val mp = player ?: return
        runCatching {
            mp.seekTo(positionMs.coerceAtLeast(0L).toInt())
            _state.value = _state.value.copy(positionMs = positionMs.coerceAtLeast(0L))
        }
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                val mp = player ?: break
                if (!runCatching { mp.isPlaying }.getOrDefault(false)) break
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(_state.value.positionMs)
                val dur = runCatching { mp.duration.toLong() }.getOrDefault(_state.value.durationMs)
                _state.value = _state.value.copy(
                    isPlaying = true,
                    positionMs = pos.coerceAtLeast(0L),
                    durationMs = dur.coerceAtLeast(0L)
                )
                delay(400L)
            }
        }
    }

    private fun releasePlayerOnly() {
        progressJob?.cancel()
        progressJob = null
        player?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        player = null
        preparedUrl = null
    }

    override fun release() {
        releasePlayerOnly()
        scope.cancel()
    }
}

@Composable
internal fun AndroidInlineVideoPlayer(
    url: String,
    onOpenExternal: () -> Unit
) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val headers = buildMediaHeaders(url)
            VideoView(ctx).apply {
                val controller = MediaController(ctx)
                controller.setAnchorView(this)
                setMediaController(controller)
                setVideoURI(Uri.parse(url), headers)
                setOnPreparedListener { mp ->
                    mp.isLooping = false
                    start()
                }
                setOnErrorListener { _, _, _ ->
                    onOpenExternal()
                    true
                }
            }
        }
    )
}

private fun buildMediaHeaders(rawUrl: String): Map<String, String> = buildMap {
    val host = runCatching { URI(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
    val sentinelCookies = CookieSentinel.buildCookieHeader(targetHost = host.ifBlank { "linux.do" })
    val cookies = sentinelCookies.ifBlank {
        runCatching { MainActivity.currentWebViewCookieManager().getCookie(rawUrl).orEmpty() }.getOrDefault("")
    }
    if (cookies.isNotBlank()) put("Cookie", cookies)
    UserApiKeyAuthManager.customUserAgent?.takeIf { it.isNotBlank() }?.let {
        put("User-Agent", it)
    }
    if (host == "linux.do" || host.endsWith(".linux.do")) {
        put("Referer", "https://linux.do/")
    }
}

/**
 * Extracts and caches the first keyframe, duration, and aspect ratio for remote `<video>` embeds on Android.
 *
 * - L1 RAM `LruCache` (24 entries) + L2 disk cache (`cacheDir/lindo_video_thumbs`, max 60 entries).
 * - Deduplicates concurrent requests per URL, caps extraction concurrency at 2 dedicated daemon threads,
 *   and caches negative results for 60s so scrolling never hammers stalled or non-video URLs.
 */
internal object AndroidVideoPreviewCache {
    private const val MAX_MEMORY_ENTRIES = 16
    private const val MAX_DISK_ENTRIES = 60
    private const val NEGATIVE_TTL_MS = 60_000L
    private const val EXTRACT_TIMEOUT_MS = 9_000L
    private const val MAX_THUMB_WIDTH = 640
    private const val MAX_THUMB_HEIGHT = 420

    private val memoryCache = LruCache<String, VideoPreviewMetadata>(MAX_MEMORY_ENTRIES)
    private val failedAtMs = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<VideoPreviewMetadata?>>()
    private val extractionSemaphore = Semaphore(permits = 2)
    private val workerIndex = AtomicInteger(1)
    private val extractorDispatcher = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "lindo-video-thumb-${workerIndex.getAndIncrement()}").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val extractorScope = CoroutineScope(SupervisorJob() + extractorDispatcher)

    suspend fun load(context: Context, rawUrl: String): VideoPreviewMetadata? {
        val url = rawUrl.trim()
        if (url.isEmpty()) return null
        synchronized(memoryCache) { memoryCache.get(url) }?.let { return it }

        val now = SystemClock.elapsedRealtime()
        val prevFailedAt = failedAtMs[url]
        if (prevFailedAt != null && now - prevFailedAt < NEGATIVE_TTL_MS) {
            return null
        }

        val existing = inFlight[url]
        if (existing != null) {
            return withTimeoutOrNull(EXTRACT_TIMEOUT_MS) { existing.await() }
        }

        val diskHit = withContext(Dispatchers.IO) { readFromDisk(context, url) }
        if (diskHit != null) {
            synchronized(memoryCache) { memoryCache.put(url, diskHit) }
            failedAtMs.remove(url)
            return diskHit
        }

        val created = CompletableDeferred<VideoPreviewMetadata?>()
        val winner = inFlight.putIfAbsent(url, created)
        if (winner != null) {
            return withTimeoutOrNull(EXTRACT_TIMEOUT_MS) { winner.await() }
        }

        val appContext = context.applicationContext
        val callerActive = coroutineContext.isActive
        if (!callerActive) {
            inFlight.remove(url, created)
            created.complete(null)
            return null
        }

        extractorScope.launch {
            var result: VideoPreviewMetadata? = null
            try {
                extractionSemaphore.withPermit {
                    result = extractAndPersist(appContext, url)
                }
            } catch (_: Throwable) {
                result = null
            } finally {
                if (result != null) {
                    synchronized(memoryCache) { memoryCache.put(url, result) }
                    failedAtMs.remove(url)
                } else {
                    failedAtMs[url] = SystemClock.elapsedRealtime()
                }
                created.complete(result)
                inFlight.remove(url, created)
            }
        }

        return withTimeoutOrNull(EXTRACT_TIMEOUT_MS) { created.await() }
    }

    private fun extractAndPersist(context: Context, url: String): VideoPreviewMetadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, buildMediaHeaders(url))
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val aspectRatio = if (rawW != null && rawH != null && rawW > 0 && rawH > 0) {
                val (effectiveW, effectiveH) = if (rotation == 90 || rotation == 270) rawH to rawW else rawW to rawH
                (effectiveW.toFloat() / effectiveH.toFloat()).takeIf { it.isFinite() && it > 0.1f }
            } else {
                null
            }

            val bitmap = extractScaledFirstFrame(retriever)
            if (bitmap == null) {
                if (durationMs != null || aspectRatio != null) {
                    VideoPreviewMetadata(thumbnail = null, durationMs = durationMs, aspectRatio = aspectRatio)
                } else {
                    null
                }
            } else {
                val computedRatio = aspectRatio ?: (bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat())
                runCatching { writeToDisk(context, url, bitmap, durationMs, computedRatio) }
                VideoPreviewMetadata(
                    thumbnail = bitmap.asImageBitmap(),
                    durationMs = durationMs,
                    aspectRatio = computedRatio
                )
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractScaledFirstFrame(retriever: MediaMetadataRetriever): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val scaled = runCatching {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_THUMB_WIDTH,
                    MAX_THUMB_HEIGHT
                )
            }.getOrNull()
            if (scaled != null) return scaled
        }
        val raw = runCatching {
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull() ?: runCatching {
            retriever.getFrameAtTime(-1L)
        }.getOrNull() ?: return null

        val w = raw.width
        val h = raw.height
        if (w <= MAX_THUMB_WIDTH && h <= MAX_THUMB_HEIGHT) return raw
        val scale = minOf(MAX_THUMB_WIDTH.toFloat() / w.coerceAtLeast(1), MAX_THUMB_HEIGHT.toFloat() / h.coerceAtLeast(1))
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(raw, targetW, targetH, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    private fun cacheDir(context: Context): File =
        File(context.cacheDir, "lindo_video_thumbs").apply { mkdirs() }

    private fun cacheKey(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun readFromDisk(context: Context, url: String): VideoPreviewMetadata? {
        return runCatching {
            val dir = cacheDir(context)
            val key = cacheKey(url)
            val jpgFile = File(dir, "$key.jpg")
            if (!jpgFile.isFile || jpgFile.length() <= 0L) return null
            val bitmap = BitmapFactory.decodeFile(jpgFile.absolutePath) ?: return null
            jpgFile.setLastModified(System.currentTimeMillis())
            val metaFile = File(dir, "$key.meta")
            var durationMs: Long? = null
            var aspectRatio: Float? = null
            if (metaFile.isFile) {
                val parts = metaFile.readText().trim().split(',')
                durationMs = parts.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0L }
                aspectRatio = parts.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0.1f }
            }
            VideoPreviewMetadata(
                thumbnail = bitmap.asImageBitmap(),
                durationMs = durationMs,
                aspectRatio = aspectRatio ?: (bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat())
            )
        }.getOrNull()
    }

    private fun writeToDisk(
        context: Context,
        url: String,
        bitmap: Bitmap,
        durationMs: Long?,
        aspectRatio: Float?
    ) {
        val dir = cacheDir(context)
        val key = cacheKey(url)
        val tmpJpg = File(dir, "$key.jpg.tmp")
        val targetJpg = File(dir, "$key.jpg")
        try {
            FileOutputStream(tmpJpg).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                out.flush()
            }
            if (!tmpJpg.renameTo(targetJpg)) {
                runCatching { targetJpg.delete() }
                if (!tmpJpg.renameTo(targetJpg)) {
                    runCatching { tmpJpg.delete() }
                    return
                }
            }
        } catch (err: Throwable) {
            runCatching { tmpJpg.delete() }
            throw err
        }

        val metaFile = File(dir, "$key.meta")
        metaFile.writeText("${durationMs ?: ""},${aspectRatio ?: ""}")

        val jpgs = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
        if (jpgs.size > MAX_DISK_ENTRIES) {
            jpgs.sortedBy { it.lastModified() }
                .take(jpgs.size - MAX_DISK_ENTRIES)
                .forEach { stale ->
                    val prefix = stale.name.removeSuffix(".jpg")
                    runCatching { stale.delete() }
                    runCatching { File(dir, "$prefix.meta").delete() }
                }
        }
    }
}
