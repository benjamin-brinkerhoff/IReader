package ireader.data.catalog.impl

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import ireader.core.http.BrowserEngine
import ireader.core.http.HttpClients
import ireader.core.source.LocalSource
import ireader.data.catalog.js.JsFetchRequest
import ireader.data.catalog.js.JsRuntimeHost
import ireader.data.catalog.js.LnReaderRuntimeHost
import ireader.domain.catalogs.service.CatalogLoader
import ireader.domain.models.entities.CatalogBundled
import ireader.domain.models.entities.CatalogInstalled
import ireader.domain.models.entities.CatalogLocal
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okio.FileSystem
import platform.Foundation.*
import platform.JavaScriptCore.*

/**
 * iOS implementation of CatalogLoader.
 *
 * Uses Apple's built-in JavaScriptCore to execute both:
 * - IReader Kotlin/JS source bundles (`SourceRegistry`/`SourceBridge`) via [JsRuntimeHost]
 * - LNReader v3.0.0 CommonJS plugins (`exports.default`) in isolated contexts via [LnReaderRuntimeHost]
 *
 * HTTP requests run through Ktor with a modern iOS Safari User-Agent, falling back
 * to `WKWebView` via [BrowserEngine] when a GET request hits a Cloudflare challenge.
 * Errors are surfaced via [JsRuntimeHost.errorSentinel] instead of silently returning empty lists.
 */
