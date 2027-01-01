package ireader.domain.usecases.files

import ireader.domain.storage.CacheManager
import ireader.domain.storage.StorageManager
import okio.Path

/**
 * iOS implementation of [GetSimpleStorage] delegating to [StorageManager] and [CacheManager].
 */
class IosGetSimpleStorage(
    private val storageManager: StorageManager,
    private val cacheManager: CacheManager,
) : GetSimpleStorage {

    override val mainIReaderDir: Path
        get() = storageManager.appDirectory

    override fun ireaderDirectory(dirName: String): Path =
        storageManager.getSubDirectory(dirName)

    override fun extensionDirectory(): Path =
        storageManager.extensionsDirectory

    override fun cacheExtensionDir(): Path =
        cacheManager.extensionCacheDirectory

    override fun ireaderCacheDir(): Path =
        cacheManager.cacheDirectory

    override val backupDirectory: Path
        get() = storageManager.backupDirectory

    override val booksDirectory: Path
        get() = storageManager.booksDirectory

    override val automaticBackupDirectory: Path
        get() = storageManager.automaticBackupDirectory

    override fun checkPermission(): Boolean = storageManager.hasStoragePermission()

    override fun createIReaderDir() {
        storageManager.initializeDirectories()
    }

    override fun createNoMediaFile() {
        storageManager.preventMediaIndexing()
    }

    override fun clearImageCache() {
        cacheManager.clearImageCache()
    }

    override fun clearCache() {
        cacheManager.clearAllCache()
    }

    override fun getCacheSize(): String = cacheManager.getCacheSize()
}
