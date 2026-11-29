package com.giftbot

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.util.DisplayMetrics
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private val REQ_CAPTURE = 1001
    private lateinit var status: TextView
    private lateinit var boots: CheckBox
    private lateinit var mount: EditText
    private lateinit var speedK: EditText
    private lateinit var idle: EditText
    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { updateStatus(); ui.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad / 2, 0, 0) }
        fun number(v: String, decimal: Boolean) = EditText(this).apply {
            setText(v)
            inputType = InputType.TYPE_CLASS_NUMBER or (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
        }

        root.addView(TextView(this).apply { text = "🎁 Frostborn Gift Bot"; textSize = 22f })
        status = TextView(this).apply { setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(status)

        root.addView(Button(this).apply {
            text = "0. Разрешить показ поверх других приложений (для панели ⏸ ⏹)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        })
        root.addView(Button(this).apply {
            text = "1. Включить службу доступности"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })

        boots = CheckBox(this).apply { text = "Ботинки (+35% скорости)"; isChecked = prefs.getBoolean("boots", true) }
        root.addView(boots)
        root.addView(label("Ездовое животное, бонус %  (0 = пешком, 40 = медленная лошадь, 60 = быстрое)"))
        mount = number(prefs.getFloat("mount", 40f).toInt().toString(), false); root.addView(mount)
        root.addView(label("Через сколько секунд тишины ставить свой мешок"))
        idle = number(prefs.getInt("idle", 60).toString(), false); root.addView(idle)
        root.addView(label("Калибровка скорости (SPEED_K). Не доходит до подарка - больше, пробегает мимо - меньше"))
        speedK = number(prefs.getFloat("speedK", 0.010f).toString(), true); root.addView(speedK)

        root.addView(Button(this).apply {
            text = "2. СТАРТ"
            setOnClickListener { onStartClicked() }
        })
        root.addView(Button(this).apply {
            text = "Тест джойстика (через 5 сек: вверх, вправо, вниз, влево)"
            setOnClickListener { testJoystick() }
        })
        root.addView(Button(this).apply {
            text = "СТОП"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureBotService::class.java).setAction(CaptureBotService.ACTION_STOP))
            }
        })
        root.addView(label("После СТАРТ откроется системный запрос записи экрана - разреши. Бот начнёт через 5 секунд: за это время открой игру и встань рядом с мешком. Остановить можно кнопкой «Стоп» в уведомлении."))

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresh) }

    private fun updateStatus() {
        val a11y = if (BotAccessibilityService.instance != null) "✅ служба доступности включена" else "❌ служба доступности ВЫКЛ"
        val run = if (CaptureBotService.running) "▶ бот работает" else "⏸ бот остановлен"
        val ov = if (Settings.canDrawOverlays(this)) "✅ панель поверх игры разрешена" else "❌ панель поверх игры НЕ разрешена (кнопка 0)"
        status.text = "$a11y\n$ov\n$run\n${CaptureBotService.lastLog}"
    }

    private fun testJoystick() {
        if (BotAccessibilityService.instance == null) {
            Toast.makeText(this, "Сначала включи службу доступности (кнопка 1)", Toast.LENGTH_LONG).show(); return
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        val w = max(dm.widthPixels, dm.heightPixels); val h = min(dm.widthPixels, dm.heightPixels)
        Toast.makeText(this, "Открой игру: через 5 секунд персонаж пройдёт 4 направления", Toast.LENGTH_LONG).show()
        moveTaskToBack(true)
        Thread {
            Thread.sleep(5000)
            Human(w, h) { Thread.sleep(it) }.testJoystick()
        }.start()
    }

    private fun saveConfig() {
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putBoolean("boots", boots.isChecked)
            .putFloat("mount", mount.text.toString().toFloatOrNull() ?: 40f)
            .putInt("idle", idle.text.toString().toIntOrNull() ?: 60)
            .putFloat("speedK", speedK.text.toString().toFloatOrNull() ?: 0.010f)
            .apply()
    }

    private fun onStartClicked() {
        if (BotAccessibilityService.instance == null) {
            Toast.makeText(this, "Сначала включи службу доступности (кнопка 1)", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (CaptureBotService.running) { Toast.makeText(this, "Уже работает", Toast.LENGTH_SHORT).show(); return }
        saveConfig()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureBotService::class.java).setAction(CaptureBotService.ACTION_START)
                .putExtra("code", resultCode).putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(this, "Старт через 5 секунд - открой игру", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        }
    }
}
