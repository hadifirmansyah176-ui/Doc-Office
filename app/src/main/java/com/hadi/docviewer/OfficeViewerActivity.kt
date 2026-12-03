package com.hadi.docviewer

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.Toast
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.TreeSet
import kotlin.concurrent.thread

class OfficeViewerActivity : BaseActivity() {

    companion object {
        private val FONTS = arrayOf(
            "Calibri", "Arial", "Times New Roman", "Courier New", "Verdana",
            "Tahoma", "Georgia", "Cambria", "Comic Sans MS", "Segoe UI"
        )
        private val SIZES = arrayOf("8", "9", "10", "11", "12", "14", "16", "18", "20", "24", "28", "32", "36", "48", "72")
        private val COLORS = listOf(
            Pair("Hitam", "000000"), Pair("Merah", "FF0000"), Pair("Oranye", "FF8C00"), Pair("Kuning", "FFC000"),
            Pair("Hijau", "00A651"), Pair("Biru", "0070C0"), Pair("Biru tua", "002060"), Pair("Ungu", "7030A0"),
            Pair("Abu-abu", "7F7F7F"), Pair("Cokelat", "8B4513"), Pair("Merah muda", "FF69B4"), Pair("Putih", "FFFFFF")
        )
    }

    private class Prepared(val bytes: ByteArray, val ext: String, val cx: Long, val cy: Long)

    private lateinit var web: WebView
    private lateinit var ribbon: LinearLayout
    private lateinit var ribbonRow: LinearLayout
    private lateinit var tabHome: Button
    private lateinit var tabInsert: Button

    @Volatile private var model: OfficeEditor.Model? = null
    private var origBytes: ByteArray? = null
    private var currentHtml = ""
    private val undoStack = ArrayList<ByteArray>()
    private var dirty = false
    private var busy = false
    private var editMode = false
    private val selected = LinkedHashSet<String>()
    private var savedScroll = 0
    private lateinit var fileName: String

    // thumbnail halaman
    private lateinit var thumbScroll: ScrollView
    private lateinit var thumbRow: LinearLayout
    private var thumbVisible = false
    private var thumbItem: MenuItem? = null
    private val marked = TreeSet<Int>()              // halaman yang ditandai (mulai 0)
    private var lastPlan: DocExporter.Plan? = null
    private var thumbGen = 0
    private var docVersion = 0                       // naik setiap dokumen berubah
    private var planVersion = -1                     // versi dokumen yang dipakai untuk lastPlan
    private val thumbBitmaps = ArrayList<Bitmap>()
    private val thumbBoxes = ArrayList<FrameLayout>()
    private val thumbBadges = ArrayList<TextView>()
    private val thumbHandler = Handler(Looper.getMainLooper())

