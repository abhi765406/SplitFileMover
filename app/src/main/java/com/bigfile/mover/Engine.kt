package com.bigfile.mover

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Copy / move / split / merge engine. All writes go to a temp name and are renamed only after size + SHA-256 checks. */
object Engine {
    const val FAT_MAX = 4294967295L        // biggest file FAT32 can store
    const val PART = 2147483648L           // split part size: 2 GiB
    private const val OCT = "application/octet-stream"
    class Cancelled : Exception()
    class Dest(val uri: Uri, val vol: String?, val kind: String)
    class Group(val base: String, val nums: List<Int>, val parts: List<DocumentFile>, val manifest: DocumentFile?)

    @Volatile var running = false
    @Volatile var cancel = false
    @Volatile var phase = "idle"
    @Volatile var cur = ""
    @Volatile var done = 0L
    @Volatile var total = 0L
    @Volatile var idx = 0
    @Volatile var count = 0
    @Volatile var speed = 0L
    val log: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    var sources: List<Uri> = emptyList()
    var copyDest: Dest? = null
    var mergeDest: Dest? = null
    var mergeGroups: List<Group> = emptyList()
    private var t0 = 0L
    private var b0 = 0L

    fun L(s: String) { log.add(s); while (log.size > 300) log.removeAt(0) }
    fun fmt(b: Long): String = when {
        b >= 1L shl 30 -> String.format("%.2f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format("%.1f MB", b / 1048576.0)
        else -> "$b B"
    }
    private fun hex(b: ByteArray) = b.joinToString("") { String.format("%02x", it) }
    private fun sha() = MessageDigest.getInstance("SHA-256")

    fun info(cr: ContentResolver, u: Uri): Pair<String, Long> {
        var name = "file"; var size = -1L
        cr.query(u, null, null, null, null)?.use {
            if (it.moveToFirst()) {
                val n = it.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (n >= 0) name = it.getString(n)
                val s = it.getColumnIndex(OpenableColumns.SIZE); if (s >= 0 && !it.isNull(s)) size = it.getLong(s)
            }
        }
        return name to size
    }

    fun detect(u: Uri): Dest {
        val vol = Vol.volId(u)
        return Dest(u, vol, if (vol == "primary") "ok" else Vol.kind(vol?.let { Vol.mountType(it) }))
    }

    fun freeBytes(vol: String?): Long = try {
        if (vol == null || vol == "primary") StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        else StatFs("/storage/$vol").availableBytes
    } catch (e: Exception) { -1L }

    private fun begin(n: Int) { running = true; cancel = false; log.clear(); count = n; idx = 0; phase = "starting"; done = 0; total = 0; speed = 0; t0 = System.nanoTime(); b0 = 0 }
    private fun end(ok: Int) { running = false; phase = "done"; L("Finished: $ok of $count OK") }
    private fun meter() { val t = System.nanoTime(); if (t - t0 > 1_000_000_000L) { speed = (done - b0) * 1_000_000_000L / (t - t0); t0 = t; b0 = done } }
    private fun tooLarge(e: Exception): Boolean { val m = e.message ?: ""; return m.contains("EFBIG") || m.contains("too large", true) }
    private fun friendly(e: Exception): String {
        val m = e.message ?: e.toString()
        return when {
            tooLarge(e) -> "The card's file system (FAT32) cannot hold a file this big."
            m.contains("ENOSPC") || m.contains("No space", true) -> "Not enough free space."
            else -> m
        }
    }
    private fun unique(tree: DocumentFile, name: String): String {
        if (tree.findFile(name) == null) return name
        val dot = name.lastIndexOf('.').let { if (it <= 0) name.length else it }
        var i = 1
        while (tree.findFile(name.substring(0, dot) + " ($i)" + name.substring(dot)) != null) i++
        return name.substring(0, dot) + " ($i)" + name.substring(dot)
    }
    private fun openOut(cr: ContentResolver, f: DocumentFile): ParcelFileDescriptor.AutoCloseOutputStream =
        ParcelFileDescriptor.AutoCloseOutputStream(cr.openFileDescriptor(f.uri, "w") ?: throw IOException("Cannot open the destination file"))

    // ---------------------------------------------------------------- COPY / MOVE / SPLIT
    fun runCopy(ctx: Context, move: Boolean, verify: Boolean, forceSplit: Boolean, tick: () -> Unit) {
        val cr = ctx.contentResolver
        val dest = copyDest
        val tree = dest?.let { DocumentFile.fromTreeUri(ctx, it.uri) }
        begin(sources.size); var ok = 0
        try {
            if (dest == null || tree == null || !tree.canWrite()) { L("❌ Cannot write to the destination folder"); return }
            for ((i, src) in sources.withIndex()) {
                idx = i + 1
                val (name, size) = info(cr, src)
                cur = name; total = size; done = 0; speed = 0; phase = "copying"
                try {
                    if (size < 0) throw IOException("Unknown file size")
                    val free = freeBytes(dest.vol)
                    if (free in 0 until size) throw IOException("Not enough free space (free ${fmt(free)}, need ${fmt(size)})")
                    var split = forceSplit || (dest.kind == "fat" && size > FAT_MAX)
                    if (!split) {
                        try { copyWhole(cr, tree, src, name, size, verify, tick) }
                        catch (e: Cancelled) { throw e }
                        catch (e: Exception) {
                            if (size > FAT_MAX && tooLarge(e)) { L("ℹ The card refused a single big file - switching to split mode"); split = true; done = 0 } else throw e
                        }
                    }
                    if (split) copySplit(cr, tree, src, name, size, verify, tick)
                    if (move) {
                        try { if (DocumentsContract.deleteDocument(cr, src)) L("🗑 original removed") else L("⚠ copied OK, but the original could not be deleted") }
                        catch (e: Exception) { L("⚠ copied OK, but the original could not be deleted") }
                    }
                    ok++
                } catch (e: Cancelled) { throw e } catch (e: Exception) { L("❌ $name: " + friendly(e)) }
            }
        } catch (e: Cancelled) { L("⏹ Cancelled - unfinished files removed") } finally { end(ok) }
    }

    private fun copyWhole(cr: ContentResolver, tree: DocumentFile, src: Uri, name: String, size: Long, verify: Boolean, tick: () -> Unit) {
        val finalName = unique(tree, name)
        tree.findFile("$finalName.part")?.delete()
        val out = tree.createFile(OCT, "$finalName.part") ?: throw IOException("Cannot create a file on the destination")
        var good = false
        try {
            val md = sha(); val buf = ByteArray(4 shl 20)
            (cr.openInputStream(src) ?: throw IOException("Cannot open the source file")).use { ins ->
                openOut(cr, out).use { os ->
                    while (true) {
                        if (cancel) throw Cancelled()
                        val n = ins.read(buf); if (n < 0) break
                        os.write(buf, 0, n); if (verify) md.update(buf, 0, n)
                        done += n; meter(); tick()
                    }
                    os.flush(); os.fd.sync()
                }
            }
            if (out.length() != size) throw IOException("Size mismatch: expected $size, card has ${out.length()}")
            if (verify) {
                phase = "verifying"; done = 0; val md2 = sha()
                (cr.openInputStream(out.uri) ?: throw IOException("Cannot re-read the copy")).use { ins ->
                    while (true) { if (cancel) throw Cancelled(); val n = ins.read(buf); if (n < 0) break; md2.update(buf, 0, n); done += n; meter(); tick() }
                }
                if (!md.digest().contentEquals(md2.digest())) throw IOException("Checksum mismatch: the copy is not identical")
            }
            if (!out.renameTo(finalName)) throw IOException("Could not rename the finished file")
            good = true
        } finally { if (!good) try { out.delete() } catch (e: Exception) { } }
        L("✓ $finalName (${fmt(size)})" + if (verify) " - verified" else "")
    }

    private fun copySplit(cr: ContentResolver, tree: DocumentFile, src: Uri, name: String, size: Long, verify: Boolean, tick: () -> Unit) {
        val parts = maxOf(1L, (size + PART - 1) / PART).toInt()
        val whole = sha(); val hashes = ArrayList<ByteArray>(); val buf = ByteArray(4 shl 20)
        L("✂ Splitting $name into $parts part(s) of up to ${fmt(PART)}")
        (cr.openInputStream(src) ?: throw IOException("Cannot open the source file")).use { ins ->
            for (k in 1..parts) {
                val pname = name + "." + String.format("%03d", k)
                val expected = minOf(PART, size - (k - 1) * PART)
                val existing = tree.findFile(pname)
                val skip = existing != null && existing.length() == expected     // resume: part already complete
                val md = sha()
                var out: DocumentFile? = null
                var os: ParcelFileDescriptor.AutoCloseOutputStream? = null
                if (!skip) {
                    existing?.delete(); tree.findFile("$pname.tmp")?.delete()
                    out = tree.createFile(OCT, "$pname.tmp") ?: throw IOException("Cannot create a file on the destination")
                    os = openOut(cr, out)
                }
                var good = false
                try {
                    var left = expected
                    while (left > 0) {
                        if (cancel) throw Cancelled()
                        val n = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw IOException("The source ended early")
                        whole.update(buf, 0, n); md.update(buf, 0, n); os?.write(buf, 0, n)
                        left -= n; done += n; meter(); tick()
                    }
                    if (os != null) { os.flush(); os.fd.sync(); os.close() }
                    if (out != null) {
                        if (out.length() != expected) throw IOException("Part $k has the wrong size")
                        if (!out.renameTo(pname)) throw IOException("Could not rename part $k")
                    }
                    good = true
                } finally { if (!good) { try { os?.close() } catch (e: Exception) { }; try { out?.delete() } catch (e: Exception) { } } }
                hashes.add(md.digest())
                L((if (skip) "↷ " else "✓ ") + pname + " (${fmt(expected)})" + if (skip) " already on card" else "")
            }
        }
        if (verify) {
            phase = "verifying"; done = 0
            for (k in 1..parts) {
                val pname = name + "." + String.format("%03d", k)
                val f = tree.findFile(pname) ?: throw IOException("$pname vanished")
                val md = sha()
                (cr.openInputStream(f.uri) ?: throw IOException("Cannot re-read $pname")).use { ins ->
                    while (true) { if (cancel) throw Cancelled(); val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n); done += n; meter(); tick() }
                }
                if (!md.digest().contentEquals(hashes[k - 1])) throw IOException("$pname failed verification")
            }
        }
        val mname = "$name.manifest.txt"
        tree.findFile(mname)?.delete()
        val mf = tree.createFile("text/plain", mname) ?: throw IOException("Cannot write the manifest")
        val text = "GFM1\nname=$name\nsize=$size\npartSize=$PART\nparts=$parts\nsha256=${hex(whole.digest())}\n"
        (cr.openOutputStream(mf.uri) ?: throw IOException("Cannot write the manifest")).use { it.write(text.toByteArray()) }
        L("✓ $name split OK" + (if (verify) " - verified" else "") + ". Merge later with this app (on internal storage or an exFAT card) or on a PC.")
    }

