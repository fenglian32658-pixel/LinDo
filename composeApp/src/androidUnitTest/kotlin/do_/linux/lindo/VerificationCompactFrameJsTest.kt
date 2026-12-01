package do_.linux.lindo

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VerificationCompactFrameJsTest {

    @Test
    fun compactFrameJsSeparatesDomWidgetPresenceFromGenuineTurnstileInteractiveBegin() {
        val script = buildVerificationCompactFrameJs(isDark = true)

        // 1. DOM widget detection (`#challenge-stage`, `.cf-turnstile`, `iframe`) MUST ONLY signal widget DOM,
        //    NEVER setting `__lindoTurnstileInteractiveBegin = true` (which previously caused 0ms false modal escalation!).
        val checkDomBlock = script.substringAfter("var checkChallengeDom = function() {").substringBefore("};")
        assertTrue(checkDomBlock.contains("signalWidgetDom()"))
        assertFalse(
            checkDomBlock.contains("signalInteractiveBegin()"),
            "DOM #challenge-stage / .cf-turnstile presence must NEVER trigger interactiveBegin"
        )

        val signalWidgetBlock = script.substringAfter("var signalWidgetDom = function() {").substringBefore("};")
        assertTrue(signalWidgetBlock.contains("__lindo_cf_widget_dom__"))
        assertFalse(
            signalWidgetBlock.contains("__lindoTurnstileInteractiveBegin = true"),
            "signalWidgetDom must never mark __lindoTurnstileInteractiveBegin = true"
        )

        // 2. Genuine Turnstile postMessage (`cloudflare-challenge` + `interactiveBegin` / `interactiveTimeout`) sets interactiveBegin.
        assertTrue(script.contains("d.source === 'cloudflare-challenge'"))
        assertTrue(script.contains("d.event === 'interactiveBegin' || d.event === 'interactiveTimeout'"))
        assertTrue(script.contains("__lindo_cf_interactive_begin__"))

        // 3. Must NEVER hook `submit` or mutate `document.documentElement.style.opacity = '0'` during form submission.
        assertFalse(script.contains("addEventListener('submit'"))
        assertFalse(script.contains("documentElement.style.opacity = '0'"))
    }
}
