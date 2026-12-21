package io.github.zawa356.romlogger.core.vehicle.product

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private val SAFE_NAME = Regex("^[A-Za-z0-9_.-]{1,128}$")

private fun checkName(name: String) {
    require(SAFE_NAME.matches(name) && name != "." && name != "..") { "invalid definition file name" }
}

/**
 * [DefinitionFiles] in a private directory (Android: `filesDir/definitions`). Writes go to a
 * temp file in the same directory, are fsynced and then renamed over the target (atomic move
 * where supported). Only plain file names are accepted (no paths).
 */
class DirectoryDefinitionFiles(private val dir: File) : DefinitionFiles {
    override fun read(name: String): ByteArray? {
        checkName(name)
        val f = File(dir, name)
        return if (f.isFile) f.readBytes() else null
    }

    override fun writeAtomically(name: String, bytes: ByteArray) {
        checkName(name)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create definition directory")
        val tmp = File.createTempFile(".$name.", ".tmp", dir)
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            val target = File(dir, name).toPath()
            try {
                Files.move(tmp.toPath(), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun delete(name: String) {
        checkName(name)
        File(dir, name).delete()
    }
}

/** In-memory [DefinitionFiles] (tests, process-local synthetic use). */
class InMemoryDefinitionFiles : DefinitionFiles {
    private val map = LinkedHashMap<String, ByteArray>()

    @Synchronized override fun read(name: String): ByteArray? { checkName(name); return map[name]?.copyOf() }

    @Synchronized override fun writeAtomically(name: String, bytes: ByteArray) { checkName(name); map[name] = bytes.copyOf() }

    @Synchronized override fun delete(name: String) { checkName(name); map.remove(name) }

    @Synchronized fun names(): Set<String> = map.keys.toSet()
}
