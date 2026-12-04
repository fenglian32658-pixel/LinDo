package do_.linux.lindo

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.geckoview.WebResponse
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class SiteAttachmentDownloadTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val url = "https://linux.do/uploads/short-url/example"
    private val disposition = "attachment; filename=\"user_archive-fixture.zip\""

    private fun webResponse(
        code: Int,
        type: String,
        bytes: ByteArray,
        contentDisposition: String? = null
    ): WebResponse = WebResponse.Builder(url)
        .statusCode(code)
        .addHeader("Content-Type", type)
        .apply {
            if (!contentDisposition.isNullOrBlank()) {
                addHeader("Content-Disposition", contentDisposition)
            }
        }
        .body(bytes.inputStream())
        .build()

    @Test
    fun rejectsInsecureOrCredentialedUrlsAndParsesDispositionFilename() {
        assertEquals(
            "user_archive-fixture.zip",
            SiteAttachment.from(url, disposition, "application/octet-stream")!!.name
        )
        assertEquals(
            "report 2026.zip",
            SiteAttachment.from(url, "attachment; filename*=UTF-8''report%202026.zip", "application/zip")!!.name
        )
        assertNull(SiteAttachment.from("http://linux.do/uploads/example.zip", null, "application/zip"))
        assertNull(SiteAttachment.from("https://user:pass@linux.do/uploads/example.zip", null, "application/zip"))
    }

    @Test
    fun refusedHtmlAndInvalidZipDoNotProduceAnArchive() {
        assertEquals(
            "user_archive-fixture.zip",
            SiteAttachment.from(url, disposition, "application/octet-stream")!!.name
        )
        val file = File.createTempFile("lindo-regression", ".tmp", ctx.cacheDir)
        try {
            val item = SiteAttachment.from(url, disposition, "application/zip")!!
            for ((code, type) in listOf(410 to "application/zip", 200 to "text/html", 200 to "application/zip")) {
                val resp = webResponse(code, type, "<html>login".toByteArray())
                assertTrue(runCatching { item.writeWebResponseTo(file, resp) }.exceptionOrNull() is IOException)
                assertEquals(0L, file.length())
            }
            val truncatedZip = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x00, 0x01, 0x02)
            val truncatedResp = webResponse(200, "application/zip", truncatedZip, disposition)
            assertTrue(runCatching { item.writeWebResponseTo(file, truncatedResp) }.exceptionOrNull() is IOException)
            assertEquals(0L, file.length())
        } finally {
            file.delete()
        }
    }

    @Test
    fun geckoExternalResponseReachesSystemDocumentDestination() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use {
                it.putNextEntry(ZipEntry("fixture.csv"))
                it.write("id,test\n1,local".toByteArray())
                it.closeEntry()
            }
        }.toByteArray()
        val dest = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "lindo-test-${System.nanoTime()}.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        })!!
        ctx.contentResolver.openOutputStream(dest)!!.close()
        val handlerRef = AtomicReference<ExternalDownloadHandler?>(null)
        try {
            ActivityScenario.launch<MainActivity>(
                Intent(ctx, MainActivity::class.java).putExtra("lindo.brand_preview", true)
            ).use { scenario ->
                scenario.onActivity { activity ->
                    val owner = object : ActivityResultRegistryOwner {
                        override val activityResultRegistry = object : ActivityResultRegistry() {
                            override fun <I, O> onLaunch(
                                requestCode: Int,
                                contract: ActivityResultContract<I, O>,
                                input: I,
                                options: ActivityOptionsCompat?
                            ) {
                                val intent = contract.createIntent(activity, input)
                                check(intent.action == Intent.ACTION_CREATE_DOCUMENT)
                                check(intent.getStringExtra(Intent.EXTRA_TITLE) == "user_archive-fixture.zip")
                                dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(dest))
                            }
                        }
                    }
                    activity.setContent {
                        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                            val handler = SiteAttachmentDownloadControl(onSaved = {})
                            SideEffect { handlerRef.set(handler) }
                        }
                    }
                }
                compose.waitUntil(10_000) { handlerRef.get() != null }
                scenario.onActivity {
                    handlerRef.get()!!.onExternalResponse(
                        webResponse(200, "application/zip", archive, disposition)
                    )
                }
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasText("保存附件")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("保存附件").performClick()
                compose.waitUntil(15_000) {
                    ctx.contentResolver.openInputStream(dest)!!.use { it.readBytes() }.contentEquals(archive)
                }
            }
        } finally {
            ctx.contentResolver.delete(dest, null, null)
        }
    }
}
