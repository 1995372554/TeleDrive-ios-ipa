package com.drdisagree.teledrive.core.files

import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.DT_DIR
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rmdir

/**
 * Deletes a directory tree with plain POSIX calls.
 *
 * TDLib's pre-1.8.6 key handshake converts an existing database in place, and that conversion
 * fails on a database created before the key existed. The recovery is to delete `tdlib-db` and
 * let TDLib create a fresh encrypted one. There is no TDLib request that deletes the database,
 * and Foundation bindings would add another unverifiable surface, so the wipe is done with
 * opendir/readdir/remove - the same calls the log sink already leans on.
 */
object DatabaseWiper {

    /** Deletes [path] and everything below it. Missing paths succeed silently. */
    fun wipe(path: String) {
        memScoped {
            val dir = opendir(path) ?: return
            try {
                val entry = allocPointerTo<platform.posix.dirent>()
                while (true) {
                    val item = readdir(dir) ?: break
                    val name = item.pointed.d_name.toKString()
                    if (name == "." || name == "..") continue
                    val child = if (path.endsWith("/")) path + name else "$path/$name"
                    if (item.pointed.d_type == DT_DIR) {
                        wipe(child)
                    } else {
                        remove(child)
                    }
                }
            } finally {
                closedir(dir)
            }
            rmdir(path)
        }
    }
}
