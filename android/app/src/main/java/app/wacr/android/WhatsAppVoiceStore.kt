package app.wacr.android

import app.wacr.core.VoiceFile
import app.wacr.core.VoiceFileMatch
import java.io.File
import java.time.ZoneId

/**
 * Reads WhatsApp's voice-note folder only when this process can already list it.
 * No storage permission is requested: if the directory is not readable, the fallback is skipped.
 */
class WhatsAppVoiceStore {
    fun read(pkg: String, bubbleTime: String): Pair<ByteArray, String>? {
        val root = File("/storage/emulated/0/Android/media/$pkg/WhatsApp/Media/WhatsApp Voice Notes")
        if (!root.isDirectory || !root.canRead()) return null
        val files = ArrayList<VoiceFile>()
        try {
            root.walkTopDown().maxDepth(3).forEach { f ->
                if (!f.isFile) return@forEach
                val ext = f.extension.lowercase()
                if (ext !in AUDIO) return@forEach
                if (f.length() <= 0L || f.length() > VoiceInbox.MAX_BYTES) return@forEach
                files.add(VoiceFile(f.name, f.lastModified(), f.absolutePath))
            }
        } catch (_: Exception) {
            return null
        }
        val hit = VoiceFileMatch.pick(files, bubbleTime, System.currentTimeMillis(), ZoneId.systemDefault()) ?: return null
        val file = File(hit.path)
        val rootPath = root.absolutePath
        if (!file.isFile || !file.absolutePath.startsWith(rootPath)) return null
        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > VoiceInbox.MAX_BYTES) return null
        val mime = when (file.extension.lowercase()) {
            "ogg", "opus" -> "audio/ogg"
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            else -> "application/octet-stream"
        }
        return bytes to mime
    }

    companion object {
        private val AUDIO = setOf("opus", "ogg", "m4a", "mp3", "aac")
    }
}
