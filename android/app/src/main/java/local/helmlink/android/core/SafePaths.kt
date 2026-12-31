package local.helmlink.android.core

import java.io.File

/**
 * Path-traversal-proof file naming and confinement helpers shared by
 * Controller downloads (ViewerScreen) and Phone Host uploads (PhoneHostBridge).
 */
object SafePaths {
    const val MAX_TRANSFER_BYTES: Long = 256L * 1024L * 1024L // 256 MB per file transfer

    fun sanitizeFileName(raw: String): String {
        var n = raw
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[<>:\"|?*\\x00-\\x1f]"), "_")
            .trim()
            .replaceFirst(Regex("^\\.+"), "")
        if (n.isEmpty() || n == "." || n == "..") {
            n = "file-${System.currentTimeMillis()}"
        }
        return n.take(200)
    }

    fun resolveInside(baseDir: File, candidate: File): File {
        val base = baseDir.canonicalFile
        val resolved = candidate.canonicalFile
        if (resolved.path != base.path && !resolved.path.startsWith(base.path + File.separator)) {
            throw SecurityException("Path traversal outside allowed folder is blocked")
        }
        return resolved
    }

    fun resolveUniqueChild(baseDir: File, rawName: String): File {
        if (!baseDir.exists()) baseDir.mkdirs()
        val safe = sanitizeFileName(rawName)
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var target = resolveInside(baseDir, File(baseDir, safe))
        var i = 1
        while (target.exists()) {
            target = resolveInside(baseDir, File(baseDir, "$stem ($i)$ext"))
            i++
        }
        return target
    }
}
