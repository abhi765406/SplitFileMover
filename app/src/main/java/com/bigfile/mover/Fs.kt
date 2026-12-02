package com.bigfile.mover

import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

object Fs {
    fun volId(tree: Uri): String? = try { DocumentsContract.getTreeDocumentId(tree).substringBefore(':') } catch (e: Exception) { null }

    /** Real file-system type of a removable volume, read from /proc/mounts (null if not readable). */
    fun mountType(vol: String): String? {
        var best: String? = null
        try {
            File("/proc/mounts").forEachLine { l ->
                val p = l.split(' ')
                if (p.size > 2 && p[1].contains(vol, true) && p[2] != "fuse" && p[2] != "sdcardfs" && p[2] != "esdfs") best = p[2]
            }
        } catch (e: Exception) { }
        return best
    }

    /** fat | exfat | ok | unknown  (Samsung's 'sdfat' can be FAT32 or exFAT, so it is 'unknown') */
    fun kind(type: String?): String = when (type?.lowercase()) {
        "vfat", "msdos", "fat", "fat32" -> "fat"
        "exfat", "texfat" -> "exfat"
        "ext4", "f2fs" -> "ok"
        else -> "unknown"
    }
}
