package fr.scanner.codes

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    data class Scan(val code: String, val st: String, val why: String)

    private val OK = Color.parseColor("#3CCF7A")
    private val NO = Color.parseColor("#E8452C")
    private val INFO = Color.parseColor("#3B4FD8")
    private val PANEL = Color.parseColor("#14204A")

    private lateinit var preview: PreviewView
    private lateinit var photo: ImageView
    private lateinit var flash: View
    private lateinit var aim: View
    private lateinit var res: LinearLayout
    private lateinit var verdict: TextView
    private lateinit var codeTv: TextView
    private lateinit var why: TextView
    private lateinit var toggle: Button
    private lateinit var listEt: EditText
    private lateinit var dupCb: CheckBox
    private lateinit var histBox: LinearLayout

    private val prefs by lazy { getSharedPreferences("scanner", MODE_PRIVATE) }
    private val hist = mutableListOf<Scan>()
    private var lastPhoto: Bitmap? = null

    private val scanner = BarcodeScanning.getClient()
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var running = true
    @Volatile private var busy = false
    private var lastCode = ""
    private var lastTime = 0L
    private var pauseUntil = 0L
    private val tone by lazy { try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90) } catch (e: Exception) { null } }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else {
            why.text = "Autorisez la caméra dans les réglages du téléphone pour scanner."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        photo = findViewById(R.id.photo)
        flash = findViewById(R.id.flash)
        aim = findViewById(R.id.aim)
        res = findViewById(R.id.res)
        verdict = findViewById(R.id.verdict)
        codeTv = findViewById(R.id.code)
        why = findViewById(R.id.why)
        toggle = findViewById(R.id.toggle)
        listEt = findViewById(R.id.list)
        dupCb = findViewById(R.id.dup)
        histBox = findViewById(R.id.hist)
        preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

        listEt.setText(prefs.getString("list", ""))
        dupCb.isChecked = prefs.getBoolean("dup", false)
        listEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { prefs.edit().putString("list", s.toString()).apply() }
        })
        dupCb.setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean("dup", v).apply() }
        loadHist()

        toggle.setOnClickListener {
            running = !running
            toggle.text = if (running) "Mettre le scan en pause" else "Reprendre le scan"
            aim.visibility = if (running) View.VISIBLE else View.GONE
        }
        findViewById<Button>(R.id.manOk).setOnClickListener {
            val et = findViewById<EditText>(R.id.manIn)
            val v = et.text.toString().replace(" ", "")
            if (v.isNotEmpty()) { onCode(v, "saisie manuelle", null); et.setText("") }
        }
        findViewById<Button>(R.id.save).setOnClickListener { saveJpg() }
        var armed = false
        val clear = findViewById<Button>(R.id.clear)
        clear.setOnClickListener {
            if (!armed) {
                armed = true; clear.text = "Confirmer l'effacement"
                main.postDelayed({ armed = false; clear.text = "Tout effacer" }, 3000)
            } else {
                armed = false; clear.text = "Tout effacer"
                hist.clear(); saveHist(); renderHist()
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    // ---------- Caméra et lecture automatique ----------
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            val pv = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(exec) { analyze(it) }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (!running || busy || media == null || System.currentTimeMillis() < pauseUntil) { proxy.close(); return }
        busy = true
        val img = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(img)
            .addOnSuccessListener { list ->
                val b = list.firstOrNull { !it.rawValue.isNullOrBlank() }
                if (b != null) {
                    val text = b.rawValue!!.trim()
                    val now = System.currentTimeMillis()
                    if (!(text == lastCode && now - lastTime < 4000)) {
                        lastCode = text; lastTime = now; pauseUntil = now + 1500
                        onCode(text, fmtName(b.format), preview.bitmap)
                    }
                }
            }
            .addOnCompleteListener { busy = false; proxy.close() }
    }

    private fun fmtName(f: Int) = when (f) {
        Barcode.FORMAT_EAN_13 -> "EAN-13"; Barcode.FORMAT_EAN_8 -> "EAN-8"
        Barcode.FORMAT_UPC_A -> "UPC-A"; Barcode.FORMAT_UPC_E -> "UPC-E"
        Barcode.FORMAT_CODE_128 -> "CODE-128"; Barcode.FORMAT_CODE_39 -> "CODE-39"
        Barcode.FORMAT_CODE_93 -> "CODE-93"; Barcode.FORMAT_ITF -> "ITF"
        Barcode.FORMAT_CODABAR -> "CODABAR"; Barcode.FORMAT_QR_CODE -> "QR"
        Barcode.FORMAT_DATA_MATRIX -> "DATA MATRIX"; Barcode.FORMAT_PDF417 -> "PDF417"
        else -> ""
    }

    // ---------- Verdict ----------
    private fun checksum(c: String): Boolean? {
        if (!c.all { it.isDigit() } || c.length !in listOf(8, 12, 13, 14)) return null
        val d = c.map { it - '0' }
        var s = 0
        d.dropLast(1).reversed().forEachIndexed { i, x -> s += x * (if (i % 2 == 0) 3 else 1) }
        return (10 - s % 10) % 10 == d.last()
    }

    private fun judge(code: String): Pair<String, String> {
        val list = listEt.text.toString().split(Regex("\\s+")).filter { it.isNotBlank() }
        val ck = checksum(code)
        if (ck == false) return "no" to "Clé de contrôle fausse : code mal lu ou invalide"
        if (dupCb.isChecked && hist.any { it.code == code }) return "no" to "Déjà scanné (doublon)"
        if (list.isNotEmpty()) return if (code in list) "ok" to "Présent dans la liste des codes attendus"
                                       else "no" to "Absent de la liste des codes attendus"
        if (ck == true) return "ok" to "Clé de contrôle correcte"
        return "info" to "Code lu (pas de clé de contrôle pour ce format)"
    }

    private fun label(st: String) = when (st) { "ok" -> "✓ BON"; "no" -> "✗ PAS BON"; else -> "LU" }
    private fun color(st: String) = when (st) { "ok" -> OK; "no" -> NO; else -> INFO }

    private fun onCode(code: String, fmt: String, bmp: Bitmap?) {
        val (st, reason) = judge(code)
        val c = color(st)
        (res.background.mutate() as? GradientDrawable)?.apply { setColor(c); setStroke(2, c) }
        val dark = st == "ok"
        val txt = if (dark) Color.parseColor("#06240F") else Color.WHITE
        listOf(verdict, codeTv, why).forEach { it.setTextColor(txt) }
        verdict.text = label(st)
        codeTv.text = code
        why.text = if (fmt.isNotEmpty()) "$reason · $fmt" else reason

        lastPhoto = bmp
        if (bmp != null) {
            photo.setImageBitmap(bmp); photo.visibility = View.VISIBLE
            flash.alpha = 0.85f
            flash.animate().alpha(0f).setDuration(350).start()
            main.postDelayed({ if (running) photo.visibility = View.GONE }, 1500)
        }
        try {
            tone?.startTone(if (st == "no") ToneGenerator.TONE_PROP_NACK else ToneGenerator.TONE_PROP_BEEP, if (st == "no") 350 else 120)
            val vib = getSystemService(Vibrator::class.java)
            vib?.vibrate(if (st == "no") VibrationEffect.createWaveform(longArrayOf(0, 150, 80, 150), -1)
                         else VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}

        hist.add(0, Scan(code, st, reason))
        if (hist.size > 500) hist.removeAt(hist.size - 1)
        saveHist(); renderHist()
    }

    // ---------- Historique ----------
    private fun loadHist() {
        try {
            val a = JSONArray(prefs.getString("hist", "[]"))
            for (i in 0 until a.length()) a.getJSONObject(i).let { hist.add(Scan(it.getString("c"), it.getString("s"), it.getString("w"))) }
        } catch (_: Exception) {}
        renderHist()
    }

    private fun saveHist() {
        val a = JSONArray()
        hist.forEach { a.put(JSONObject().put("c", it.code).put("s", it.st).put("w", it.why)) }
        prefs.edit().putString("hist", a.toString()).apply()
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun renderHist() {
        findViewById<TextView>(R.id.nOk).text = "${hist.count { it.st == "ok" }} bons"
        findViewById<TextView>(R.id.nNo).text = "${hist.count { it.st == "no" }} pas bons"
        histBox.removeAllViews()
        if (hist.isEmpty()) {
            histBox.addView(TextView(this).apply { text = "Aucune lecture pour l'instant."; setTextColor(Color.parseColor("#A9B4DC")) })
            return
        }
        hist.take(100).forEach { h ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            row.addView(View(this).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color(h.st)) }
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(12) }
            })
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            col.addView(TextView(this).apply { text = h.code; setTextColor(Color.WHITE); textSize = 17f; setTypeface(null, Typeface.BOLD) })
            col.addView(TextView(this).apply { text = h.why; setTextColor(Color.parseColor("#A9B4DC")); textSize = 13f })
            row.addView(col)
            row.addView(TextView(this).apply { text = label(h.st); setTextColor(color(h.st)); setTypeface(null, Typeface.BOLD) })
            histBox.addView(row)
        }
    }

    // ---------- Image JPG du dernier scan ----------
    private fun saveJpg() {
        val h = hist.firstOrNull() ?: run { Toast.makeText(this, "Aucun scan à enregistrer", Toast.LENGTH_SHORT).show(); return }
        val W = 1080; val P = 48f; val band = 360
        val ph = lastPhoto?.let { (W.toFloat() * it.height / it.width).toInt() } ?: 0
        val out = Bitmap.createBitmap(W, ph + band, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val c = color(h.st)
        lastPhoto?.let { cv.drawBitmap(it, null, Rect(0, 0, W, ph), Paint(Paint.FILTER_BITMAP_FLAG)) }
        cv.drawRect(0f, ph.toFloat(), W.toFloat(), (ph + band).toFloat(), Paint().apply { color = c })
        if (ph > 0) cv.drawRect(RectF(8f, 8f, W - 8f, ph.toFloat()), Paint().apply { style = Paint.Style.STROKE; strokeWidth = 16f; color = c })
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD }
        p.textSize = 96f; cv.drawText(label(h.st), P, ph + 120f, p)
        p.textSize = 72f; cv.drawText(fit(p, h.code, W - 2 * P), P, ph + 220f, p)
        p.textSize = 32f; p.typeface = Typeface.DEFAULT; cv.drawText(fit(p, h.why, W - 2 * P), P, ph + 300f, p)

        val name = "scan-" + h.code.replace(Regex("[^A-Za-z0-9-]"), "").take(40) + ".jpg"
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Scanner codes")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw Exception()
            contentResolver.openOutputStream(uri)?.use { out.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            Toast.makeText(this, "Image enregistrée dans Galerie › Scanner codes", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Impossible d'enregistrer l'image", Toast.LENGTH_LONG).show()
        }
    }

    private fun fit(p: Paint, s: String, w: Float): String {
        if (p.measureText(s) <= w) return s
        var t = s
        while (t.isNotEmpty() && p.measureText("$t…") > w) t = t.dropLast(1)
        return "$t…"
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdown(); scanner.close(); tone?.release()
    }
}
