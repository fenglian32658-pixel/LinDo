package do_.linux.lindo.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import do_.linux.lindo.core.network.WebPagePurpose
import do_.linux.lindo.core.render.DiscourseAstParser
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class RedEnvelopeAndCompactSheetUiTest {
    private fun <T> edt(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    @Test
    fun iframeMiniAppRendersNativeSpecialCardNeverVideoPlayer() =
        runDesktopComposeUiTest(width = 412, height = 840) {
            val opened = mutableListOf<String>()
            val nodes = DiscourseAstParser.parseCookedHtml(
                """
                <iframe src="https://linux.do/apps/019a" title="❄LDC红包分发"></iframe>
                <iframe src="https://player.bilibili.com/player.html?bvid=BV1xx"></iframe>
                <p><a href="https://credit.linux.do/redenvelope/777">https://credit.linux.do/redenvelope/777</a></p>
                """.trimIndent()
            )
            setContent {
                PostRichContent(
                    nodes = nodes,
                    palette = LocalPalette.current,
                    onOpenLink = { opened += it }
                )
            }
            waitForIdle()
            edt {
                // Neither LINUX DO mini-app iframe nor Bilibili iframe should render the dark video player box
                onAllNodesWithTag("inline_video_player_card").assertCountEquals(0)
                onAllNodesWithTag("forum_special_embed_card_red_envelope").assertCountEquals(2)
                onNodeWithTag("generic_iframe_embed_card").assertIsDisplayed()
            }
            edt {
                onAllNodesWithTag("forum_special_embed_card_red_envelope")[0].performClick()
            }
            waitForIdle()
            assertEquals(listOf("https://linux.do/apps/019a"), opened)
        }

    @Test
    fun compactBrowseSheetExposesBackAndExternalBrowserControls() =
        runDesktopComposeUiTest(width = 412, height = 915) {
            var backClicks = 0
            var externalClicks = 0
            setContent {
                VerificationModalScaffold(
                    purpose = WebPagePurpose.BROWSE,
                    host = "credit.linux.do",
                    toolbarTitle = "LDC 积分红包",
                    compactSheet = true,
                    canGoBack = true,
                    onGoBack = { backClicks++ },
                    onOpenExternal = { externalClicks++ },
                    onReload = {},
                    onDismiss = {}
                ) {
                    Box(Modifier.fillMaxSize())
                }
            }
            waitForIdle()
            edt {
                onNodeWithTag(VerificationModalTestTags.COMPACT_SHEET).assertIsDisplayed()
                onNodeWithTag(VerificationModalTestTags.BACK_BUTTON).assertIsDisplayed()
                onNodeWithTag(VerificationModalTestTags.EXTERNAL_BUTTON).assertIsDisplayed()
                onNodeWithTag(VerificationModalTestTags.BACK_BUTTON).performClick()
                onNodeWithTag(VerificationModalTestTags.EXTERNAL_BUTTON).performClick()
            }
            assertEquals(1, backClicks)
            assertEquals(1, externalClicks)
        }
}