    // ---------------------------------------------------------------- MERGE
    fun scan(ctx: Context, treeUri: Uri): List<Group> {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri) ?: return emptyList()
        val files = tree.listFiles(); val rx = Regex("^(.*)\\.(\\d{3})$")
        val map = HashMap<String, MutableList<Pair<Int, DocumentFile>>>()
        for (f in files) {
            val n = f.name ?: continue
            val m = rx.find(n) ?: continue
            map.getOrPut(m.groupValues[1]) { ArrayList() }.add(m.groupValues[2].toInt() to f)
        }
        return map.filter { e -> e.value.any { it.first == 1 } }.map { (base, list) ->
            val s = list.sortedBy { it.first }
            Group(base, s.map { it.first }, s.map { it.second }, files.firstOrNull { it.name == "$base.manifest.txt" })
        }.sortedBy { it.base }
    }

    private fun readManifest(cr: ContentResolver, f: DocumentFile): Map<String, String>? = try {
        cr.openInputStream(f.uri)!!.use { it.bufferedReader().readLines() }.filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
    } catch (e: Exception) { null }

    fun runMerge(ctx: Context, deleteParts: Boolean, tick: () -> Unit) {
        val cr = ctx.contentResolver
        val dest = mergeDest
        val tree = dest?.let { DocumentFile.fromTreeUri(ctx, it.uri) }
        begin(mergeGroups.size); var ok = 0
        try {
            if (dest == null || tree == null || !tree.canWrite()) { L("❌ Cannot write to the output folder"); return }
            for ((i, g) in mergeGroups.withIndex()) {
                idx = i + 1; cur = g.base; phase = "merging"; done = 0; speed = 0
                try {
                    if (g.nums != (1..g.nums.size).toList()) throw IOException("Parts are not 001..${g.nums.size} without gaps (a part is missing)")
                    val mf = g.manifest?.let { readManifest(cr, it) }
                    val sizeNow = g.parts.sumOf { it.length() }
                    total = sizeNow
                    if (mf != null && mf["size"]?.toLongOrNull() != sizeNow) throw IOException("Parts add up to ${fmt(sizeNow)} but the original was ${mf["size"]} bytes (a part is missing or damaged)")
                    if (dest.kind == "fat" && sizeNow > FAT_MAX) throw IOException("The output folder is on a FAT32 card, which cannot hold ${fmt(sizeNow)}. Choose internal storage or an exFAT card.")
                    val free = freeBytes(dest.vol)
                    if (free in 0 until sizeNow) throw IOException("Not enough free space (free ${fmt(free)}, need ${fmt(sizeNow)})")
                    val finalName = unique(tree, mf?.get("name") ?: g.base)
                    tree.findFile("$finalName.merging")?.delete()
                    val out = tree.createFile(OCT, "$finalName.merging") ?: throw IOException("Cannot create the output file")
                    var good = false
                    try {
                        val md = sha(); val buf = ByteArray(4 shl 20)
                        openOut(cr, out).use { os ->
                            for (p in g.parts) {
                                (cr.openInputStream(p.uri) ?: throw IOException("Cannot open ${p.name}")).use { ins ->
                                    while (true) {
                                        if (cancel) throw Cancelled()
                                        val n = ins.read(buf); if (n < 0) break
                                        os.write(buf, 0, n); md.update(buf, 0, n); done += n; meter(); tick()
                                    }
                                }
                            }
                            os.flush(); os.fd.sync()
                        }
                        if (out.length() != sizeNow) throw IOException("Merged size is wrong")
                        val want = mf?.get("sha256")
                        if (want != null && want != hex(md.digest())) throw IOException("Checksum does not match the original: a part is damaged")
                        if (!out.renameTo(finalName)) throw IOException("Could not rename the merged file")
                        good = true
                    } finally { if (!good) try { out.delete() } catch (e: Exception) { } }
                    L("✓ $finalName merged (${fmt(sizeNow)})" + if (mf != null) " - checksum matches the original" else " - no manifest, size only")
                    if (deleteParts) { g.parts.forEach { try { it.delete() } catch (e: Exception) { } }; try { g.manifest?.delete() } catch (e: Exception) { }; L("🗑 parts removed") }
                    ok++
                } catch (e: Cancelled) { throw e } catch (e: Exception) { L("❌ ${g.base}: " + friendly(e)) }
            }
        } catch (e: Cancelled) { L("⏹ Cancelled - unfinished file removed") } finally { end(ok) }
    }
}

/** Volume helpers (kept in this file so the project has no extra file to lose). */
private object Vol {
    fun volId(tree: Uri): String? = try { DocumentsContract.getTreeDocumentId(tree).substringBefore(':') } catch (e: Exception) { null }

    /** Real file-system type of a removable volume from /proc/mounts (null if unreadable). */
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

    /** fat | exfat | ok | unknown (Samsung 'sdfat' can be FAT32 or exFAT, so it is 'unknown') */
    fun kind(type: String?): String = when (type?.lowercase()) {
        "vfat", "msdos", "fat", "fat32" -> "fat"
        "exfat", "texfat" -> "exfat"
        "ext4", "f2fs" -> "ok"
        else -> "unknown"
    }
}
