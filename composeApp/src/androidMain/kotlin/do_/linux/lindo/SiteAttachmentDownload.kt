package do_.linux.lindo

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

internal fun Map<String, String>.headerIgnoreCase(name: String): String? =
    entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private val MIME_EXTENSION_MAP = mapOf(
    "application/zip" to "zip",
    "application/x-zip-compressed" to "zip",
    "application/pdf" to "pdf",
    "text/csv" to "csv",
    "text/plain" to "txt",
    "application/json" to "json",
    "image/png" to "png",
    "image/jpeg" to "jpg",
    "image/webp" to "webp",
    "image/gif" to "gif",
    "application/gzip" to "gz",
    "application/x-tar" to "tar",
    "application/vnd.android.package-archive" to "apk"
)

internal fun guessAttachmentFileName(rawUrl: String, disposition: String?, mime: String?): String {
    var candidate: String? = null
    if (!disposition.isNullOrBlank()) {
        // Prefer RFC 5987 filename*=charset'lang'percent-encoded
        val extMatch = Regex("""(?i)filename\*\s*=\s*([^;]+)""").find(disposition)
        if (extMatch != null) {
            val rawVal = extMatch.groupValues[1].trim().trim('"', '\'')
            val encodedPart = rawVal.substringAfter("''", rawVal)
            candidate = runCatching { URLDecoder.decode(encodedPart, "UTF-8") }.getOrDefault(encodedPart)
        }
        if (candidate.isNullOrBlank()) {
            val stdMatch = Regex("""(?i)filename\s*=\s*(?:"([^"]+)"|([^;\s]+))""").find(disposition)
            if (stdMatch != null) {
                candidate = stdMatch.groupValues[1].ifBlank { stdMatch.groupValues[2] }
            }
        }
    }
    if (candidate.isNullOrBlank()) {
        val cleanPath = rawUrl.substringBefore('#').substringBefore('?').trimEnd('/')
        val segment = cleanPath.substringAfterLast('/')
        if (segment.isNotBlank() && !segment.contains(':')) {
            candidate = runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)
        }
    }
    var sanitized = candidate.orEmpty()
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .filterNot { it.isISOControl() }
        .trim()
        .trimStart('.')
        .ifEmpty { "download" }

    val normalizedMime = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    if (!sanitized.contains('.') && normalizedMime.isNotEmpty() && normalizedMime != "application/octet-stream") {
        MIME_EXTENSION_MAP[normalizedMime]?.let { ext ->
            sanitized = "$sanitized.$ext"
        }
    }
    return sanitized
}

internal data class SiteAttachment(val url: HttpUrl, val name: String, val mime: String) {
    companion object {
        fun from(rawUrl: String, disposition: String?, mime: String?): SiteAttachment? {
            val url = rawUrl.toHttpUrlOrNull()
                ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
                ?: return null
            val normalizedMime = mime?.substringBefore(';')?.trim().orEmpty()
            val specificMime = normalizedMime.takeUnless { it.equals("application/octet-stream", ignoreCase = true) }
            val filename = guessAttachmentFileName(rawUrl, disposition, specificMime)
            return SiteAttachment(url, filename, normalizedMime)
        }

        fun fromWebResponse(response: WebResponse): SiteAttachment? {
            val disposition = response.headers.headerIgnoreCase("Content-Disposition")
            val contentType = response.headers.headerIgnoreCase("Content-Type")
            return from(response.uri, disposition, contentType)
        }
    }
}

internal fun SiteAttachment.writeStreamTo(
    file: File,
    statusCode: Int,
    contentType: String?,
    disposition: String?,
    body: InputStream?
) {
    if (statusCode != 0 && statusCode !in 200..299) {
        runCatching { body?.close() }
        throw IOException("站点返回 HTTP $statusCode")
    }
    val stream = body ?: throw IOException("站点没有返回文件")
    val normalizedType = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    val explicitAttachment = disposition.orEmpty().substringBefore(';').trim().equals("attachment", ignoreCase = true)
    if (normalizedType in setOf("text/html", "application/xhtml+xml") && !explicitAttachment) {
        runCatching { stream.close() }
        throw IOException("站点返回了网页，请在浏览器中确认下载权限")
    }
    val archive = name.endsWith(".zip", ignoreCase = true) || mime.equals("application/zip", ignoreCase = true)
    stream.use { input ->
        if (archive) {
            val header = ByteArray(4)
            var offset = 0
            while (offset < 4) {
                val read = input.read(header, offset, 4 - offset)
                if (read < 0) break
                offset += read
            }
            val signature = if (offset == 4) {
                ((header[0].toInt() and 0xFF) shl 24) or
                    ((header[1].toInt() and 0xFF) shl 16) or
                    ((header[2].toInt() and 0xFF) shl 8) or
                    (header[3].toInt() and 0xFF)
            } else {
                0
            }
            if (signature !in setOf(0x504b0304, 0x504b0506, 0x504b0708)) {
                throw IOException("站点没有返回 ZIP 归档")
            }
            file.outputStream().use { out ->
                out.write(header, 0, 4)
                input.copyTo(out)
            }
            try {
                ZipFile(file).use { /* A truncated ZIP can still have a valid header. */ }
            } catch (e: Exception) {
                runCatching { file.writeBytes(ByteArray(0)) }
                throw IOException("站点没有返回 ZIP 归档", e)
            }
        } else {
            file.outputStream().use { out -> input.copyTo(out) }
        }
    }
}

