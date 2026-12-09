package uk.org.lilliput.pooletides

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The in-app privacy policy and the published docs/privacy.html must say the same thing. */
class PrivacyPolicyTest {
    private fun plain(html: String) = html.replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace(Regex("\\s+"), " ")

    @Test fun webPageMatchesApp() {
        val page = plain(File("../../docs/privacy.html").readText())
        val paras = listOf(PRIVACY_INTRO, "Last updated $PRIVACY_UPDATED") +
            PRIVACY_SECTIONS.flatMap { (head, ps) -> listOf(head) + ps }
        paras.forEach { p ->
            val want = p.replace(Regex("\\s+"), " ")
            assertTrue("docs/privacy.html is missing or differs: $want", page.contains(want))
        }
    }
}
