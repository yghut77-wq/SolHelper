package com.solhelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var proj: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var btn: TextView? = null
    private var box: TextView? = null
    private var boxShown = false
    private val h = Handler(Looper.getMainLooper())
    private var busy = false
    @Volatile private var want = false
    // Automatic screen-change detection (no manual screenshot button needed).
    private var lastSample: Bitmap? = null
    private var lastSampleAt = 0L
    private var lastAnalyzeAt = 0L
    private var autoCaptureReady = false
    private var ignoreChangesUntil = 0L
    private val sampleIntervalMs = 650L
    private val analyzeCooldownMs = 2500L
    private val changeDebounceMs = 900L
    private val armAutoCapture = Runnable { autoCaptureReady = true }
    private var sw = 0
    private var sh = 0

    private val PROMPT = """This is a screenshot of Klondike Solitaire (draw 3). Read the board and return ONLY a JSON object, no markdown, in this exact shape:
{"foundations":{"C":0,"S":0,"H":0,"D":0},"waste":[],"stock":true,"tableau":[{"hidden":0,"up":[]}]}
Rules: foundations = the 4 pile slots at the top left, give the highest rank on each suit pile (A=1 ... K=13, 0 if the slot is empty). waste = face-up cards in the draw area at the top right, the fully visible top card LAST. stock = whether the face-down draw pile still has cards. tableau = exactly 7 columns ordered left to right on screen; hidden = number of face-down cards in the column (count the overlapping blue strips above the first face-up card); up = face-up cards of the column from the first (highest) to the last (bottom-most, playable). Card format: rank (A,2-10,J,Q,K) + suit letter C,S,H,D, e.g. "QH","10S","AC". Empty column: hidden 0, up []."""

    override fun onBind(i: Intent?): IBinder? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        val chId = "sol"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(chId, "المساعد", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, chId)
            .setContentTitle("مساعد السوليتر يعمل")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }

        val code = i.getIntExtra("code", 0)
        val data = i.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        sw = dm.widthPixels
        sh = dm.heightPixels

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        proj = mpm.getMediaProjection(code, data)
        proj!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, h)
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        reader!!.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage()
            if (img != null) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastSampleAt < sampleIntervalMs) {
                    img.close()
                } else {
                    lastSampleAt = now
                    val sample = toBitmap(img, 180)
                    val changed = hasMeaningfulChange(lastSample, sample)
                    lastSample?.recycle()
                    lastSample = sample

                    if (want) {
                        want = false
                        h.removeCallbacks(armAutoCapture)
                        autoCaptureReady = false
                        val bmp = toBitmap(img, 900)
                        img.close()
                        lastAnalyzeAt = now
                        btn?.visibility = View.VISIBLE
                        busy = true
                        Thread { analyze(bmp) }.start()
                    } else if (!busy && now >= ignoreChangesUntil) {
                        if (autoCaptureReady && now - lastAnalyzeAt >= analyzeCooldownMs) {
                            autoCaptureReady = false
                            h.removeCallbacks(armAutoCapture)
                            val bmp = toBitmap(img, 900)
                            img.close()
                            lastAnalyzeAt = now
                            busy = true
                            Thread { analyze(bmp) }.start()
                        } else {
                            img.close()
                            if (changed && now - lastAnalyzeAt >= analyzeCooldownMs) {
                                autoCaptureReady = false
                                h.removeCallbacks(armAutoCapture)
                                h.postDelayed(armAutoCapture, changeDebounceMs)
                            }
                        }
                    } else {
                        img.close()
                    }
                }
            }
        }, h)
        vd = proj!!.createVirtualDisplay(
            "sol", sw, sh, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null
        )
        buildOverlay()
        return START_NOT_STICKY
    }

    private fun toBitmap(img: Image, targetWidth: Int): Bitmap {
        val p = img.planes[0]
        val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, sh, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(p.buffer)
        val crop = Bitmap.createBitmap(full, 0, 0, sw, sh)
        val result = Bitmap.createScaledBitmap(crop, targetWidth, (targetWidth.toFloat() * sh / sw).toInt(), true)
        if (crop !== full) crop.recycle()
        full.recycle()
        return result
    }

    // Compares downscaled frames locally; no image is uploaded unless a stable
    // board change has been detected.
    private fun hasMeaningfulChange(previous: Bitmap?, current: Bitmap): Boolean {
        if (previous == null || previous.width != current.width || previous.height != current.height) return true
        val w = current.width
        val height = current.height
        val a = IntArray(w * height)
        val b = IntArray(w * height)
        previous.getPixels(a, 0, w, 0, 0, w, height)
        current.getPixels(b, 0, w, 0, 0, w, height)
        var different = 0
        val step = 2 // sample every second pixel to keep CPU use low
        var total = 0
        for (y in 0 until height step step) {
            for (x in 0 until w step step) {
                val idx = y * w + x
                val p = a[idx]
                val q = b[idx]
                val delta = kotlin.math.abs(((p shr 16) and 255) - ((q shr 16) and 255)) +
                    kotlin.math.abs(((p shr 8) and 255) - ((q shr 8) and 255)) +
                    kotlin.math.abs((p and 255) - (q and 255))
                if (delta > 65) different++
                total++
            }
        }
        return total > 0 && different.toFloat() / total >= 0.018f
    }

    private fun buildOverlay() {
        val b = TextView(this)
        b.text = "🃏"
        b.textSize = 24f
        b.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(0xCC1A9A52.toInt())
        b.background = bg
        val lp = WindowManager.LayoutParams(
            dp(56), dp(56), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 20
        lp.y = dp(200)
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        b.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt()
                    val dy = (e.rawY - ty).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    lp.x = sx + dx; lp.y = sy + dy
                    wm.updateViewLayout(b, lp)
                    true
                }
                MotionEvent.ACTION_UP -> { if (!moved) onTap(); true }
                else -> false
            }
        }
        btn = b
        wm.addView(b, lp)
    }

    private fun onTap() {
        if (busy) return
        hideBox()
        h.removeCallbacks(armAutoCapture)
        autoCaptureReady = false
        want = true
        h.postDelayed({
            if (want) {
                want = false
                show("تعذر قراءة الشاشة، حاول مرة أخرى")
            }
        }, 3500)
    }

    private fun hideBox() {
        if (boxShown) {
            try { wm.removeView(box) } catch (e: Exception) { }
            boxShown = false
        }
    }

    private fun show(text: String) {
        h.post {
            busy = false
            if (box == null) {
                val t = TextView(this)
                t.setTextColor(Color.WHITE)
                t.textSize = 16f
                t.setPadding(dp(16), dp(12), dp(16), dp(12))
                t.layoutDirection = View.LAYOUT_DIRECTION_RTL
                val bg = GradientDrawable()
                bg.cornerRadius = dp(14).toFloat()
                bg.setColor(0xEE12231A.toInt())
                t.background = bg
                t.setOnClickListener { hideBox() }
                box = t
            }
            box!!.text = text
            // Let the overlay settle before looking for the next board change.
            ignoreChangesUntil = android.os.SystemClock.elapsedRealtime() + 2200L
            if (!boxShown) {
                val lp = WindowManager.LayoutParams(
                    sw - dp(24), WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT
                )
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                lp.y = dp(60)
                wm.addView(box, lp)
                boxShown = true
            }
        }
    }

    private fun analyze(bmp: Bitmap) {
        val res = try {
            // Local pass: detect rank glyphs, attempt conservative suit-template
            // matching, and estimate the screen zone. Uncertain suits remain '?'.
            // The cloud parser still validates pile membership and hidden cards.
            val cardHints = try {
                LocalVision.readCardHints(bmp)
            } catch (_: Exception) {
                emptyList()
            }
            val hintsText = if (cardHints.isEmpty()) "No reliable local card glyphs detected." else
                cardHints.joinToString("; ") { it.asText() }

            val os = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, os)
            val b64 = Base64.encodeToString(os.toByteArray(), Base64.NO_WRAP)
            val key = getSharedPreferences("p", MODE_PRIVATE).getString("key", "") ?: ""
            val img = JSONObject().put("type", "image").put(
                "source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", b64)
            )
            val txt = JSONObject().put("type", "text").put(
                "text", PROMPT + "\nOn-device card hints (rank, optional locally matched suit, normalized x,y and estimated zone; may be incomplete): " + hintsText +
                    "\nUse these only as supporting clues; verify against the image."
            )
            val msg = JSONObject().put("role", "user").put("content", JSONArray().put(img).put(txt))
            val body = JSONObject().put("model", "claude-sonnet-5-5").put("max_tokens", 700)
                .put("messages", JSONArray().put(msg))
            val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 40000
            c.doOutput = true
            c.setRequestProperty("x-api-key", key)
            c.setRequestProperty("anthropic-version", "2023-06-01")
            c.setRequestProperty("content-type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val s = (if (code < 400) c.inputStream else c.errorStream).bufferedReader().use { it.readText() }
            if (code >= 400) {
                "خطأ $code: " + (JSONObject(s).optJSONObject("error")?.optString("message") ?: "")
            } else {
                val t = JSONObject(s).getJSONArray("content").getJSONObject(0).getString("text")
                val m = Regex("\\{[\\s\\S]*\\}").find(t)!!.value
                Solver.solve(JSONObject(m))
            }
        } catch (e: Exception) {
            "تعذرت القراءة: " + (e.message ?: "")
        }
        bmp.recycle()
        show(res)
    }

    override fun onDestroy() {
        hideBox()
        h.removeCallbacks(armAutoCapture)
        lastSample?.recycle()
        lastSample = null
        try { btn?.let { wm.removeView(it) } } catch (e: Exception) { }
        vd?.release()
        reader?.close()
        proj?.stop()
        super.onDestroy()
    }
}
