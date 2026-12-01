package com.solhelper

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var keyBox: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("p", MODE_PRIVATE)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.layoutDirection = View.LAYOUT_DIRECTION_RTL
        col.setPadding(48, 120, 48, 48)

        val title = TextView(this)
        title.text = "مساعد السوليتر"
        title.textSize = 24f
        val info = TextView(this)
        info.text = "١) الصق مفتاح Anthropic API.\n٢) اضغط تشغيل ووافق على الصلاحيات.\n٣) افتح اللعبة؛ سيراقب التطبيق تغيّر الشاشة تلقائياً.\n٤) يحاول التعرف محلياً على قيمة الورقة ورمز نوعها وموقعها؛ لا يعتمد أي رمز غير واضح، ويرسل الصورة للتحقق السحابي عند الحاجة. اضغط الأيقونة للتحليل اليدوي."
        info.setPadding(0, 24, 0, 24)

        keyBox = EditText(this)
        keyBox.hint = "sk-ant-..."
        keyBox.layoutDirection = View.LAYOUT_DIRECTION_LTR
        keyBox.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyBox.setText(prefs.getString("key", ""))

        val start = Button(this)
        start.text = "تشغيل"
        val stop = Button(this)
        stop.text = "إيقاف"

        start.setOnClickListener {
            val k = keyBox.text.toString().trim()
            if (!k.startsWith("sk-")) {
                Toast.makeText(this, "الصق المفتاح أولاً", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            prefs.edit().putString("key", k).apply()
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "فعّل العرض فوق التطبيقات ثم ارجع واضغط تشغيل", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), 100)
        }
        stop.setOnClickListener {
            stopService(Intent(this, OverlayService::class.java))
        }

        col.addView(title)
        col.addView(info)
        col.addView(keyBox)
        col.addView(start)
        col.addView(stop)
        val sv = ScrollView(this)
        sv.addView(col)
        setContentView(sv)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, OverlayService::class.java)
            i.putExtra("code", resultCode)
            i.putExtra("data", data)
            startForegroundService(i)
            finish()
        }
    }
}
