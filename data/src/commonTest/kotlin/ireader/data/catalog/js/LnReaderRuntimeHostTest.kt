package ireader.data.catalog.js

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LnReaderRuntimeHostTest {

    @Test
    fun preludeIncludesCommonJsAndParserShims() {
        val script = LnReaderRuntimeHost.prelude()

        assertTrue(script.contains("globalThis.fetch"))
        assertTrue(script.contains("globalThis.URLSearchParams"))
        assertTrue(script.contains("globalThis.URL"))
        assertTrue(script.contains("globalThis.atob"))
        assertTrue(script.contains("modules['cheerio']"))
        assertTrue(script.contains("modules['htmlparser2']"))
        assertTrue(script.contains("HtmlParser.prototype.isVoidElement"))
        assertTrue(script.contains("HtmlParser.prototype.pause"))
        assertTrue(script.contains("modules['@libs/fetch']"))
        assertTrue(script.contains("modules['@libs/pluginError']"))
        assertTrue(script.contains("assertNoChallenge"))
    }

    @Test
    fun detectsLnReaderPluginsByMetadataOrExports() {
        assertTrue(
            LnReaderRuntimeHost.isLnReaderPlugin(
                script = "var x = 1;",
                initFunction = "",
                repositoryType = "LNREADER",
            )
        )
        assertTrue(
            LnReaderRuntimeHost.isLnReaderPlugin(
                script = "exports.default = new MyPlugin();",
                initFunction = "",
                repositoryType = "",
            )
        )
        assertTrue(
            LnReaderRuntimeHost.isLnReaderPlugin(
                script = "module.exports = plugin;",
                initFunction = "",
                repositoryType = "",
            )
        )
        assertFalse(
            LnReaderRuntimeHost.isLnReaderPlugin(
                script = "var IReaderSources = {}; exports.default = x;",
                initFunction = "initFreeWebNovel",
                repositoryType = "IREADER",
            )
        )
    }

    @Test
    fun searchCallSetsDefaultFiltersAndShowLatestFlag() {
        val popular = LnReaderRuntimeHost.searchCall(query = "", page = 2, showLatest = true)

        assertTrue(popular.contains("popularNovels"))
        assertTrue(popular.contains("showLatestNovels: true"))
        assertTrue(popular.contains("defaultFilters"))
        assertTrue(popular.contains("__ireaderError"))

        val search = LnReaderRuntimeHost.searchCall(query = "dao", page = 1, showLatest = false)
        assertTrue(search.contains("searchNovels"))
        assertTrue(search.contains("showLatestNovels: false"))
    }

    @Test
    fun chaptersCallSupportsPaginatedParsePage() {
        val script = LnReaderRuntimeHost.chaptersCall("""{"key":"https://example.com/novel/1","title":"Demo"}""")

        assertTrue(script.contains("parseNovel"))
        assertTrue(script.contains("parsePage"))
        assertTrue(script.contains("totalPages"))
        assertTrue(script.contains("__lnAdaptChapter"))
    }

    @Test
    fun contentCallConvertsHtmlToPages() {
        val script = LnReaderRuntimeHost.contentCall("""{"key":"https://example.com/ch/1","name":"Ch 1"}""")

        assertTrue(script.contains("parseChapter"))
        assertTrue(script.contains("__lnHtmlToPages"))
    }

    @Test
    fun errorSentinelRoundTripsThroughJsRuntimeHost() {
        val msg = """Cloudflare blocked freewebnovel.com (HTTP 403). "Check" connection."""
        val sentinel = JsRuntimeHost.errorSentinel(msg)

        assertEquals(msg, JsRuntimeHost.extractError(sentinel))
        assertNull(JsRuntimeHost.extractError("[]"))
        assertNull(JsRuntimeHost.extractError("""{"mangas":[],"hasNextPage":false}"""))
    }

    @Test
    fun detectsEmptyPayloadsAndCloudflareChallenges() {
        assertTrue(JsRuntimeHost.isEmptyPayload("[]"))
        assertTrue(JsRuntimeHost.isEmptyPayload("""{"mangas":[],"hasNextPage":false}"""))
        assertFalse(JsRuntimeHost.isEmptyPayload("""[{"key":"a","name":"Ch 1"}]"""))

        assertTrue(
            JsRuntimeHost.isCloudflareChallenge(
                status = 403,
                headers = mapOf("cf-mitigated" to "challenge"),
                body = "",
            )
        )
        assertTrue(
            JsRuntimeHost.isCloudflareChallenge(
                status = 503,
                headers = emptyMap(),
                body = "<title>Just a moment...</title>",
            )
        )
        assertFalse(
            JsRuntimeHost.isCloudflareChallenge(
                status = 200,
                headers = emptyMap(),
                body = "<html><body>Hello</body></html>",
            )
        )
    }

    @Test
    fun unwrapsWebViewPreWrappedJson() {
        val wrapped = """<html><head></head><body><pre style="word-wrap: break-word;">{&quot;totalPage&quot;:2,&quot;html&quot;:&quot;&lt;a href=\&quot;/ch1\&quot;&gt;Ch 1&lt;/a&gt;&quot;}</pre></body></html>"""
        val unwrapped = JsRuntimeHost.unwrapWebViewBody(wrapped)

        assertEquals("""{"totalPage":2,"html":"<a href=\"/ch1\">Ch 1</a>"}""", unwrapped)
        val regularHtml = "<html><body><div>Novel</div></body></html>"
        assertEquals(regularHtml, JsRuntimeHost.unwrapWebViewBody(regularHtml))
    }
}
