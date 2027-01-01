package ireader.data.catalog.impl

import ireader.core.source.CatalogSource
import ireader.core.source.model.ChapterInfo
import ireader.core.source.model.Command
import ireader.core.source.model.CommandList
import ireader.core.source.model.Filter
import ireader.core.source.model.FilterList
import ireader.core.source.model.Listing
import ireader.core.source.model.MangaInfo
import ireader.core.source.model.MangasPageInfo
import ireader.core.source.model.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Wrapper that bridges a JavaScript source to the Kotlin CatalogSource interface.
 * 
 * This class delegates all source operations to the JavaScript runtime via IosCatalogLoader.
 */
class JsSourceWrapper(
    private val sourceId: String,
    private val info: JsSourceInfo,
    private val loader: IosCatalogLoader
) : CatalogSource {
    
    private val json = Json { 
        ignoreUnknownKeys = true 
        encodeDefaults = true
    }
    
    override val id: Long = info.id
    override val name: String = info.name
    override val lang: String = info.lang
    
    val baseUrl: String = info.baseUrl
    
    override suspend fun getMangaList(sort: Listing?, page: Int): MangasPageInfo {
        return withContext(Dispatchers.Default) {
            val showLatest = sort?.name.equals("Latest", ignoreCase = true)
            val resultJson = loader.jsSearch(sourceId, "", page, showLatest = showLatest)
            throwIfJsError(resultJson)
            json.decodeFromString<MangasPageInfo>(resultJson)
        }
    }
    
    override suspend fun getMangaList(filters: FilterList, page: Int): MangasPageInfo {
        return withContext(Dispatchers.Default) {
            val query = filters.filterIsInstance<Filter.Title>()
                .firstOrNull()?.value ?: ""
            val resultJson = loader.jsSearch(sourceId, query, page, showLatest = false)
            throwIfJsError(resultJson)
            json.decodeFromString<MangasPageInfo>(resultJson)
        }
    }
    
    override suspend fun getMangaDetails(manga: MangaInfo, commands: List<Command<*>>): MangaInfo {
        return withContext(Dispatchers.Default) {
            val bookJson = json.encodeToString(MangaInfo.serializer(), manga)
            val resultJson = loader.jsGetDetails(sourceId, bookJson)
            throwIfJsError(resultJson)
            try {
                json.decodeFromString<MangaInfo>(resultJson)
            } catch (e: Exception) {
                ireader.core.log.Log.debug { "[JsSourceWrapper] getMangaDetails decode error: ${e.message}" }
                manga
            }
        }
    }
    
    override suspend fun getChapterList(manga: MangaInfo, commands: List<Command<*>>): List<ChapterInfo> {
        return withContext(Dispatchers.Default) {
            val bookJson = json.encodeToString(MangaInfo.serializer(), manga)
            val resultJson = loader.jsGetChapters(sourceId, bookJson)
            throwIfJsError(resultJson)
            json.decodeFromString<List<ChapterInfo>>(resultJson)
        }
    }
    
    override suspend fun getPageList(chapter: ChapterInfo, commands: List<Command<*>>): List<Page> {
        return withContext(Dispatchers.Default) {
            val chapterJson = json.encodeToString(ChapterInfo.serializer(), chapter)
            val resultJson = loader.jsGetContent(sourceId, chapterJson)
            throwIfJsError(resultJson)
            json.decodeFromString<List<Page>>(resultJson)
        }
    }

    private fun throwIfJsError(resultJson: String) {
        ireader.data.catalog.js.JsRuntimeHost.extractError(resultJson)?.let { message ->
            throw RuntimeException(message)
        }
    }
    
    override fun getListings(): List<Listing> {
        // JS sources typically support Popular and Latest
        return listOf(
            object : Listing("Popular") {},
            object : Listing("Latest") {}
        )
    }
    
    override fun getFilters(): FilterList {
        // Basic filter support - title search
        return listOf(Filter.Title())
    }
    
    override fun getCommands(): CommandList = emptyList()
}

/**
 * Source info parsed from JavaScript runtime.
 */
@Serializable
data class JsSourceInfo(
    val id: Long,
    val name: String,
    val lang: String,
    val baseUrl: String = ""
)
