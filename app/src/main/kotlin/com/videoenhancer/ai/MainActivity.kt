package com.videoenhancer.ai

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.File

class MainActivity : Activity() {

    private var oldUri: Uri? = null
    private var refUri: Uri? = null
    private var refW = 0
    private var refH = 0
    @Volatile private var cancelled = false
    @Volatile private var working = false

    private lateinit var tvOld: TextView
    private lateinit var tvRef: TextView
    private lateinit var tvStatus: TextView
    private lateinit var bar: ProgressBar
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var spRes: Spinner
    private lateinit var spFps: Spinner
    private lateinit var cbNnapi: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#0F1220"))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F1220"))
            addView(root)
        }
        setContentView(scroll)

        fun text(s: String, size: Float = 14f, color: String = "#EEF0FA") = TextView(this).apply {
            this.text = s; textSize = size; setTextColor(Color.parseColor(color))
            gravity = Gravity.START; setPadding(0, dp(6), 0, dp(6))
        }
        fun button(s: String, bg: String = "#5B8CFF") = Button(this).apply {
            this.text = s; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor(bg))
            val lp = LinearLayout.LayoutParams(-1, dp(52)); lp.topMargin = dp(8); layoutParams = lp
        }

        root.addView(text("محسّن دقة الفيديو بالذكاء الاصطناعي", 22f))
        root.addView(text("يرفع دقة الفيديو القديم باستخدام Real-ESRGAN على جهازك، ويطابق دقة فيديو جديد.", 13f, "#9AA1C4"))

        val b1 = button("١) اختر الفيديو القديم")
        tvOld = text("لم يتم الاختيار", 13f, "#9AA1C4")
        b1.setOnClickListener { pick(1) }
        root.addView(b1); root.addView(tvOld)

        root.addView(text("٢) الدقة المطلوبة"))
        spRes = Spinner(this)
        spRes.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("مطابقة دقة فيديو جديد (اختره بالأسفل)", "720", "1080"))
        spRes.setSelection(2)
        root.addView(spRes)
        val b2 = button("اختر الفيديو الجديد (لقراءة دقته فقط)", "#232949")
        tvRef = text("", 13f, "#9AA1C4")
        b2.setOnClickListener { pick(2) }
        root.addView(b2); root.addView(tvRef)

        root.addView(text("٣) عدد الإطارات في الثانية للمعالجة (أقل = أسرع)"))
        spFps = Spinner(this)
        spFps.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("5", "8", "10", "15", "24"))
        spFps.setSelection(2)
        root.addView(spFps)

        cbNnapi = CheckBox(this).apply {
            text = "تسريع بمعالج الذكاء الاصطناعي NNAPI (تجريبي — إن لم يتحسن الأداء أو ظهر خطأ ألغِ التحديد)"
            setTextColor(Color.parseColor("#EEF0FA")); textSize = 13f
        }
        root.addView(cbNnapi)

        btnStart = button("ابدأ التحسين", "#37D6A6").apply { setTextColor(Color.parseColor("#06281E")) }
        btnCancel = button("إيقاف", "#FF6B6B").apply { visibility = View.GONE }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        tvStatus = text("جاهز.", 13f, "#9AA1C4")
        btnStart.setOnClickListener { start() }
        btnCancel.setOnClickListener { cancelled = true }
        root.addView(btnStart); root.addView(btnCancel); root.addView(bar); root.addView(tvStatus)

        root.addView(text("تنبيه: التحسين بالذكاء الاصطناعي بطيء على الهاتف (قد يستغرق عدة ثوانٍ لكل إطار). يُفضّل استخدام مقاطع قصيرة، وإبقاء التطبيق والشاشة مفتوحين.", 12f, "#FFD37A"))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pick(code: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT).apply { type = "video/*"; addCategory(Intent.CATEGORY_OPENABLE) }
        startActivityForResult(i, code)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        try {
            val r = MediaMetadataRetriever()
            r.setDataSource(this, uri)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            r.release()
            if (requestCode == 1) {
                oldUri = uri; tvOld.text = "الدقة الأصلية: ${w}×${h}"
            } else {
                refUri = uri; refW = w; refH = h; tvRef.text = "دقة الفيديو الجديد: ${w}×${h}"
                spRes.setSelection(0)
            }
        } catch (e: Exception) {
            tvStatus.text = "تعذّر قراءة الفيديو: ${e.message}"
        }
    }

    private fun even16(v: Double) = (Math.round(v / 16.0) * 16).toInt().coerceAtLeast(16)

    private fun start() {
        val old = oldUri ?: run { tvStatus.text = "اختر الفيديو القديم أولاً."; return }
        if (working) return

        // old video size
        val r = MediaMetadataRetriever()
        r.setDataSource(this, old)
        var sw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
        var sh = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        r.release()
        if (rot == 90 || rot == 270) { val t = sw; sw = sh; sh = t }

        val outW: Int
        val outH: Int
        when (spRes.selectedItemPosition) {
            0 -> {
                if (refUri == null) { tvStatus.text = "اختر الفيديو الجديد لقراءة دقته."; return }
                val portrait = sh > sw
                val short = minOf(refW, refH).toDouble()
                val long = maxOf(refW, refH).toDouble()
                val boxW = if (portrait) short else long
                val boxH = if (portrait) long else short
                val sc = minOf(boxW / sw, boxH / sh)
                outW = even16(sw * sc); outH = even16(sh * sc)
            }
            else -> {
                val short = if (spRes.selectedItemPosition == 1) 720.0 else 1080.0
                val sc = short / minOf(sw, sh)
                outW = even16(sw * sc); outH = even16(sh * sc)
            }
        }
        val fps = spFps.selectedItem.toString().toInt()

        cancelled = false; working = true
        btnStart.isEnabled = false; btnCancel.visibility = View.VISIBLE
        tvStatus.text = "تحميل النموذج…"
        bar.progress = 0

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videoenhancer:work")
        wl.acquire(6 * 60 * 60 * 1000L)

        val useNnapi = cbNnapi.isChecked
        Thread {
            val tmp = File(cacheDir, "out.mp4")
            try {
                Upscaler(this, useNnapi).use { up ->
                    VideoPipeline(this).run(old, tmp, outW, outH, fps, up,
                        onProgress = { done, total, spf ->
                            val left = ((total - done) * spf).toInt()
                            runOnUiThread {
                                bar.progress = done * 1000 / total
                                tvStatus.text = "إطار $done من $total — المتبقي تقريباً ${left / 60} د ${left % 60} ث"
                            }
                        },
                        cancelled = { cancelled })
                }
                val where = saveToGallery(tmp, "enhanced_${outW}x${outH}_${System.currentTimeMillis()}.mp4")
                runOnUiThread { tvStatus.text = "تم! حُفظ الفيديو (${outW}×${outH}) في: $where"; bar.progress = 1000 }
            } catch (e: VideoPipeline.Cancelled) {
                runOnUiThread { tvStatus.text = "تم الإيقاف." }
            } catch (e: java.io.FileNotFoundException) {
                runOnUiThread { tvStatus.text = "ملف النموذج model.onnx غير موجود داخل التطبيق. أعد بناء التطبيق عبر GitHub Actions." }
            } catch (e: Throwable) {
                runOnUiThread { tvStatus.text = "حدث خطأ: ${e.message}" }
            } finally {
                tmp.delete()
                if (wl.isHeld) wl.release()
                working = false
                runOnUiThread { btnStart.isEnabled = true; btnCancel.visibility = View.GONE }
            }
        }.start()
    }

    private fun saveToGallery(src: File, name: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoEnhancer")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)!!
            contentResolver.openOutputStream(uri)!!.use { o -> src.inputStream().use { it.copyTo(o) } }
            cv.clear(); cv.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, cv, null, null)
            return "Movies/VideoEnhancer"
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "VideoEnhancer")
            dir.mkdirs()
            val f = File(dir, name)
            src.copyTo(f, true)
            sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(f)))
            return f.absolutePath
        }
    }
}