internal fun SiteAttachment.writeWebResponseTo(file: File, response: WebResponse) {
    writeStreamTo(
        file = file,
        statusCode = response.statusCode,
        contentType = response.headers.headerIgnoreCase("Content-Type"),
        disposition = response.headers.headerIgnoreCase("Content-Disposition"),
        body = response.body
    )
}

internal fun interface ExternalDownloadHandler {
    fun onExternalResponse(response: WebResponse)
}

private class PendingExternalAttachment(
    val attachment: SiteAttachment,
    val response: WebResponse,
    val consumed: AtomicBoolean = AtomicBoolean(false)
)

private fun copyAttachmentToDocument(context: Context, staging: File, dest: Uri) {
    val resolver = context.contentResolver
    val wasEmpty = runCatching {
        resolver.query(dest, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L
        }
    }.getOrNull() == true
    try {
        val output = resolver.openOutputStream(dest, "wt") ?: throw IOException("无法写入所选位置")
        output.use { out -> staging.inputStream().use { it.copyTo(out) } }
    } catch (e: Exception) {
        if (wasEmpty && DocumentsContract.isDocumentUri(context, dest)) {
            runCatching { DocumentsContract.deleteDocument(resolver, dest) }
        }
        throw e
    }
}

@Composable
internal fun SiteAttachmentDownloadControl(onSaved: () -> Unit): ExternalDownloadHandler {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val onComplete by rememberUpdatedState(onSaved)
    var pending by remember { mutableStateOf<PendingExternalAttachment?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val results = remember { Channel<Uri?>(Channel.CONFLATED) }
    val activeAttachment = pending?.attachment
    val contract = remember(activeAttachment?.mime) {
        ActivityResultContracts.CreateDocument(
            activeAttachment?.mime?.takeIf { '/' in it } ?: "application/octet-stream"
        )
    }
    val picker = rememberLauncherForActivityResult(contract) {
        results.trySend(it)
    }

    fun closeSilentlyAsync(response: WebResponse?) {
        val body = response?.body ?: return
        scope.launch(Dispatchers.IO) { runCatching { body.close() } }
    }

    DisposableEffect(Unit) {
        onDispose {
            val stale = pending
            pending = null
            if (stale != null && stale.consumed.compareAndSet(false, true)) {
                runCatching { stale.response.body?.close() }
            }
        }
    }

    val handler = remember {
        ExternalDownloadHandler { response ->
            if (busy) {
                closeSilentlyAsync(response)
                return@ExternalDownloadHandler
            }
            val previous = pending
            if (previous != null && previous.consumed.compareAndSet(false, true)) {
                closeSilentlyAsync(previous.response)
            }
            val parsed = SiteAttachment.fromWebResponse(response)
            if (parsed == null) {
                closeSilentlyAsync(response)
                pending = null
                message = "此下载链接暂不支持"
            } else {
                pending = PendingExternalAttachment(parsed, response)
                message = null
            }
        }
    }

    message?.let { Text(it) }
    pending?.let { entry ->
        val attachment = entry.attachment
        Text(attachment.name)
        TextButton(enabled = !busy, onClick = {
            if (busy) return@TextButton
            if (!entry.consumed.compareAndSet(false, true)) {
                message = "下载未完成，请重试或在浏览器中打开"
                return@TextButton
            }
            busy = true
            message = "正在接收附件…"
            scope.launch {
                try {
                    // Keep incomplete files private. Ask for the destination only after receiving the whole response.
                    val staging = File.createTempFile("lindo-download-", ".part", context.cacheDir)
                    try {
                        runInterruptible(Dispatchers.IO) { attachment.writeWebResponseTo(staging, entry.response) }
                        ensureActive()
                        message = "请选择保存位置"
                        picker.launch(attachment.name)
                        val dest = results.receive()
                        if (dest == null) {
                            message = null
                            return@launch
                        }
                        runInterruptible(Dispatchers.IO) {
                            copyAttachmentToDocument(context, staging, dest)
                        }
                        Toast.makeText(context, "已保存 ${attachment.name}", Toast.LENGTH_LONG).show()
                        pending = null
                        message = null
                        onComplete()
                    } finally {
                        staging.delete()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = if (e is IOException && e.message?.startsWith("站点") == true) {
                        e.message
                    } else {
                        "下载未完成，请重试或在浏览器中打开"
                    }
                } finally {
                    busy = false
                }
            }
        }) { Text("保存附件") }
        if (!busy && message != null) {
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(attachment.url.toString()))) }
                    .onFailure { message = "未找到可打开链接的浏览器" }
            }) { Text("在浏览器中打开") }
        }
    }
    return handler
}
