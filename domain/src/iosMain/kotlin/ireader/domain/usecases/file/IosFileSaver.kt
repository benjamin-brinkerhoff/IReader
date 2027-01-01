package ireader.domain.usecases.file

import ireader.domain.models.common.Uri
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.Source

/**
 * iOS implementation of [FileSaver] backed by Okio's [FileSystem.SYSTEM].
 */
class IosFileSaver : FileSaver {

    private val fileSystem = FileSystem.SYSTEM

    override fun save(uri: Uri, byteArray: ByteArray) {
        val path = uri.path.toPath()
        path.parent?.let { fileSystem.createDirectories(it) }
        fileSystem.write(path) {
            write(byteArray)
        }
    }

    override fun validate(uri: Uri): Boolean =
        fileSystem.exists(uri.path.toPath())

    override fun read(uri: Uri): ByteArray {
        return fileSystem.read(uri.path.toPath()) {
            readByteArray()
        }
    }

    override fun readSource(uri: Uri): Source =
        fileSystem.source(uri.path.toPath())
}
