package com.giftbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

/** Держит запись экрана (MediaProjection) и запускает бота в отдельном потоке. */
class CaptureBotService : Service() {

    companion object {
        const val ACTION_START = "com.giftbot.START"
        const val ACTION_STOP = "com.giftbot.STOP"
        @Volatile var running = false
        @Volatile var lastLog = ""
    }

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var worker: Thread? = null
    private var last: Mat? = null
    private var w = 0
    private var h = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { shutdown(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START || running) return START_NOT_STICKY

        startAsForeground()

        val code = intent.getIntExtra("code", 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra("data", Intent::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
        if (data == null) { say("нет разрешения на запись экрана"); shutdown(); return START_NOT_STICKY }

        if (!OpenCVLoader.initLocal()) { say("не загрузился OpenCV"); shutdown(); return START_NOT_STICKY }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { shutdown() }
        }, Handler(Looper.getMainLooper()))

        // игра идёт в альбомной ориентации
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        w = max(dm.widthPixels, dm.heightPixels); h = min(dm.widthPixels, dm.heightPixels)
        val rd = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = rd
        vdisplay = mp.createVirtualDisplay(
            "giftbot", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            rd.surface, null, null
        )

        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val cfg = BotConfig(
            boots = prefs.getBoolean("boots", true),
            mountBonus = prefs.getFloat("mount", 40f) / 100.0,
            speedK = prefs.getFloat("speedK", 0.010f).toDouble(),
            idlePlaceSec = prefs.getInt("idle", 60)
        )

        running = true
        worker = Thread {
            try {
                say("старт через 5 секунд - открой игру")
                var t = 0
                while (t < 50 && running) { Thread.sleep(100); t++ }
                val engine = BotEngine(Templates(this), cfg, { grab() }, { running }, { say(it) })
                engine.run()
            } catch (e: Exception) {
                say("ошибка: ${e.message}")
            } finally {
                Handler(Looper.getMainLooper()).post { shutdown() }
            }
        }.also { it.start() }
        return START_NOT_STICKY
    }

    /** Новый кадр BGR. Предыдущий возвращённый кадр освобождается. */
    private fun grab(): Mat? {
        val rd = reader ?: return null
        var img = rd.acquireLatestImage()
        var tries = 0
        while (img == null && tries < 20 && running) { Thread.sleep(50); img = rd.acquireLatestImage(); tries++ }
        if (img == null) return null
        try {
            val plane = img.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * w
            val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(plane.buffer)
            val rgba = Mat()
            Utils.bitmapToMat(bmp, rgba)
            bmp.recycle()
            val bgr = Mat()
            Imgproc.cvtColor(Mat(rgba, Rect(0, 0, w, h)), bgr, Imgproc.COLOR_RGBA2BGR)
            rgba.release()
            last?.release()
            last = bgr
            return bgr
        } finally {
            img.close()
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("bot", "Бот", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureBotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "bot")
            .setContentTitle("Frostborn Gift Bot работает")
            .setContentText("Нажми «Стоп», чтобы остановить")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(Notification.Action.Builder(null, "Стоп", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun say(s: String) { lastLog = s; Log.d("GiftBot", s) }

    private fun shutdown() {
        running = false
        try { worker?.join(1500) } catch (_: Exception) {}
        vdisplay?.release(); vdisplay = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        last?.release(); last = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { running = false; super.onDestroy() }
}
