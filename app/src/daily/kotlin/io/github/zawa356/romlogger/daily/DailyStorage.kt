package io.github.zawa356.romlogger.daily

import android.content.SharedPreferences
import io.github.zawa356.romlogger.core.vehicle.daily.SafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * App-private definition catalog directory (filesDir/definitions). Writes go to a temp file
 * in the same directory, are fsynced, then renamed over the old file: a failed import never
 * leaves a half-written catalog and the old one stays readable.
 */
class AndroidDefinitionFiles(private val dir: File) : DefinitionFiles {
    private fun file(name: String): File {
        require(NAME.matches(name)) { "invalid catalog file name" }
        return File(dir, name)
    }

    override fun read(name: String): ByteArray? = file(name).takeIf { it.isFile }?.readBytes()

    override fun writeAtomically(name: String, bytes: ByteArray) {
        val target = file(name)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create catalog directory")
        val tmp = File(dir, "$name.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) throw IOException("rename failed")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun delete(name: String) {
        val f = file(name)
        if (f.exists() && !f.delete()) throw IOException("delete failed")
    }

    private companion object {
        val NAME = Regex("[A-Za-z0-9_.-]{1,64}")
    }
}

/** Owner safety acknowledgement version in the app's private preferences (commit = durable). */
class PrefsSafetyAckStore(private val prefs: SharedPreferences) : SafetyAckStore {
    override fun readAcknowledgedVersion(): Int? =
        prefs.getInt(KEY, 0).takeIf { it > 0 }

    override fun writeAcknowledgedVersion(version: Int?): Boolean =
        (if (version == null) prefs.edit().remove(KEY) else prefs.edit().putInt(KEY, version)).commit()

    private companion object {
        const val KEY = "safety_ack_version"
    }
}
