package ireader.domain.usecases.file

import ireader.domain.models.common.Uri
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.Source
import okio.buffer

/**
 * iOS implementation of [FileSaver] backed by Okio's [FileSystem.SYSTEM].
 */
class IosFileSaver : FileSaver {

    private val fileSystem = FileSystem.SYSTEM

    override fun save(uri: Uri, byteArray: ByteArray) {
        val path = uri.path.toPath()
        path.parent?.let { fileSystem.createDirectories(it) }
        fileSystem.sink(path).buffer().use { sink ->
            sink.write(byteArray)
        }
    }

    override fun validate(uri: Uri): Boolean =
        fileSystem.exists(uri.path.toPath())

    override fun read(uri: Uri): ByteArray {
        val path = uri.path.toPath()
        return fileSystem.source(path).buffer().use { source ->
            source.readByteArray()
        }
    }

    override fun readSource(uri: Uri): Source =
        fileSystem.source(uri.path.toPath())
}
