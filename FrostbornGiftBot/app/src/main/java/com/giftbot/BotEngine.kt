package com.giftbot

import android.content.Context
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** Настройки, которые пользователь меняет в приложении. */
data class BotConfig(
    val boots: Boolean = true,          // ботинки +35% скорости
    val mountBonus: Double = 0.40,      // 0 = пешком, 0.40 = медленная лошадь ... 0.60 = быстрая
    val speedK: Double = 0.010,         // калибровка: px экрана за 1 мс на единицу скорости
    val idlePlaceSec: Int = 60          // сколько секунд ждать, прежде чем ставить свой мешок
) {
    val playerSpeed get() = 30.0 * (1 + (if (boots) 0.35 else 0.0) + mountBonus)
    val moveSpeed get() = playerSpeed * speedK
}

/** Константы раскладки интерфейса (доли экрана), подобраны по скриншотам 2412x1080. */
object Cfg {
    const val JOY_X = 0.146; const val JOY_Y = 0.702; const val JOY_RADIUS = 0.04
    const val CHAR_X = 0.49; const val CHAR_Y = 0.43
    const val INTERACT_DIST = 0.05
    const val SEARCH_FRAC = 0.50
    const val BUTTON_THR = 0.78; const val ITEM_THR = 0.70
    const val INV_THR = 0.72; const val USE_THR = 0.72; const val QUICK_THR = 0.66
    const val INV_X = 0.703; const val INV_Y = 0.898
    const val IDLE_TIMEOUT_MS = 7000L
    const val DS = 0.5                                   // поиск на уменьшенной в 2 раза картинке (быстрее)
    val SCALES = doubleArrayOf(0.7, 0.85, 1.0, 1.15, 1.3, 1.5, 1.8, 2.2)
}

class Templates(ctx: Context) {
    private val assets = ctx.assets
    private fun load(name: String): Mat? = try {
        val bytes = assets.open(name).use { it.readBytes() }
        val m = Imgcodecs.imdecode(MatOfByte(*bytes), Imgcodecs.IMREAD_COLOR)
        if (m.empty()) null else m
    } catch (e: Exception) { null }

    val button = load("button.png")          // кнопка "взять"
    val gift = load("gift_item.png")         // подарок на земле
    val invItem = load("inv_item.png")       // подарок в инвентаре / быстром слоте
    val useBtn = load("use_button.png")      // кнопка Use
    val invTab = load("inv_tab.png")         // вкладка Inventory
    val invBtn = load("inventory_btn.png")   // кнопка открытия инвентаря
}