    // hasil pemilihan lokasi simpan (file / folder)
    private var pendingUri: ((Uri) -> Unit)? = null
    private var pendingCancel: (() -> Unit)? = null
    private val uriLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val act = pendingUri
        val cancel = pendingCancel
        pendingUri = null
        pendingCancel = null
        val uri = res.data?.data
        if (res.resultCode == RESULT_OK && uri != null && act != null) act(uri) else cancel?.invoke()
    }
    private val imagePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) insertPicture(uri)
    }

    /** Dipanggil dari JavaScript saat bagian teks diketuk di mode edit. */
    inner class Bridge {
        @JavascriptInterface
        fun edit(id: String) {
            runOnUiThread { onUnitTapped(id) }
        }
    }

    // ================================================================ siklus hidup
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileName = intent.getStringExtra("name") ?: "Dokumen"
        title = fileName

        web = WebView(this).apply {
            settings.javaScriptEnabled = true          // hanya untuk HTML buatan aplikasi sendiri
            settings.setSupportZoom(true)              // cubit dua jari untuk zoom
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            addJavascriptInterface(Bridge(), "AndroidEdit")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) { onPageReady() }
            }
        }
        ribbon = buildRibbon()
        ribbon.visibility = View.GONE
        buildThumbPanel()
        // thumbnail di sisi KIRI layar, dokumen di sebelah kanannya, menu Home/Insert di bawah
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(thumbScroll, LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(web, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(ribbon, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
        web.loadDataWithBaseURL(null, "<p style='font-family:sans-serif'>Memuat dokumen...</p>", "text/html", "UTF-8", null)

        val uri = intent.data ?: return finish()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        thread {
            var html = ""
            try {
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                origBytes = bytes
                val isZip = bytes.size > 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
                val m = if (isZip) OfficeEditor.open(bytes, ext.removeSuffix("x")) else null
                if (m != null) {
                    model = m
                    html = wrapModel(m)
                } else {
                    html = OfficeParser.toHtml(ByteArrayInputStream(bytes), ext)   // format lama: baca saja
                }
            } catch (t: Throwable) {
                html = "<p style='font-family:sans-serif'>Gagal membuka file:<br>${t.javaClass.simpleName}: ${t.message}</p>"
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                currentHtml = html
                web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                if (model?.kind == "doc") setThumbs(true)     // thumbnail langsung aktif untuk file Word
            }
        }
    }

    private fun toast(s: String, long: Boolean = false) =
        Toast.makeText(this, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    private fun toastUi(s: String) = runOnUiThread { toast(s, true) }

    // ================================================================ menu atas (titik tiga)
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Mode Edit Teks").isCheckable = true
        menu.add(0, 2, 1, "Batalkan perubahan terakhir")
        menu.add(0, 3, 2, "Save As...")
        thumbItem = menu.add(0, 4, 3, "Thumbnail Halaman").apply { isCheckable = true; isChecked = thumbVisible }
        menu.add(0, BaseActivity.ID_SHARE, 50, "Kirim ke...")
        return super.onCreateOptionsMenu(menu)      // + Buka File, Tentang
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> toggleEditMode(item)
            2 -> undo()
            3 -> saveAsDialog()
            4 -> setThumbs(!thumbVisible)
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun toggleEditMode(item: MenuItem) {
        val m = model
        if (m == null) {
            item.isChecked = false
            toast("Edit hanya untuk .docx / .xlsx / .pptx. File lama (.doc/.xls/.ppt) simpan dulu ke format baru.", true)
            return
        }
        editMode = !editMode
        item.isChecked = editMode
        if (!editMode) {
            selected.clear()
            web.evaluateJavascript("selectAll(false)", null)
        }
        web.evaluateJavascript("setEdit($editMode)", null)
        ribbon.visibility = if (editMode && m.kind == "doc") View.VISIBLE else View.GONE
        if (editMode) {
            if (m.kind == "doc") {
                showTab(0)
                toast("Ketuk paragraf untuk memilih, lalu pakai menu Home / Insert di bawah", true)
            } else toast("Ketuk teks yang ingin diubah", true)
        }
    }

    // ================================================================ ribbon Home / Insert
    private fun buildRibbon(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFEFEFEF.toInt())
        }
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabHome = rb("Home") { showTab(0) }
        tabInsert = rb("Insert") { showTab(1) }
        tabs.addView(tabHome)
        tabs.addView(tabInsert)
        ribbonRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(ribbonRow)
        }
        box.addView(tabs)
        box.addView(scroll)
        return box
    }

    private fun rb(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minWidth = 0
        minimumWidth = 0
        setPadding(28, 8, 28, 8)
        setOnClickListener { onClick() }
    }

    private fun showTab(i: Int) {
        tabHome.alpha = if (i == 0) 1f else 0.5f
        tabInsert.alpha = if (i == 1) 1f else 0.5f
        ribbonRow.removeAllViews()
        if (i == 0) {
            ribbonRow.addView(rb("Font") { chooseFont() })
            ribbonRow.addView(rb("Font Size") { chooseSize() })
            ribbonRow.addView(rb("Align Left") { applyAlign("left") })
            ribbonRow.addView(rb("Center") { applyAlign("center") })
            ribbonRow.addView(rb("Align Right") { applyAlign("right") })
            ribbonRow.addView(rb("Justify") { applyAlign("both") })
            ribbonRow.addView(rb("Font Color") { chooseColor() })
            ribbonRow.addView(rb("Edit Text") { editSelectedText() })
            ribbonRow.addView(rb("Select All") { selectAllParas() })
        } else {
            ribbonRow.addView(rb("Picture") { imagePicker.launch(arrayOf("image/*")) })
            ribbonRow.addView(rb("Table") { insertTableDialog() })
            ribbonRow.addView(rb("Add Page") { addPage() })
            ribbonRow.addView(rb("Delete Page") { deletePages() })
            ribbonRow.addView(rb("Pages") { setThumbs(!thumbVisible) })
            ribbonRow.addView(rb("Page Size") { pageSizeDialog() })
        }
    }

    // ================================================================ pilih paragraf
    private fun onUnitTapped(id: String) {
        val m = model ?: return
        if (!m.units.containsKey(id)) return
        if (m.kind == "doc") {
            if (!selected.add(id)) selected.remove(id)
            web.evaluateJavascript("setSel(${JSONObject.quote(id)}, ${selected.contains(id)})", null)
        } else {
            editTextDialog(id)
        }
    }

    private fun selectAllParas() {
        val m = model ?: return
        val all = m.units.keys.filter { it.startsWith("d") }
        if (selected.size == all.size) {
            selected.clear()
            web.evaluateJavascript("selectAll(false)", null)
        } else {
            selected.clear()
            selected.addAll(all)
            web.evaluateJavascript("selectAll(true)", null)
        }
    }

    private fun requireSelection(): List<String>? {
        if (selected.isEmpty()) {
            toast("Pilih paragraf dulu: ketuk teks yang ingin diubah")
            return null
        }
        return selected.toList()
    }

    private fun afterIdForInsert(): String? =
        selected.maxByOrNull { it.removePrefix("d").toIntOrNull() ?: -1 }

    // ================================================================ Home
    private fun chooseFont() {
        val ids = requireSelection() ?: return
        AlertDialog.Builder(this).setTitle("Font")
            .setItems(FONTS) { _, i -> applyFmt(ids, OfficeEditor.ParaFmt(font = FONTS[i])) }
            .show()
    }

    private fun chooseSize() {
        val ids = requireSelection() ?: return
        AlertDialog.Builder(this).setTitle("Font Size (pt)")
            .setItems(SIZES) { _, i -> applyFmt(ids, OfficeEditor.ParaFmt(sizePt = SIZES[i].toFloat())) }
            .show()
    }

    private fun applyAlign(a: String) {
        val ids = requireSelection() ?: return
        applyFmt(ids, OfficeEditor.ParaFmt(align = a))
    }

    private fun chooseColor() {
        val ids = requireSelection() ?: return
        val grid = GridLayout(this).apply {
            columnCount = 4
            setPadding(24, 24, 24, 24)
        }
        lateinit var dlg: AlertDialog
        for ((_, hex) in COLORS) {
            val v = View(this).apply {
                setBackgroundColor(Color.parseColor("#$hex"))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 120
                    height = 120
                    setMargins(12, 12, 12, 12)
                }
                setOnClickListener {
                    dlg.dismiss()
                    applyFmt(ids, OfficeEditor.ParaFmt(colorHex = hex))
                }
            }
            grid.addView(v)
        }
        dlg = AlertDialog.Builder(this).setTitle("Font Color").setView(grid)
            .setNegativeButton("Batal", null).create()
        dlg.show()
    }

    private fun applyFmt(ids: List<String>, fmt: OfficeEditor.ParaFmt) {
        mutate(true) { m -> OfficeEditor.formatParagraphs(m, ids, fmt) }
    }

    private fun editSelectedText() {
        if (selected.size != 1) {
            toast("Pilih satu paragraf saja untuk mengubah teks")
            return
        }
        editTextDialog(selected.first())
    }

    private fun editTextDialog(id: String) {
        val u = model?.units?.get(id) ?: return
        if (!u.editable) {
            toast(u.reason)
            return
        }
        val input = EditText(this).apply {
            setText(u.text)
            setSelection(u.text.length)
            maxLines = 8
        }
        AlertDialog.Builder(this)
            .setTitle(if (u.ref != null) "Ubah sel ${u.ref}" else "Ubah teks")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val t = input.text.toString()
                if (t != u.text) mutate(true) { m -> OfficeEditor.applyText(m, id, t) }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ================================================================ Insert
    private fun insertTableDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val rows = EditText(this).apply {
            hint = "Rows (baris, 1-50)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("3")
        }
        val cols = EditText(this).apply {
            hint = "Columns (kolom, 1-10)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("3")
        }
        box.addView(rows)
        box.addView(cols)
        AlertDialog.Builder(this).setTitle("Insert Table").setView(box)
            .setPositiveButton("Insert") { _, _ ->
                val r = rows.text.toString().toIntOrNull()?.coerceIn(1, 50) ?: 3
                val c = cols.text.toString().toIntOrNull()?.coerceIn(1, 10) ?: 3
                val after = afterIdForInsert()
                mutate(false) { m -> OfficeEditor.insertTable(m, after, r, c) }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun insertPicture(uri: Uri) {
        val after = afterIdForInsert()
        mutate(false) { m ->
            val img = prepareImage(uri)
            OfficeEditor.insertPicture(m, after, img.bytes, img.ext, img.cx, img.cy)
        }
    }

    /** Baca gambar; ubah ke PNG/JPEG kalau formatnya lain, kecilkan kalau terlalu besar; hitung ukuran di dokumen. */
    private fun prepareImage(uri: Uri): Prepared {
        val raw = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
        var w = o.outWidth
        var h = o.outHeight
        if (w <= 0 || h <= 0) throw IOException("Bukan file gambar yang valid")
        val mime = o.outMimeType ?: contentResolver.getType(uri) ?: ""
        val ok = mime == "image/png" || mime == "image/jpeg"
        var bytes = raw
        var ext = if (mime == "image/png") "png" else "jpeg"
        if (!ok || maxOf(w, h) > 2400) {
            var sample = 1
            while (maxOf(w, h) / sample > 2400) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IOException("Gambar tidak bisa dibaca")
            val bos = ByteArrayOutputStream()
            if (mime == "image/png" || (!ok && bmp.hasAlpha())) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
                ext = "png"
            } else {
                bmp.compress(Bitmap.CompressFormat.JPEG, 90, bos)
                ext = "jpeg"
            }
            bytes = bos.toByteArray()
            w = bmp.width
            h = bmp.height
            bmp.recycle()
        }
        val maxCx = 5_029_200L                       // 5,5 inci
        val cx = minOf(w * 9525L, maxCx)             // 1 piksel = 9525 EMU (96 dpi)
        val cy = maxOf(1L, cx * h / w)
        return Prepared(bytes, ext, cx, cy)
    }

    // ================================================================ terapkan perubahan
    /** Jalankan operasi pada dokumen (thread latar), lalu muat ulang tampilan dengan hasilnya. */
    private fun mutate(keepSelection: Boolean, op: (OfficeEditor.Model) -> ByteArray) {
        val m = model ?: return
        if (busy) {
            toast("Sedang memproses, tunggu sebentar")
            return
        }
        busy = true
        savedScroll = web.scrollY
        val before = m.zipBytes
        thread {
            try {
                val nb = op(m)
                val nm = OfficeEditor.open(nb, m.kind) ?: throw IOException("Hasil perubahan tidak bisa dibaca")
                runOnUiThread {
                    busy = false
                    undoStack.add(before)
                    if (undoStack.size > 10) undoStack.removeAt(0)
                    dirty = true
                    docVersion++
                    model = nm
                    if (!keepSelection) selected.clear()
                    showModel()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    busy = false
                    toast("Gagal: ${t.message ?: t.javaClass.simpleName}", true)
                }
            }
        }
    }

    private fun showModel() {
        val m = model ?: return
        currentHtml = wrapModel(m)
        web.loadDataWithBaseURL(null, currentHtml, "text/html", "UTF-8", null)
    }

    private fun onPageReady() {
        scheduleThumbs()
        web.evaluateJavascript("setEdit($editMode)", null)
        if (selected.isNotEmpty()) {
            web.evaluateJavascript("selectIds(${JSONArray(selected.toList())})", null)
        }
        if (savedScroll > 0) {
            val y = savedScroll
            savedScroll = 0
            web.postDelayed({ web.scrollTo(0, y) }, 200)
        }
    }

    private fun undo() {
        if (busy) return
        val kind = model?.kind
        if (kind == null || undoStack.isEmpty()) {
            toast("Tidak ada yang dibatalkan")
            return
        }
        val prev = undoStack.removeAt(undoStack.lastIndex)
        busy = true
        savedScroll = web.scrollY
        thread {
            val nm = OfficeEditor.open(prev, kind)
            runOnUiThread {
                busy = false
                if (nm == null) {
                    toast("Gagal membatalkan")
                } else {
                    model = nm
                    selected.clear()
                    dirty = undoStack.isNotEmpty()
                    docVersion++
                    marked.clear()
                    showModel()
                }
            }
        }
    }

    // ================================================================ Save As
    private fun baseName() = safeName(fileName).substringBeforeLast('.')

    private fun nativeExt(m: OfficeEditor.Model) = when (m.kind) {
        "xls" -> "xlsx"
        "ppt" -> "pptx"
        else -> "docx"
    }

    private fun createIntent(mime: String, name: String) = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = mime
        putExtra(Intent.EXTRA_TITLE, name)
    }

    private fun askUri(intent: Intent, onCancel: () -> Unit = {}, action: (Uri) -> Unit) {
        pendingUri = action
        pendingCancel = onCancel
        uriLauncher.launch(intent)
    }

    private fun progress(msg: String): AlertDialog =
        AlertDialog.Builder(this).setMessage(msg).setCancelable(false).create().also { it.show() }

    private fun saveAsDialog() {
        val m = model
        val labels = ArrayList<String>()
        val codes = ArrayList<String>()
        if (m != null) {
            labels.add(when (m.kind) {
                "xls" -> "Excel (.xlsx)"
                "ppt" -> "PowerPoint (.pptx)"
                else -> "Word (.docx)"
            })
            codes.add("native")
        }
        labels.addAll(listOf("PDF (.pdf)", "JPEG (.jpeg)", "JPG (.jpg)", "PNG (.png)"))
        codes.addAll(listOf("pdf", "jpeg", "jpg", "png"))
        AlertDialog.Builder(this).setTitle("Save As")
            .setItems(labels.toTypedArray()) { _, i ->
                if (codes[i] == "native") saveNative() else startExport(codes[i])
            }
            .show()
    }

    private fun saveNative() {
        val m = model ?: return
        val name = "${baseName()}.${nativeExt(m)}"
        val bytes = m.zipBytes
        askUri(createIntent(mimeFor(name), name)) { uri ->
            thread {
                try {
                    contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                    toastUi("File tersimpan")
                } catch (t: Throwable) {
                    toastUi("Gagal menyimpan: ${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    /** PDF / JPEG / JPG / PNG: dokumen digambar per halaman A4 lalu disimpan. */
    private fun startExport(fmt: String) {
        if (currentHtml.isEmpty()) {
            toast("Dokumen belum siap")
            return
        }
        val dlg = progress("Menyiapkan halaman...")
        val ex = DocExporter(this, currentHtml, 1.5f)
        ex.prepare({ plan ->
            dlg.dismiss()
            chooseExportTarget(ex, plan, fmt)
        }, { err ->
            dlg.dismiss()
            ex.dispose()
            toast("Gagal menyiapkan: $err", true)
        })
    }

    private fun chooseExportTarget(ex: DocExporter, plan: DocExporter.Plan, fmt: String) {
        val mime = when (fmt) {
            "pdf" -> "application/pdf"
            "png" -> "image/png"
            else -> "image/jpeg"
        }
        if (fmt == "pdf" || plan.pages == 1) {
            askUri(createIntent(mime, "${baseName()}.$fmt"), { ex.dispose() }) { uri ->
                runExport(ex, plan, fmt, mime, uri, null)
            }
        } else {
            toast("Dokumen ${plan.pages} halaman. Pilih folder; tiap halaman jadi satu gambar.", true)
            askUri(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), { ex.dispose() }) { tree ->
                runExport(ex, plan, fmt, mime, null, tree)
            }
        }
    }

    private fun runExport(ex: DocExporter, plan: DocExporter.Plan, fmt: String, mime: String, fileUri: Uri?, treeUri: Uri?) {
        val dlg = progress("Membuat file...")
        val pdf = if (fmt == "pdf") PdfDocument() else null
        val base = baseName()
        ex.render(plan, { i, bmp ->
            if (pdf != null) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(plan.pdfW, plan.pdfH, i + 1).create())
                val sc = plan.pdfW.toFloat() / bmp.width
                page.canvas.drawBitmap(bmp, null, RectF(0f, 0f, plan.pdfW.toFloat(), bmp.height * sc), null)
                pdf.finishPage(page)
            } else {
                val cf = if (fmt == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val os = if (treeUri != null) {
                    val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
                    val doc = DocumentsContract.createDocument(contentResolver, parent, mime, "${base}_${i + 1}.$fmt")
                        ?: throw IOException("Gagal membuat file di folder")
                    contentResolver.openOutputStream(doc)!!
                } else contentResolver.openOutputStream(fileUri!!)!!
                os.use { bmp.compress(cf, 92, it) }
            }
        }, { err ->
            if (err != null) {
                dlg.dismiss(); ex.dispose(); pdf?.close()
                toast("Gagal membuat file: $err", true)
            } else if (pdf != null) {
                thread {
                    val msg = try {
                        contentResolver.openOutputStream(fileUri!!)!!.use { pdf.writeTo(it) }
                        "PDF tersimpan"
                    } catch (t: Throwable) {
                        "Gagal menyimpan PDF: ${t.message ?: t.javaClass.simpleName}"
                    }
                    pdf.close()
                    runOnUiThread { dlg.dismiss(); ex.dispose(); toast(msg, true) }
                }
            } else {
                dlg.dismiss(); ex.dispose()
                toast(if (treeUri != null) "Gambar tersimpan di folder yang dipilih" else "Gambar tersimpan", true)
            }
        })
    }

    // ================================================================ Kirim ke
    /** Kirim ke aplikasi lain. Kalau sudah ada perubahan, yang dikirim versi yang sudah diedit. */
    override fun onShare() {
        val uri = intent.data ?: return
        val m = model
        val edited = m != null && dirty
        val name = if (edited) "${baseName()}_edit.${nativeExt(m!!)}" else safeName(fileName)
        toast("Menyiapkan file...")
        thread {
            try {
                val f = File(shareDir(), name)
                if (edited) f.writeBytes(m!!.zipBytes)
                else contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                runOnUiThread { shareFile(f, name) }
            } catch (t: Throwable) {
                toastUi("Gagal menyiapkan file: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    // ================================================================ thumbnail halaman
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildThumbPanel() {
        thumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        thumbScroll = ScrollView(this).apply {
            setBackgroundColor(0xFF37474F.toInt())
            visibility = View.GONE
            addView(thumbRow)
        }
    }

    private fun setThumbs(on: Boolean) {
        thumbVisible = on
        thumbScroll.visibility = if (on) View.VISIBLE else View.GONE
        thumbItem?.isChecked = on
        if (on) {
            showThumbMessage("Membuat thumbnail...")
            scheduleThumbs(100)
        } else {
            thumbGen++
            thumbHandler.removeCallbacksAndMessages(null)
            clearThumbs()
        }
    }

    private fun showThumbMessage(msg: String) {
        clearThumbs()
        thumbRow.removeAllViews()
        thumbRow.addView(TextView(this).apply {
            text = msg
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(4), dp(12), dp(4), dp(12))
        })
    }

    private fun clearThumbs() {
        for (b in thumbBoxes) (b.getChildAt(0) as? ImageView)?.setImageDrawable(null)
        for (bmp in thumbBitmaps) if (!bmp.isRecycled) bmp.recycle()
        thumbBitmaps.clear()
        thumbBoxes.clear()
        thumbBadges.clear()
    }

    private fun scheduleThumbs(delay: Long = 600) {
        if (!thumbVisible || currentHtml.isEmpty()) return
        thumbHandler.removeCallbacksAndMessages(null)
        thumbHandler.postDelayed({ refreshThumbs() }, delay)
    }

    /** Buat ulang thumbnail dari dokumen saat ini (maksimal 60 halaman pertama). */
    private fun refreshThumbs() {
        if (!thumbVisible || currentHtml.isEmpty()) return
        val gen = ++thumbGen
        val ver = docVersion
        val ex = DocExporter(this, currentHtml, 0.5f)
        val thumbs = ArrayList<Bitmap>()
        ex.prepare({ plan ->
            if (gen != thumbGen) {
                ex.dispose()
            } else {
                val tw = dp(72)
                ex.render(plan, 60, { _, bmp ->
                    if (gen == thumbGen) {
                        val th = maxOf(1, (bmp.height.toLong() * tw / bmp.width).toInt())
                        thumbs.add(Bitmap.createScaledBitmap(bmp, tw, th, true))
                    }
                }, { err ->
                    ex.dispose()
                    if (gen != thumbGen) {
                        thumbs.forEach { it.recycle() }
                    } else if (err != null) {
                        thumbs.forEach { it.recycle() }
                        showThumbMessage("Gagal membuat thumbnail")
                    } else {
                        lastPlan = plan
                        planVersion = ver
                        buildThumbs(plan, thumbs)
                    }
                })
            }
        }, { _ ->
            ex.dispose()
            if (gen == thumbGen) showThumbMessage("Gagal membuat thumbnail")
        })
    }

    private fun buildThumbs(plan: DocExporter.Plan, thumbs: List<Bitmap>) {
        clearThumbs()
        thumbBitmaps.addAll(thumbs)
        if (marked.any { it >= thumbs.size }) marked.clear()
        thumbRow.removeAllViews()
        val tw = dp(72)
        thumbs.forEachIndexed { i, bmp ->
            val box = FrameLayout(this).apply { setPadding(dp(3), dp(3), dp(3), dp(3)) }
            val iv = ImageView(this).apply {
                setImageBitmap(bmp)
                setBackgroundColor(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_XY
            }
            box.addView(iv, FrameLayout.LayoutParams(tw, bmp.height))
            val num = TextView(this).apply {
                text = "${i + 1}"
                setTextColor(Color.WHITE)
                setBackgroundColor(0xAA000000.toInt())
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(dp(6), 0, dp(6), 0)
            }
            box.addView(num, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START))
            val badge = TextView(this).apply {
                text = "\u2713"
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFFD32F2F.toInt())
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(5), 0, dp(5), 0)
                visibility = View.GONE
            }
            box.addView(badge, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END))
            box.setOnClickListener { scrollToPage(i) }                 // ketuk = lompat ke halaman
            box.setOnLongClickListener {                               // tahan = tandai / batal tandai
                box.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                toggleMark(i)
                true
            }
            thumbRow.addView(box, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
            thumbBoxes.add(box)
            thumbBadges.add(badge)
            paintMark(i)
        }
        if (plan.pages > thumbs.size) {
            thumbRow.addView(TextView(this).apply {
                text = "+${plan.pages - thumbs.size} halaman lagi"
                setTextColor(Color.WHITE)
                textSize = 11f
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
        }
    }

    private fun paintMark(i: Int) {
        if (i !in thumbBoxes.indices) return
        val on = marked.contains(i)
        thumbBoxes[i].setBackgroundColor(if (on) 0xFFD32F2F.toInt() else Color.TRANSPARENT)
        thumbBadges[i].visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun toggleMark(i: Int) {
        if (!marked.add(i)) marked.remove(i)
        paintMark(i)
        toast(if (marked.contains(i)) "Halaman ${i + 1} ditandai" else "Tanda halaman ${i + 1} dihapus")
    }

    private fun scrollToPage(i: Int) {
        val y = lastPlan?.cuts?.getOrNull(i) ?: return
        web.evaluateJavascript("window.scrollTo(0, $y)", null)
    }

    // ================================================================ tambah / hapus halaman
    /** Tambah halaman setelah paragraf terpilih, atau setelah halaman yang ditandai, atau di akhir dokumen. */
    private fun addPage() {
        val m = model
        if (m == null || m.kind != "doc") {
            toast("Add Page hanya untuk dokumen Word (.docx)", true)
            return
        }
        var after: String? = afterIdForInsert()
        val plan = lastPlan
        if (after == null && marked.isNotEmpty() && plan != null && planVersion == docVersion) {
            after = plan.blocksOfPage(marked.last()).lastOrNull()?.ids?.lastOrNull()
        }
        val a = after
        marked.clear()
        mutate(false) { mm -> OfficeEditor.insertPageBreak(mm, a) }
    }

    /** Hapus halaman yang ditandai (isinya dibuang dari dokumen). */
    private fun deletePages() {
        val m = model
        if (m == null || m.kind != "doc") {
            toast("Delete Page hanya untuk dokumen Word (.docx)", true)
            return
        }
        val plan = lastPlan
        if (marked.isEmpty() || plan == null) {
            toast("Tandai halaman dulu: buka thumbnail (Pages), lalu tahan halaman yang ingin dihapus", true)
            return
        }
        if (planVersion != docVersion) {
            toast("Thumbnail sedang diperbarui, coba lagi sebentar")
            return
        }
        val pages = marked.toList()
        val refs = ArrayList<OfficeEditor.BlockRef>()
        for (pg in pages) for (b in plan.blocksOfPage(pg)) refs.add(OfficeEditor.BlockRef(b.isTable, b.ids))
        if (refs.isEmpty()) {
            toast("Halaman yang ditandai tidak punya isi yang bisa dihapus")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Delete Page")
            .setMessage("Hapus halaman ${pages.joinToString(", ") { (it + 1).toString() }}? Isinya akan dihapus dari dokumen (bisa dibatalkan lewat menu \"Batalkan perubahan terakhir\").")
            .setPositiveButton("Hapus") { _, _ ->
                marked.clear()
                selected.clear()
                mutate(false) { mm -> OfficeEditor.deleteBlocks(mm, refs) }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ================================================================ ukuran kertas
    /** HTML lengkap untuk model: dokumen Word memakai lebar viewport = lebar kertas, supaya lembar tampil utuh. */
    private fun wrapModel(m: OfficeEditor.Model): String {
        val full = m.html + OfficeEditor.EDIT_ASSETS
        if (m.kind != "doc") return OfficeParser.wrap(full)
        val vw = Math.round(m.pageW / 15.0).toInt() + 32          // lebar kertas (piksel CSS) + tepi abu-abu
        return OfficeParser.wrap(full, "width=$vw, minimum-scale=0.2, maximum-scale=5", "padding:0;margin:0;background:#cfd8dc")
    }

    private fun sizeLabel(m: OfficeEditor.Model): String {
        fun near(a: Int, b: Int) = Math.abs(a - b) < 60
        return when {
            near(m.pageW, 11906) && near(m.pageH, 16838) -> "A4"
            near(m.pageW, 12189) && near(m.pageH, 18709) || near(m.pageW, 12240) && near(m.pageH, 18720) -> "F4"
            near(m.pageW, 12240) && near(m.pageH, 15840) -> "Letter"
            else -> "${Math.round(m.pageW / 56.69)} x ${Math.round(m.pageH / 56.69)} mm"
        }
    }

    /** Pilih ukuran kertas dokumen: A4 penuh atau F4 penuh. */
    private fun pageSizeDialog() {
        val m = model
        if (m == null || m.kind != "doc") {
            toast("Page Size hanya untuk dokumen Word (.docx)", true)
            return
        }
        val items = arrayOf("A4  (210 x 297 mm)", "F4 / Folio  (215 x 330 mm)")
        AlertDialog.Builder(this)
            .setTitle("Page Size (sekarang: ${sizeLabel(m)})")
            .setItems(items) { _, i ->
                marked.clear()
                if (i == 0) mutate(true) { mm -> OfficeEditor.setPageSize(mm, 11906, 16838) }
                else mutate(true) { mm -> OfficeEditor.setPageSize(mm, 12189, 18709) }
            }
            .show()
    }
}
