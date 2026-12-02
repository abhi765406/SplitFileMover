package com.bigfile.mover

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private var sizes: List<Long> = emptyList()
    private lateinit var copyBox: LinearLayout
    private lateinit var mergeBox: LinearLayout
    private lateinit var tvFiles: TextView
    private lateinit var tvDest: TextView
    private lateinit var tvParts: TextView
    private lateinit var tvMDest: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var bar: ProgressBar
    private lateinit var cbSplit: CheckBox
    private lateinit var cbVerify: CheckBox
    private lateinit var cbMove: CheckBox
    private lateinit var cbDel: CheckBox
    private val ticker = object : Runnable { override fun run() { refresh(); h.postDelayed(this, 700) } }

    private fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "crash.txt").writeText(Log.getStackTraceString(e)) } catch (x: Exception) { }
            prev?.uncaughtException(t, e)
        }
        try { build(); showLastCrash() } catch (t: Throwable) { showFatal(t) }
    }

    private fun showFatal(t: Throwable) {
        val e = TextView(this).apply { text = "Startup error - please send a screenshot:\n\n" + Log.getStackTraceString(t); textSize = 11f; setTextIsSelectable(true); setPadding(32, 32, 32, 32) }
        setContentView(ScrollView(this).apply { addView(e) })
    }

    private fun showLastCrash() {
        val f = File(filesDir, "crash.txt"); if (!f.exists()) return
        val txt = f.readText(); f.delete()
        val e = TextView(this).apply { text = txt; textSize = 11f; setTextIsSelectable(true); setPadding(24, 24, 24, 24) }
        AlertDialog.Builder(this).setTitle("The app crashed last time").setView(ScrollView(this).apply { addView(e) }).setPositiveButton("OK", null).show()
    }

    private fun build() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun tv(t: String, sz: Float = 15f) = TextView(this).apply { text = t; textSize = sz; setPadding(0, pad / 2, 0, pad / 4) }
        fun btn(t: String, f: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false
            setOnClickListener { try { f() } catch (e: Exception) { toast("Error: " + e.message) } }
        }
        val root = col().apply { setPadding(pad, pad, pad, pad) }
        root.addView(tv("📦 Big File Mover", 22f))
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabs.addView(btn("Copy / Move / Split") { copyBox.visibility = View.VISIBLE; mergeBox.visibility = View.GONE }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tabs.addView(btn("Merge parts") { copyBox.visibility = View.GONE; mergeBox.visibility = View.VISIBLE }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tabs)

        copyBox = col()
        copyBox.addView(btn("1. Choose files to copy") { pick(1, false) })
        tvFiles = tv("No files chosen"); copyBox.addView(tvFiles)
        copyBox.addView(btn("2. Choose destination folder (SD card)") { pick(2, true) })
        tvDest = tv("No destination chosen"); copyBox.addView(tvDest)
        cbSplit = CheckBox(this).apply { text = "Always split into 2 GB parts" }; copyBox.addView(cbSplit)
        cbVerify = CheckBox(this).apply { text = "Verify with SHA-256 (safest, slower)"; isChecked = true }; copyBox.addView(cbVerify)
        cbMove = CheckBox(this).apply { text = "Move (delete original after verified copy)" }; copyBox.addView(cbMove)
        copyBox.addView(btn("3. Start") { startCopy() })
        root.addView(copyBox)

        mergeBox = col().apply { visibility = View.GONE }
        mergeBox.addView(tv("Joins .001, .002 … parts back into the original file. The output must be on internal storage or an exFAT card (a FAT32 card cannot hold a file over 4 GB).", 13f))
        mergeBox.addView(btn("1. Choose folder that contains the parts") { pick(3, true) })
        tvParts = tv("No parts chosen"); mergeBox.addView(tvParts)
        mergeBox.addView(btn("2. Choose output folder") { pick(4, true) })
        tvMDest = tv("No output folder chosen"); mergeBox.addView(tvMDest)
        cbDel = CheckBox(this).apply { text = "Delete the parts after a successful merge" }; mergeBox.addView(cbDel)
        mergeBox.addView(btn("3. Start merge") { startMerge() })
        root.addView(mergeBox)

        root.addView(btn("Cancel") { Engine.cancel = true })
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }; root.addView(bar)
        tvStatus = tv("Idle"); root.addView(tvStatus)
        tvLog = tv("", 12f).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }; root.addView(tvLog)
        root.addView(btn("Help: why 'File is too large'?") { help() })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() { super.onResume(); try { if (::bar.isInitialized) h.post(ticker) } catch (e: Exception) { } }
    override fun onPause() { super.onPause(); h.removeCallbacks(ticker) }

    private fun refresh() {
        if (!::bar.isInitialized) return
        bar.progress = if (Engine.total > 0) minOf(100, (Engine.done * 100 / Engine.total).toInt()) else 0
        tvStatus.text = if (Engine.running)
            "${Engine.phase} ${Engine.idx}/${Engine.count} · ${Engine.cur}\n${Engine.fmt(Engine.done)} / ${Engine.fmt(Engine.total)}" + (if (Engine.speed > 0) " · ${Engine.fmt(Engine.speed)}/s" else "")
        else if (Engine.phase == "done") "Done" else "Idle"
        tvLog.text = synchronized(Engine.log) { Engine.log.joinToString("\n") }
    }

    private fun help() {
        AlertDialog.Builder(this).setTitle("File is too large").setMessage(
            "FAT32 cards cannot store any single file over 4 GB, however big or good the card is.\n\n" +
            "Option 1 - best: back up the card, then format it as exFAT (Samsung: Settings > Battery and device care > Storage > Advanced > SD card > Format; or on a PC choose exFAT). Then big files copy whole.\n\n" +
            "Option 2 - keep FAT32: this app splits big files into 2 GB parts (name.ext.001, .002 …) and writes a manifest with a checksum. Use 'Merge parts' to join them on internal storage or an exFAT card, or on a PC: Windows 'copy /b name.ext.001+name.ext.002 name.ext', Linux 'cat name.ext.0* > name.ext', or open .001 with 7-Zip.")
            .setPositiveButton("OK", null).show()
    }

    private fun pick(code: Int, tree: Boolean) {
        val i = Intent(if (tree) Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if (!tree) { i.addCategory(Intent.CATEGORY_OPENABLE); i.type = "*/*"; i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true) }
        startActivityForResult(i, code)
    }

    private fun persist(u: Uri) {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try { contentResolver.takePersistableUriPermission(u, rw) } catch (e: Exception) {
            try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e2: Exception) { }
        }
    }

    private fun destText(d: Engine.Dest): String {
        val free = Engine.freeBytes(d.vol)
        val m = when (d.kind) {
            "fat" -> "⚠ FAT32: files over 4 GB will be split into 2 GB parts."
            "exfat" -> "✅ exFAT: big files can be stored whole."
            "ok" -> "✅ Big files can be stored whole here."
            else -> "Format could not be read. Big files are tried whole; if refused, the app splits them automatically."
        }
        return m + (if (free >= 0) "\nFree: ${Engine.fmt(free)}" else "")
    }

    override fun onActivityResult(rc: Int, res: Int, data: Intent?) {
        if (res != RESULT_OK || data == null) return
        try {
            when (rc) {
                1 -> {
                    val uris = ArrayList<Uri>()
                    data.clipData?.let { for (i in 0 until it.itemCount) uris += it.getItemAt(i).uri }
                    if (uris.isEmpty()) data.data?.let { uris += it }
                    uris.forEach { persist(it) }
                    Engine.sources = uris
                    val infos = uris.map { Engine.info(contentResolver, it) }
                    sizes = infos.map { it.second }
                    tvFiles.text = infos.joinToString("\n") { "${it.first} — ${Engine.fmt(it.second)}" }
                }
                2, 4 -> {
                    val u = data.data ?: return
                    persist(u)
                    val target = if (rc == 2) tvDest else tvMDest
                    target.text = "Checking format…"
                    thread {
                        val d = Engine.detect(u)
                        if (rc == 2) Engine.copyDest = d else Engine.mergeDest = d
                        runOnUiThread { target.text = destText(d) }
                    }
                }
                3 -> {
                    val u = data.data ?: return
                    persist(u); tvParts.text = "Scanning…"
                    thread {
                        try { val g = Engine.scan(this, u); runOnUiThread { pickGroups(g) } }
                        catch (e: Exception) { toast("Scan failed: " + e.message) }
                    }
                }
            }
        } catch (e: Exception) { toast("Error: " + e.message) }
    }

    private fun pickGroups(g: List<Engine.Group>) {
        if (g.isEmpty()) { tvParts.text = "No split parts (.001, .002 …) found in that folder"; Engine.mergeGroups = emptyList(); return }
        val labels = g.map { "${it.base}  (${it.parts.size} parts, ${Engine.fmt(it.parts.sumOf { p -> p.length() })})" }.toTypedArray()
        val checked = BooleanArray(g.size) { true }
        AlertDialog.Builder(this).setTitle("Files to merge")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("OK") { _, _ ->
                Engine.mergeGroups = g.filterIndexed { i, _ -> checked[i] }
                tvParts.text = Engine.mergeGroups.joinToString("\n") { it.base + " — " + it.parts.size + " parts" + (if (it.manifest != null) " ✓ manifest" else " (no manifest)") }.ifEmpty { "Nothing selected" }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun launch(mode: String) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        try {
            Engine.running = true; Engine.phase = "starting"
            val i = Intent(this, TransferService::class.java).putExtra("mode", mode)
                .putExtra("verify", cbVerify.isChecked).putExtra("split", cbSplit.isChecked)
                .putExtra("move", if (mode == "merge") cbDel.isChecked else cbMove.isChecked)
            startForegroundService(i)
        } catch (e: Exception) { Engine.running = false; Engine.phase = "idle"; toast("Could not start: " + e.message) }
    }

    private fun startCopy() {
        if (Engine.running) return toast("Already running")
        if (Engine.sources.isEmpty()) return toast("Choose files first")
        if (Engine.copyDest == null) return toast("Choose the destination folder first")
        launch("copy")
    }

    private fun startMerge() {
        if (Engine.running) return toast("Already running")
        if (Engine.mergeGroups.isEmpty()) return toast("Choose the parts folder first")
        if (Engine.mergeDest == null) return toast("Choose the output folder first")
        launch("merge")
    }
}
