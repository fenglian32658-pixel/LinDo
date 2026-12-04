package do_.linux.lindo

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import android.webkit.WebResourceResponse
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class SiteAttachmentDownloadTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val url = "https://linux.do/uploads/short-url/example"
    private val disposition = "attachment; filename=\"user_archive-fixture.zip\""

    private fun server(code: Int, type: String, bytes: ByteArray) = OkHttpClient.Builder().addInterceptor {
        check(it.request().url.toString() == url)
        Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
            .body(bytes.toResponseBody(type.toMediaType())).build()
    }.build()

    @Test fun onlySiteSessionGoesToForumOrigin() {
        val read: (String) -> String = { "_t=one; unrelated=private; _forum_session=two" }
        assertEquals("_t=one; _forum_session=two", attachmentSession(url.toHttpUrl(), read))
        for (other in listOf("https://files.example/", "https://linux.do:8443/", "http://linux.do/", "https://linux.do.example/")) {
            assertEquals("", attachmentSession(other.toHttpUrl()) { error("Read cookies outside forum origin") })
        }
    }

    @Test fun refusedHtmlAndInvalidZipDoNotProduceAnArchive() {
        assertEquals("user_archive-fixture.zip", SiteAttachment.from(url, disposition, "application/octet-stream")!!.name)
        val file = File.createTempFile("lindo-regression", ".tmp", ctx.cacheDir)
        try {
            val item = SiteAttachment.from(url, disposition, "application/zip")!!
            for ((code, type) in listOf(410 to "application/zip", 200 to "text/html", 200 to "application/zip")) {
                assertTrue(runCatching { item.fetchTo(file, server(code, type, "<html>login".toByteArray())) }.exceptionOrNull() is IOException)
                assertEquals(0L, file.length())
            }
        } finally { file.delete() }
    }

    @Test fun webViewAttachmentReachesSystemDocumentDestination() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use {
                it.putNextEntry(ZipEntry("fixture.csv"))
                it.write("id,test\n1,local".toByteArray())
                it.closeEntry()
            }
        }.toByteArray()
        val client = server(200, "application/zip", archive)
        val dest = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "lindo-test-${System.nanoTime()}.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        })!!
        ctx.contentResolver.openOutputStream(dest)!!.close()
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, request ->
            if (role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && request.url.toString() == url) {
                WebResourceResponse("application/zip", null, 200, "OK", mapOf("Content-Disposition" to disposition), archive.inputStream())
            } else WebResourceResponse("text/html", "utf-8", "<html></html>".byteInputStream())
        }
        try {
            ActivityScenario.launch<MainActivity>(Intent(ctx, MainActivity::class.java).putExtra("lindo.brand_preview", true)).use { scenario ->
                scenario.onActivity { activity ->
                    val owner = object : ActivityResultRegistryOwner {
                        override val activityResultRegistry = object : ActivityResultRegistry() {
                            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                                val intent = contract.createIntent(activity, input)
                                check(intent.action == Intent.ACTION_CREATE_DOCUMENT)
                                check(intent.getStringExtra(Intent.EXTRA_TITLE) == "user_archive-fixture.zip")
                                dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(dest))
                            }
                        }
                    }
                    activity.setContent {
                        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                            AndroidWebLoginModal(url, onDismiss = {}, onLoginSuccess = { fail("Download invoked login") }, downloadClient = { client })
                        }
                    }
                }
                compose.waitUntil(15_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("保存附件")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("保存附件").performClick()
                compose.waitUntil(15_000) {
                    ctx.contentResolver.openInputStream(dest)!!.use { it.readBytes() }.contentEquals(archive)
                }
            }
        } finally {
            MainActivity.webViewTestInterceptor = null
            ctx.contentResolver.delete(dest, null, null)
        }
    }
}