@OptIn(ExperimentalForeignApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class IosCatalogLoader(
    private val httpClients: HttpClients,
) : CatalogLoader {

    private val json = Json { ignoreUnknownKeys = true }

    // Shared JavaScriptCore context for IReader bundles. Touched only from jsDispatcher.
    private var jsContext: JSContext? = null
    private var runtimeLoaded = false
    private val jsDispatcher = newSingleThreadContext("ireader-js")
    private val jsMutex = Mutex()
    private val loadedBundles = mutableSetOf<String>()
    private val initializedIReaderSources = mutableSetOf<String>()

    // Isolated JavaScriptCore context per LNReader plugin (keyed by pkgName).
    private val lnContexts = mutableMapOf<String, JSContext>()
    private val lnLoadErrors = mutableMapOf<String, String>()

    // Per-call diagnostics touched only from jsDispatcher.
    private var lastJsException: String? = null
    private var lastFetchError: String? = null

    private suspend fun <T> onJs(block: suspend () -> T): T {
        return jsMutex.withLock {
            withContext(jsDispatcher) {
                block()
            }
        }
    }

    /**
     * Set up shared JavaScriptCore context for IReader bundles.
     */
    private fun ensureSharedContext(): JSContext {
        jsContext?.let { return it }
        return JSContext().apply {
            exceptionHandler = { _, exception ->
                val msg = exception?.toString() ?: "Unknown JS error"
                lastJsException = msg
                ireader.core.log.Log.debug { "[JSCatalogLoader] JS Error: $msg" }
            }
            evaluateScript(
                """
                var console = {
                    log: function() {},
                    error: function() {},
                    warn: function() {}
                };
                """.trimIndent()
            )
            evaluateScript(JsRuntimeHost.prelude())
            jsContext = this
        }
    }

    private fun createLnContext(sourceId: String, script: String): JSContext? {
        val ctx = JSContext().apply {
            exceptionHandler = { _, exception ->
                val msg = exception?.toString() ?: "Unknown JS error"
                lastJsException = msg
                ireader.core.log.Log.debug { "[JSCatalogLoader][LN:$sourceId] JS Error: $msg" }
            }
            evaluateScript(
                """
                var console = {
                    log: function() {},
                    error: function() {},
                    warn: function() {}
                };
                """.trimIndent()
            )
            evaluateScript(LnReaderRuntimeHost.prelude())
            evaluateScript(LnReaderRuntimeHost.bootstrapScript())
            lastJsException = null
            evaluateScript(script)
        }
        val finalized = ctx.evaluateScript(LnReaderRuntimeHost.finalizeScript())?.toBool() == true
        val err = ctx.evaluateScript(LnReaderRuntimeHost.readError())?.toString()
            ?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
            ?: lastJsException
        if (!finalized) {
            lnLoadErrors[sourceId] = err ?: "LNReader plugin failed to initialize"
            return null
        }
        lnLoadErrors.remove(sourceId)
        lnContexts[sourceId] = ctx
        return ctx
    }

    /**
     * Load the shared JS runtime (Kotlin stdlib + dependencies) if bundled.
     */
    private suspend fun loadRuntime() {
        if (runtimeLoaded) return
        onJs {
            if (runtimeLoaded) return@onJs
            try {
                val ctx = ensureSharedContext()
                val runtimeJs = loadBundledFile("runtime.js")
                if (runtimeJs.isNotBlank()) ctx.evaluateScript(runtimeJs)
                runtimeLoaded = true
            } catch (e: Exception) {
                ireader.core.log.Log.debug { "[JSCatalogLoader] Failed to load runtime: ${e.message}" }
            }
        }
    }

    override suspend fun loadAll(): List<CatalogLocal> {
        val localSourceCatalog = CatalogBundled(
            source = LocalSource(),
            description = "Read novels from local storage",
            name = "Local Source"
        )

        loadRuntime()

        return listOf(localSourceCatalog) + loadInstalledJsCatalogs()
    }

    override fun loadLocalCatalog(pkgName: String): CatalogInstalled.Locally? {
        val fileSystem = FileSystem.SYSTEM
        val dir = iosJsPluginsDir()
        val metaPath = dir / "$pkgName.meta.json"
        if (!fileSystem.exists(metaPath)) return null
        return try {
            val meta = json.decodeFromString<InstalledJsSourceMeta>(
                fileSystem.read(metaPath) { readUtf8() }
            )
            if (meta.fileName.isBlank() || !fileSystem.exists(dir / meta.fileName)) return null

            val source = JsSourceWrapper(
                sourceId = pkgName,
                info = JsSourceInfo(id = meta.id, name = meta.name, lang = meta.lang),
                loader = this,
            )
            CatalogInstalled.Locally(
                name = meta.name,
                description = meta.description.ifBlank {
                    if (meta.repositoryType.equals("LNREADER", ignoreCase = true)) "LNReader JavaScript source"
                    else "JavaScript source"
                },
                source = source,
                pkgName = pkgName,
                versionName = meta.version,
                versionCode = meta.code,
                nsfw = meta.nsfw,
                installDir = dir,
                iconUrl = meta.icon,
            )
        } catch (e: Exception) {
            ireader.core.log.Log.debug { "[JSCatalogLoader] Failed to read $pkgName: ${e.message}" }
            null
        }
    }

    private fun loadInstalledJsCatalogs(): List<CatalogLocal> {
        val fileSystem = FileSystem.SYSTEM
        val dir = iosJsPluginsDir()
        if (!fileSystem.exists(dir)) return emptyList()
        return fileSystem.list(dir)
            .map { it.name }
            .filter { it.endsWith(".meta.json") }
            .mapNotNull { loadLocalCatalog(it.removeSuffix(".meta.json")) }
    }

    internal suspend fun jsSearch(
        sourceId: String,
        query: String,
        page: Int,
        showLatest: Boolean = false,
    ): String = onJs {
        runSourceCall(
            sourceId = sourceId,
            lnCall = { LnReaderRuntimeHost.searchCall(query, page, showLatest) },
            ireaderCall = {
                JsRuntimeHost.searchCall(
                    sourceId,
                    JsRuntimeHost.registryId(sourceId, sourceId),
                    query,
                    page,
                )
            },
        )
    }

    internal suspend fun jsGetDetails(sourceId: String, bookJson: String): String = onJs {
        runSourceCall(
            sourceId = sourceId,
            lnCall = { LnReaderRuntimeHost.detailsCall(bookJson) },
            ireaderCall = {
                JsRuntimeHost.detailsCall(
                    sourceId,
                    JsRuntimeHost.registryId(sourceId, sourceId),
                    bookJson,
                )
            },
        )
    }

    internal suspend fun jsGetChapters(sourceId: String, bookJson: String): String = onJs {
        runSourceCall(
            sourceId = sourceId,
            lnCall = { LnReaderRuntimeHost.chaptersCall(bookJson) },
            ireaderCall = {
                JsRuntimeHost.chaptersCall(
                    sourceId,
                    JsRuntimeHost.registryId(sourceId, sourceId),
                    bookJson,
                )
            },
        )
    }

    internal suspend fun jsGetContent(sourceId: String, chapterJson: String): String = onJs {
        runSourceCall(
            sourceId = sourceId,
            lnCall = { LnReaderRuntimeHost.contentCall(chapterJson) },
            ireaderCall = {
                JsRuntimeHost.contentCall(
                    sourceId,
                    JsRuntimeHost.registryId(sourceId, sourceId),
                    chapterJson,
                )
            },
        )
    }

    private suspend fun runSourceCall(
        sourceId: String,
        lnCall: () -> String,
        ireaderCall: () -> String,
    ): String {
        lastJsException = null
        lastFetchError = null
        return when (val loaded = ensureSourceLoaded(sourceId)) {
            is LoadedSource.Error -> JsRuntimeHost.errorSentinel(loaded.message)
            is LoadedSource.LnReader -> awaitJs(
                ctx = loaded.ctx,
                call = lnCall(),
                errorReadScript = LnReaderRuntimeHost.readError(),
                errorResetScript = LnReaderRuntimeHost.resetError(),
            )
            is LoadedSource.IReader -> awaitJs(
                ctx = loaded.ctx,
                call = ireaderCall(),
                errorReadScript = JsRuntimeHost.readError(),
                errorResetScript = JsRuntimeHost.resetError(),
            )
        }
    }

    private fun ensureSourceLoaded(sourceId: String): LoadedSource {
        lnContexts[sourceId]?.let { return LoadedSource.LnReader(it) }
        val fileSystem = FileSystem.SYSTEM
        val dir = iosJsPluginsDir()
        val metaPath = dir / "$sourceId.meta.json"
        if (!fileSystem.exists(metaPath)) {
            return LoadedSource.Error("Source metadata not found for $sourceId. Try reinstalling it.")
        }
        val meta = try {
            json.decodeFromString<InstalledJsSourceMeta>(fileSystem.read(metaPath) { readUtf8() })
        } catch (e: Exception) {
            return LoadedSource.Error("Invalid source metadata for $sourceId: ${e.message}")
        }
        val scriptPath = dir / meta.fileName
        if (meta.fileName.isBlank() || !fileSystem.exists(scriptPath)) {
            return LoadedSource.Error("Source script file missing (${meta.fileName}). Try reinstalling.")
        }
        val script = try {
            fileSystem.read(scriptPath) { readUtf8() }
        } catch (e: Exception) {
            return LoadedSource.Error("Failed to read source script: ${e.message}")
        }
        if (script.isBlank()) {
            return LoadedSource.Error("Source script is empty. Try reinstalling.")
        }

        if (LnReaderRuntimeHost.isLnReaderPlugin(script, meta.initFunction, meta.repositoryType)) {
            val ctx = createLnContext(sourceId, script)
                ?: return LoadedSource.Error(lnLoadErrors[sourceId] ?: "LNReader plugin failed to load")
            return LoadedSource.LnReader(ctx)
        }

        val ctx = ensureSharedContext()
        if (meta.fileName !in loadedBundles) {
            ctx.evaluateScript(script)
            loadedBundles.add(meta.fileName)
        }
        if (sourceId !in initializedIReaderSources) {
            val init = meta.initFunction.ifBlank {
                val sourceName = meta.name.filter(Char::isLetterOrDigit)
                if (sourceName.isBlank()) "" else "init$sourceName"
            }
            ctx.evaluateScript(JsRuntimeHost.registryShim(init))
            initializedIReaderSources.add(sourceId)
        }
        return LoadedSource.IReader(ctx)
    }

    private suspend fun awaitJs(
        ctx: JSContext,
        call: String,
        errorReadScript: String,
        errorResetScript: String,
    ): String {
        ctx.evaluateScript(JsRuntimeHost.resetResult())
        ctx.evaluateScript(errorResetScript)
        ctx.evaluateScript(call)

        var rawResult: String? = null
        for (i in 0 until 600) {
            pump(ctx)
            val raw = ctx.evaluateScript(JsRuntimeHost.readResult())?.toString()
            if (!raw.isNullOrBlank() && raw != "undefined" && raw != "null") {
                rawResult = raw
                break
            }
            delay(50)
        }

        val result = rawResult ?: run {
            val err = readContextError(ctx, errorReadScript) ?: lastFetchError ?: lastJsException
            return if (!err.isNullOrBlank()) JsRuntimeHost.errorSentinel(err)
            else JsRuntimeHost.errorSentinel("Source timed out waiting for a response.")
        }

        // Preserve explicit error sentinel emitted by LnReaderRuntimeHost.
        JsRuntimeHost.extractError(result)?.let { return result }

        // Surface hidden JS/HTTP/Cloudflare failures when a source catches errors and returns [].
        if (JsRuntimeHost.isEmptyPayload(result)) {
            val err = readContextError(ctx, errorReadScript) ?: lastFetchError ?: lastJsException
            if (!err.isNullOrBlank()) return JsRuntimeHost.errorSentinel(err)
        }

        return result
    }

    private fun readContextError(ctx: JSContext, errorReadScript: String): String? {
        return ctx.evaluateScript(errorReadScript)?.toString()
            ?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
    }

    private suspend fun pump(ctx: JSContext) {
        repeat(8) {
            ctx.evaluateScript(JsRuntimeHost.drainTimers())
            val queueJson = ctx.evaluateScript(JsRuntimeHost.readFetchQueue())?.toString() ?: "[]"
            if (queueJson.isBlank() || queueJson == "[]" || queueJson == "undefined" || queueJson == "null") return
            ctx.evaluateScript(JsRuntimeHost.clearFetchQueue())
            val requests = JsRuntimeHost.parseFetchQueue(queueJson)
            if (requests.isEmpty()) return
            for (request in requests) {
                val response = performFetch(request)
                ctx.evaluateScript(
                    JsRuntimeHost.deliverFetch(
                        id = request.id,
                        status = response.status,
                        url = response.url,
                        body = response.body,
                        headers = response.headers,
                    )
                )
            }
        }
    }

    private suspend fun performFetch(request: JsFetchRequest): JsHttpResponse {
        val methodName = request.method.ifBlank { "GET" }.uppercase()
        val hasUserAgent = request.headers.keys.any { it.equals(HttpHeaders.UserAgent, ignoreCase = true) }
        val effectiveUserAgent = request.headers.entries
            .firstOrNull { it.key.equals(HttpHeaders.UserAgent, ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }
            ?: USER_AGENT
        val host = safeHost(request.url)

        return try {
            val response = httpClients.default.request(request.url) {
                method = HttpMethod.parse(methodName)
                request.headers.forEach { (name, value) -> header(name, value) }
                if (!hasUserAgent) header(HttpHeaders.UserAgent, effectiveUserAgent)
                if (request.headers.keys.none { it.equals(HttpHeaders.Accept, ignoreCase = true) }) {
                    header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.8,*/*;q=0.7")
                }
                if (request.headers.keys.none { it.equals(HttpHeaders.AcceptLanguage, ignoreCase = true) }) {
                    header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
                }
                if (request.body.isNotEmpty()) setBody(request.body)
            }
            val headers = buildMap {
                response.headers.forEach { name, values -> put(name, values.joinToString(",")) }
            }
            val body = response.bodyAsText()
            val status = response.status.value

            if (JsRuntimeHost.isCloudflareChallenge(status, headers, body)) {
                if (methodName == "GET") {
                    val webViewResponse = tryWebViewFallback(request, effectiveUserAgent)
                    if (webViewResponse != null) return webViewResponse
                }
                lastFetchError = "Cloudflare blocked $host (HTTP $status). This site requires a browser challenge."
            } else if (status >= 400) {
                lastFetchError = "HTTP $status from $host"
            }

            JsHttpResponse(status, body, headers, response.request.url.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: e::class.simpleName ?: "Request failed"
            lastFetchError = "Network error reaching $host: $msg"
            ireader.core.log.Log.debug { "[JSCatalogLoader] fetch ${request.url}: $msg" }
            JsHttpResponse(0, "", emptyMap(), request.url)
        }
    }

    private suspend fun tryWebViewFallback(
        request: JsFetchRequest,
        userAgent: String,
    ): JsHttpResponse? {
        return try {
            val result = BrowserEngine().fetch(
                url = request.url,
                selector = null,
                headers = request.headers,
                timeout = WEBVIEW_TIMEOUT_MS,
                userAgent = userAgent,
            )
            if (result.error != null || result.statusCode !in 200..299 || result.responseBody.isBlank()) {
                return null
            }
            val unwrapped = JsRuntimeHost.unwrapWebViewBody(result.responseBody)
            if (JsRuntimeHost.isCloudflareChallenge(result.statusCode, emptyMap(), unwrapped)) {
                return null
            }
            val contentType = if (unwrapped.trimStart().startsWith('{') || unwrapped.trimStart().startsWith('[')) {
                "application/json; charset=utf-8"
            } else {
                "text/html; charset=utf-8"
            }
            JsHttpResponse(
                status = 200,
                body = unwrapped,
                headers = mapOf("content-type" to contentType),
                url = request.url,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ireader.core.log.Log.debug { "[JSCatalogLoader] WKWebView fallback failed for ${request.url}: ${e.message}" }
            null
        }
    }

    private fun safeHost(url: String): String = try {
        Url(url).host.ifBlank { url }
    } catch (_: Exception) {
        url
    }

    override fun loadSystemCatalog(pkgName: String): CatalogInstalled.SystemWide? = null

    private fun loadBundledFile(filename: String): String {
        val bundle = NSBundle.mainBundle
        val name = filename.substringBeforeLast(".")
        val ext = filename.substringAfterLast(".")
        val path = bundle.pathForResource(name, ext)

        return if (path != null) {
            NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null) as? String ?: ""
        } else {
            ireader.core.log.Log.debug { "[JSCatalogLoader] Bundled file not found: $filename" }
            ""
        }
    }

    private sealed class LoadedSource {
        data class LnReader(val ctx: JSContext) : LoadedSource()
        data class IReader(val ctx: JSContext) : LoadedSource()
        data class Error(val message: String) : LoadedSource()
    }

    private companion object {
        const val WEBVIEW_TIMEOUT_MS = 15_000L
        const val USER_AGENT =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
    }
}

private data class JsHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val url: String,
)
