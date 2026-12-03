package com.hadi.docviewer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Mengubah halaman HTML dokumen menjadi gambar per halaman (Save As PDF / JPEG / JPG / PNG dan thumbnail).
 * Dokumen Word yang sudah "berhalaman" (ada #doc hasil paginate) dipotong persis per lembar kertas
 * (A4 / F4 / ukuran asli dokumen). Dokumen lain dipotong seukuran A4 di antara paragraf / baris tabel.
 * Memakai WebView tersendiri yang tidak terlihat supaya tampilan utama tidak terganggu.
 */
class DocExporter(
    private val act: Activity,
    private val html: String,
    private val widthFactor: Float = 1f      // 1 = selebar layar; >1 lebih tajam, <1 lebih ringan
) {

    /** Satu blok isi tingkat atas (paragraf atau tabel) beserta letaknya (piksel CSS dari atas dokumen). */
    class Block(val top: Double, val isTable: Boolean, val ids: List<String>)

    class Plan(
        val cuts: List<Double>, val wCss: Double, val hCss: Double,
        val blocks: List<Block> = emptyList(),
        val xOff: Double = 0.0,                       // tepi kiri lembar (piksel CSS)
        val pageHeights: List<Double>? = null,        // tinggi tiap lembar (tanpa jeda antar halaman)
        val pdfW: Int = 595,                          // ukuran halaman PDF dalam poin
        val pdfH: Int = 842
    ) {
        val pages: Int get() = cuts.size - 1

        /** Blok-blok yang berada di halaman ke-[i] (mulai 0). */
        fun blocksOfPage(i: Int): List<Block> {
            if (i < 0 || i >= pages) return emptyList()
            return blocks.filter { it.top >= cuts[i] - 0.5 && it.top < cuts[i + 1] - 0.5 }
        }
    }

    private var web: WebView? = null
    private var started = false

    private val planJs = """
(function(){
  document.body.classList.add('exporting');
  var de=document.documentElement;
  var y0=window.pageYOffset;
  var H=Math.max(de.scrollHeight,document.body.scrollHeight);
  var doc=document.getElementById('doc');
  var host=doc||document.body;
  var blocks=[];
  var ch=host.children;
  for(var k=0;k<ch.length;k++){
    var c=ch[k],tn=c.tagName,ids=[];
    if(tn==='P'&&c.getAttribute('data-e')){ids.push(c.getAttribute('data-e'));}
    else if(tn==='TABLE'){
      var ps=c.querySelectorAll('p[data-e]');
      for(var n=0;n<ps.length;n++){ids.push(ps[n].getAttribute('data-e'));}
    }
    if(ids.length){blocks.push({t:c.getBoundingClientRect().top+y0,tb:(tn==='TABLE'),ids:ids});}
  }
  var pgi=window.__pg;
  if(doc&&pgi){
    var dr=doc.getBoundingClientRect();
    return JSON.stringify({paged:true,w:pgi.pw,ph:pgi.ph,n:pgi.n,period:pgi.period,
      top:dr.top+y0,left:dr.left+window.pageXOffset,h:H,blocks:blocks});
  }
  var W=de.clientWidth;
  var els=document.querySelectorAll('p,tr,h3,img,.slide');
  var b=[];
  for(var i=0;i<els.length;i++){
    var el=els[i];
    if(el.tagName!=='TR'){
      var q=el.parentNode,inCell=false;
      while(q&&q!==document){if(q.tagName==='TD'){inCell=true;break;}q=q.parentNode;}
      if(inCell)continue;
    }
    b.push(el.getBoundingClientRect().bottom+y0);
  }
  var pb=[];
  var pbs=document.querySelectorAll('.pb');
  for(var j=0;j<pbs.length;j++){pb.push(pbs[j].getBoundingClientRect().bottom+y0);}
  return JSON.stringify({w:W,h:H,b:b,pb:pb,blocks:blocks});
})()
"""

    /** Muat dokumen di WebView tersembunyi lalu hitung pembagian halaman. Callback jalan di thread utama. */
    fun prepare(onReady: (Plan) -> Unit, onError: (String) -> Unit) {
        try {
            try { WebView.enableSlowWholeDocumentDraw() } catch (_: Throwable) {}
            val w = WebView(act)
            web = w
            w.settings.javaScriptEnabled = true      // untuk menghitung batas halaman
            w.settings.useWideViewPort = true
            w.settings.loadWithOverviewMode = true
            w.alpha = 0.01f
            val dm = act.resources.displayMetrics
            act.addContentView(w, FrameLayout.LayoutParams((dm.widthPixels * widthFactor).toInt().coerceAtLeast(120), dm.heightPixels))
            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (started) return
                    started = true
                    // beri waktu supaya tata letak + pembagian halaman (paginate) selesai
                    w.postDelayed({
                        w.evaluateJavascript(planJs) { raw ->
                            val plan: Plan? = try {
                                val v = JSONTokener(raw ?: "null").nextValue()
                                if (v is String) buildPlan(JSONObject(v)) else fallbackPlan(w)
                            } catch (t: Throwable) {
                                fallbackPlan(w)
                            }
                            if (plan != null) onReady(plan) else onError("Dokumen tidak bisa diukur")
                        }
                    }, 500)
                }
            }
            w.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        } catch (t: Throwable) {
            onError(t.message ?: t.javaClass.simpleName)
        }
    }

    /** Cadangan kalau skrip penghitung tidak jalan: bagi rata per tinggi halaman A4. */
    private fun fallbackPlan(w: WebView): Plan? {
        return try {
            val vw = w.width
            if (vw <= 0) return null
            w.measure(
                View.MeasureSpec.makeMeasureSpec(vw, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val fullH = w.measuredHeight.toDouble()
            if (fullH <= 0.0) return null
            val pageH = vw * 842.0 / 595.0
            val cuts = arrayListOf(0.0)
            var y = 0.0
            while (y + pageH < fullH) { y += pageH; cuts.add(y) }
            cuts.add(fullH)
            Plan(cuts, vw.toDouble(), fullH)    // satuan piksel perangkat -> skala 1
        } catch (t: Throwable) {
            null
        }
    }

    private fun buildPlan(o: JSONObject): Plan {
        val w = o.getDouble("w")
        val h = o.getDouble("h")
        val blocks = ArrayList<Block>()
        o.optJSONArray("blocks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val ob = arr.getJSONObject(i)
                val idArr = ob.getJSONArray("ids")
                val ids = ArrayList<String>()
                for (k in 0 until idArr.length()) ids.add(idArr.getString(k))
                blocks.add(Block(ob.getDouble("t"), ob.optBoolean("tb", false), ids))
            }
        }

        // Dokumen Word berhalaman: tiap lembar persis seukuran kertas
        if (o.optBoolean("paged", false)) {
            val n = o.getInt("n").coerceAtLeast(1)
            val ph = o.getDouble("ph")
            val period = o.getDouble("period")
            val top = o.getDouble("top")
            val cuts = (0..n).map { top + it * period }
            return Plan(
                cuts, w, h, blocks,
                xOff = o.getDouble("left"),
                pageHeights = List(n) { ph },
                pdfW = Math.round(w * 0.75).toInt(),     // 1 piksel CSS = 0,75 poin
                pdfH = Math.round(ph * 0.75).toInt()
            )
        }

        val bottoms = ArrayList<Double>()
        o.optJSONArray("b")?.let { for (i in 0 until it.length()) bottoms.add(it.getDouble(i)) }
        bottoms.sort()
        val forced = ArrayList<Double>()
        o.optJSONArray("pb")?.let { for (i in 0 until it.length()) forced.add(it.getDouble(i)) }
        forced.sort()

        val pageH = w * 842.0 / 595.0
        val cuts = arrayListOf(0.0)
        var start = 0.0
        var guard = 0
        while (start < h - 1 && guard++ < 3000) {
            val limit = start + pageH
            val f = forced.firstOrNull { it > start + 1 && it <= limit && it < h - 1 }
            if (f != null) { cuts.add(f); start = f; continue }
            if (limit >= h) { cuts.add(h); break }
            var cut = limit
            for (x in bottoms) if (x > start + pageH * 0.4 && x <= limit) cut = x   // terurut naik -> yang terakhir = terbesar
            cuts.add(cut)
            start = cut
        }
        if (cuts.size < 2) cuts.add(maxOf(h, 1.0))
        if (cuts.last() < h - 1) cuts.add(h)
        return Plan(cuts, w, h, blocks)
    }

    fun render(plan: Plan, onPage: (Int, Bitmap) -> Unit, onDone: (String?) -> Unit) =
        render(plan, Int.MAX_VALUE, onPage, onDone)

    /** Gambar tiap halaman satu per satu (thread utama), paling banyak [maxPages]. [onPage] harus selesai memakai bitmap. */
    fun render(plan: Plan, maxPages: Int, onPage: (Int, Bitmap) -> Unit, onDone: (String?) -> Unit) {
        val w = web ?: return onDone("Penampil belum siap")
        try {
            val vw = w.width
            w.measure(
                View.MeasureSpec.makeMeasureSpec(vw, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val fullH = w.measuredHeight
            if (fullH <= 0) return onDone("Gagal mengukur dokumen")
            w.layout(0, 0, vw, fullH)
            val s = fullH / plan.hCss
            val wPx = Math.round(plan.wCss * s).toInt().coerceAtLeast(1)
            val x0 = plan.xOff * s
            val total = minOf(plan.pages, maxPages)
            var i = 0
            fun step() {
                if (i >= total) { onDone(null); return }
                try {
                    val y0 = plan.cuts[i] * s
                    val hPage = plan.pageHeights?.getOrNull(i) ?: (plan.cuts[i + 1] - plan.cuts[i])
                    val h = Math.round(hPage * s).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(wPx, h, Bitmap.Config.ARGB_8888)
                    val c = Canvas(bmp)
                    c.drawColor(Color.WHITE)
                    c.translate((-x0).toFloat(), (-y0).toFloat())
                    w.draw(c)
                    onPage(i, bmp)
                    bmp.recycle()
                    i++
                    w.post { step() }
                } catch (t: Throwable) {
                    onDone(t.message ?: t.javaClass.simpleName)
                }
            }
            step()
        } catch (t: Throwable) {
            onDone(t.message ?: t.javaClass.simpleName)
        }
    }

    fun dispose() {
        val w = web ?: return
        web = null
        try {
            (w.parent as? ViewGroup)?.removeView(w)
            w.destroy()
        } catch (_: Throwable) {}
    }
}
