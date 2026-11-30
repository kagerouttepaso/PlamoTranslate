package app.plamotranslate.desktop

import app.plamotranslate.pipeline.models.ModelFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

internal object VerifiedSpeechFiles {
    private data class Stamp(val size: Long, val modified: FileTime, val fileKey: Any?, val digest: String)
    private data class Receipt(val stamp: Stamp, val matches: Boolean)
    private val receipts = ConcurrentHashMap<Path, Receipt>()

    fun matches(path: Path, model: ModelFile, verify: Boolean): Boolean {
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java)
        } catch (_: IOException) {
            return false
        }
        if (!attributes.isRegularFile || attributes.size() != model.size) return false
        val stamp = Stamp(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey(), model.sha256)
        receipts[path]?.takeIf { it.stamp == stamp }?.let { return it.matches }
        if (!verify) return true
        val matches = DesktopModelDownloads.verifyBytes(path, model.size, model.sha256) {}
        receipts[path] = Receipt(stamp, matches)
        return matches
    }
}
