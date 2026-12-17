package no.grblcommander.filesystem.grbl

import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry

internal interface ListProvider {
    suspend fun mounts(epoch: Long): List<GrblStorageReports.Mount>
    fun supports(path: String): Boolean
    suspend fun list(folder: GrblFolder, epoch: Long): List<FileSystemEntry>
}

internal interface FileReader {
    fun supports(mount: GrblStorageReports.Mount): Boolean
    fun supports(path: String): Boolean
    suspend fun read(mount: GrblStorageReports.Mount, path: String, epoch: Long): ByteArray
}

internal interface FileWriter {
    fun supports(mount: GrblStorageReports.Mount): Boolean
    fun supports(name: String, target: String): Boolean
    suspend fun write(folder: GrblFolder, name: String, content: ByteArray, replace: Boolean): File
}