class BotEngine(
    private val tpl: Templates,
    private val cfg: BotConfig,
    private val grab: () -> Mat?,          // новый скриншот BGR (предыдущий становится недействительным)
    private val isRunning: () -> Boolean,
    private val log: (String) -> Unit
) {
    private class Hit(val score: Double, val x: Int, val y: Int)
    private val cache = HashMap<String, Mat>()
    private val rnd = Random(System.nanoTime())

    private fun sleep(ms: Long) {
        var left = ms
        try {
            while (left > 0 && isRunning()) { val s = min(left, 100L); Thread.sleep(s); left -= s }
        } catch (_: InterruptedException) {}
    }

    // ---------- жесты ----------
    private fun tap(x: Int, y: Int) {
        sleep(rnd.nextLong(80, 220))
        BotAccessibilityService.instance?.tap(
            (x + rnd.nextInt(-3, 4)).toFloat(), (y + rnd.nextInt(-3, 4)).toFloat(), rnd.nextLong(40, 90)
        )
    }

    private fun walkToward(tx: Int, ty: Int, w: Int, h: Int) {
        val dx = tx - w * Cfg.CHAR_X; val dy = ty - h * Cfg.CHAR_Y
        val d = hypot(dx, dy)
        if (d < 1) return
        val jx = w * Cfg.JOY_X; val jy = h * Cfg.JOY_Y; val r = w * Cfg.JOY_RADIUS
        val dur = (min(1200.0, max(200.0, d / cfg.moveSpeed)) + rnd.nextInt(-40, 61)).toLong()
        BotAccessibilityService.instance?.joystick(
            jx.toFloat(), jy.toFloat(), (jx + dx / d * r).toFloat(), (jy + dy / d * r).toFloat(), dur
        )
        sleep(rnd.nextLong(100, 250))
    }

    // ---------- поиск по шаблону (несколько масштабов) ----------
    private fun scaled(name: String, t: Mat, s: Double): Mat = cache.getOrPut("$name@$s") {
        val out = Mat()
        Imgproc.resize(t, out, Size(), s, s, if (s < 1.0) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR)
        out
    }

    private fun findAll(scr: Mat, name: String, t: Mat, thr: Double, area: Rect?, maxN: Int): List<Hit> {
        val full = Rect(0, 0, scr.cols(), scr.rows())
        val a = area ?: full
        val x0 = max(0, a.x); val y0 = max(0, a.y)
        val x1 = min(full.width, a.x + a.width); val y1 = min(full.height, a.y + a.height)
        if (x1 - x0 < 10 || y1 - y0 < 10) return emptyList()
        val roi = Rect(x0, y0, x1 - x0, y1 - y0)

        val small = Mat()
        Imgproc.resize(Mat(scr, roi), small, Size(), Cfg.DS, Cfg.DS, Imgproc.INTER_AREA)
        val found = ArrayList<Hit>()
        for (s in Cfg.SCALES) {
            val tt = scaled(name, t, s * Cfg.DS)
            if (tt.cols() < 6 || tt.rows() < 6 || small.cols() < tt.cols() || small.rows() < tt.rows()) continue
            val res = Mat()
            Imgproc.matchTemplate(small, tt, res, Imgproc.TM_CCOEFF_NORMED)
            Core.patchNaNs(res, -1.0)
            for (i in 0 until maxN) {
                val mm = Core.minMaxLoc(res)
                if (mm.maxVal < thr) break
                val cx = mm.maxLoc.x + tt.cols() / 2.0
                val cy = mm.maxLoc.y + tt.rows() / 2.0
                found.add(Hit(mm.maxVal, roi.x + (cx / Cfg.DS).toInt(), roi.y + (cy / Cfg.DS).toInt()))
                Imgproc.rectangle(
                    res, Point(mm.maxLoc.x - tt.cols() / 2.0, mm.maxLoc.y - tt.rows() / 2.0),
                    Point(mm.maxLoc.x + tt.cols() / 2.0, mm.maxLoc.y + tt.rows() / 2.0), Scalar(-1.0), -1
                )
            }
            res.release()
        }
        small.release()
        found.sortByDescending { it.score }
        val out = ArrayList<Hit>()
        for (f in found) if (out.none { hypot((it.x - f.x).toDouble(), (it.y - f.y).toDouble()) < 20 }) out.add(f)
        return out
    }

    private fun tapTemplate(name: String, t: Mat, thr: Double, label: String): Boolean {
        for (i in 0 until 3) {
            if (!isRunning()) return false
            val scr = grab()
            if (scr != null) {
                val r = findAll(scr, name, t, thr, null, 1)
                if (r.isNotEmpty()) { log("нажимаю: $label"); tap(r[0].x, r[0].y); return true }
            }
            sleep(700)
        }
        log("не нашёл: $label")
        return false
    }

    // ---------- постановка своего мешка ----------
    private fun placeOwnGift() {
        val item = tpl.invItem ?: return
        val use = tpl.useBtn ?: return
        log("минуту никто не ставит мешок: ставлю свой")

        // 0) подарок в первых 5 быстрых слотах (внизу справа) - просто нажимаем на него
        grab()?.let { scr ->
            val w = scr.cols(); val h = scr.rows()
            val slots = Rect((w * 0.70).toInt(), (h * 0.80).toInt(), (w * 0.30).toInt(), (h * 0.20).toInt())
            val r = findAll(scr, "inv_item", item, Cfg.QUICK_THR, slots, 1)
            if (r.isNotEmpty()) {
                log("подарок в быстром слоте: нажимаю")
                tap(r[0].x, r[0].y); sleep(rnd.nextLong(1200, 1800)); return
            }
        }

        // 1) открыть инвентарь (по картинке, иначе по координатам)
        var opened = false
        tpl.invBtn?.let { opened = tapTemplate("inv_btn", it, Cfg.INV_THR, "кнопка инвентаря") }
        if (!opened) {
            grab()?.let { scr ->
                tap((scr.cols() * Cfg.INV_X).toInt(), (scr.rows() * Cfg.INV_Y).toInt()); opened = true
            }
        }
        sleep(rnd.nextLong(900, 1400))

        // 2) вкладка Inventory (а не Wallet)
        if (opened) tpl.invTab?.let { tab ->
            grab()?.let { scr ->
                val r = findAll(scr, "inv_tab", tab, 0.72, null, 1)
                if (r.isNotEmpty()) { tap(r[0].x, r[0].y); sleep(rnd.nextLong(600, 900)) }
            }
        }

        // 3) подарок -> Use (инвентарь после Use закрывается сам)
        if (opened && tapTemplate("inv_item2", item, Cfg.INV_THR, "подарок в инвентаре")) {
            sleep(rnd.nextLong(700, 1100))
            tapTemplate("use", use, Cfg.USE_THR, "кнопка Use")
        }
        sleep(rnd.nextLong(1200, 1800))
    }

    // ---------- главный цикл ----------
    fun run() {
        val button = tpl.button; val gift = tpl.gift
        if (button == null || gift == null) { log("нет шаблонов button/gift в assets"); return }
        val autoPlace = tpl.invItem != null && tpl.useBtn != null
        var lastAction = System.currentTimeMillis()
        var taps = 0; var stuck = 0; var sameTaps = 0
        log("работаю: встань рядом с мешком")

        while (isRunning()) {
            val scr = grab()
            if (scr == null) { sleep(500); continue }
            val w = scr.cols(); val h = scr.rows()
            val chx = (w * Cfg.CHAR_X).toInt(); val chy = (h * Cfg.CHAR_Y).toInt()

            // 1) кнопка "взять" (нижнюю полосу пропускаем: там белый мешок = инвентарь)
            val btn = findAll(scr, "button", button, Cfg.BUTTON_THR, null, 4).filter { it.y < h * 0.85 }
            if (btn.isNotEmpty()) {
                taps++
                log("кнопка 'взять': нажимаю ($taps)")
                tap(btn[0].x, btn[0].y)
                lastAction = System.currentTimeMillis(); stuck = 0
                if (++sameTaps > 6) { log("кнопка не пропадает, жду"); sleep(5000); sameTaps = 0 }
                sleep(rnd.nextLong(1000, 1800))
                continue
            }
            sameTaps = 0

            // 2) подарки вокруг персонажа - идём к ближайшему
            val r = (min(w, h) * Cfg.SEARCH_FRAC).toInt()
            val gifts = findAll(scr, "gift", gift, Cfg.ITEM_THR, Rect(chx - r, chy - r, r * 2, r * 2), 6)
            val best = gifts.minByOrNull { hypot((it.x - chx).toDouble(), (it.y - chy).toDouble()) }
            if (best != null) {
                lastAction = System.currentTimeMillis()
                val bd = hypot((best.x - chx).toDouble(), (best.y - chy).toDouble())
                if (bd < w * Cfg.INTERACT_DIST) {              // стоим на подарке, а кнопки нет
                    if (++stuck > 4) { log("не получается подобрать, пропускаю"); stuck = 0; sleep(10000) }
                    else sleep(600)
                    continue
                }
                stuck = 0
                log("иду к подарку ${best.x},${best.y}")
                walkToward(best.x, best.y, w, h)
                continue
            }

            // 3) ничего нет: если долго тихо - ставим свой мешок
            val idle = System.currentTimeMillis() - lastAction
            if (autoPlace && idle > cfg.idlePlaceSec * 1000L) {
                placeOwnGift()
                lastAction = System.currentTimeMillis(); taps = 0
                continue
            }
            if (taps > 0 && idle > Cfg.IDLE_TIMEOUT_MS) { log("подарков больше нет, жду следующий мешок"); taps = 0 }
            sleep(1500)
        }
        log("остановлен")
    }
}
