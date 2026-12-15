package dev.wrey.app.data

import android.content.Context
import dev.wrey.app.util.sha256Hex
import java.io.File

/**
 * Module asset bytes live on disk (Room's CursorWindow caps rows at ~2 MB, blobs would break).
 * Layout: <root>/<moduleId>/<relPath>; every file is written temp + rename and verified by sha256.
 */
class AssetStore(context: Context) {

    private val root: File = File(context.filesDir, "module_assets").apply { mkdirs() }

    fun fileFor(moduleId: String, relPath: String): File {
        require(!relPath.contains("..") && !relPath.startsWith('/')) { "bad asset path: $relPath" }
        val dir = File(root, moduleId)
        return File(dir, relPath)
    }

    /** Atomically write one asset; returns the sha256 it verified against, or null on mismatch. */
    fun write(moduleId: String, relPath: String, contentType: String, expectedSha256: String, bytes: ByteArray): Boolean {
        val actual = sha256Hex(bytes)
        if (actual != expectedSha256) return false
        val target = fileFor(moduleId, relPath)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.tmp-${System.nanoTime()}")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            return false
        }
        return true
    }

    /** Swap a module's bundle: delete files not referenced by the new set. Call only after all writes verified. */
    fun prune(moduleId: String, keepRelPaths: Set<String>) {
        val dir = File(root, moduleId)
        if (!dir.exists()) return
        dir.walkBottomUp().filter { it.isFile }.forEach { file ->
            val rel = file.relativeTo(dir).invariantSeparatorsPath
            if (rel !in keepRelPaths) file.delete()
        }
    }

    fun deleteModule(moduleId: String) {
        File(root, moduleId).deleteRecursively()
    }

    fun readAll(moduleId: String, relPath: String): ByteArray? {
        val f = fileFor(moduleId, relPath)
        return if (f.isFile) f.readBytes() else null
    }
}
