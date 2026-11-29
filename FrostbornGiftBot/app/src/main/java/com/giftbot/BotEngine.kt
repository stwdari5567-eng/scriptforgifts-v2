package com.giftbot

import android.content.Context
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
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

/** Человекоподобные жесты: лёгкая кривизна пути, разная сила нажатия, случайные паузы. */
class Human(private val w: Int, private val h: Int, private val sleeper: (Long) -> Unit) {
    private val rnd = Random(System.nanoTime())
    fun r(a: Long, b: Long): Long = rnd.nextLong(a, b + 1)
    fun chance(p: Double) = rnd.nextDouble() < p

    fun tap(x: Int, y: Int) {
        sleeper(r(80, 220))
        BotAccessibilityService.instance?.tap(
            (x + rnd.nextInt(-3, 4)).toFloat(), (y + rnd.nextInt(-3, 4)).toFloat(), r(40, 90)
        )
    }

    /** Шаг джойстиком в направлении (dx,dy) длительностью durMs - ОДИН непрерывный жест. */
    fun joyStep(dx: Double, dy: Double, durMs: Long) {
        val svc = BotAccessibilityService.instance ?: return
        val len = hypot(dx, dy)
        if (len < 1e-6) return
        val base = atan2(dy, dx)
        val jx = w * Cfg.JOY_X; val jy = h * Cfg.JOY_Y; val r = w * Cfg.JOY_RADIUS
        val pts = ArrayList<Pair<Float, Float>>()
        var drift = 0.0
        val n = 5
        for (i in 0..n) {
            drift = (drift + rnd.nextDouble(-0.07, 0.07)).coerceIn(-0.16, 0.16)   // палец чуть "гуляет" (до ~9 градусов)
            val ang = base + drift
            val mag = r * (0.55 + 0.45 * i / n) * (0.92 + 0.08 * rnd.nextDouble())
            pts.add(Pair((jx + cos(ang) * mag).toFloat(), (jy + sin(ang) * mag).toFloat()))
        }
        svc.path(pts, durMs)
    }

    /** Проверка джойстика без подарков: вверх, вправо, вниз, влево по 1.5 с. */
    fun testJoystick() {
        for ((dx, dy) in listOf(0.0 to -1.0, 1.0 to 0.0, 0.0 to 1.0, -1.0 to 0.0)) {
            joyStep(dx, dy, 1500); sleeper(900)
        }
    }
}

class BotEngine(
    private val tpl: Templates,
    private val cfg: BotConfig,
    private val w: Int,
    private val h: Int,
    private val grab: () -> Mat?,          // новый скриншот BGR (предыдущий становится недействительным)
    private val isRunning: () -> Boolean,
    private val isPaused: () -> Boolean,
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
    private val human = Human(w, h) { sleep(it) }
    private fun tap(x: Int, y: Int) = human.tap(x, y)

    private var lastDirX = 0.0
    private var lastDirY = 0.0
    private var stuckWalks = 0

    /** Один шаг к цели рывками, как человек. Возвращает, на сколько px экрана должен был сдвинуться мир. */
    private fun walkToward(tx: Int, ty: Int): Double {
        val dx = tx - w * Cfg.CHAR_X; val dy = ty - h * Cfg.CHAR_Y
        val d = hypot(dx, dy)
        if (d < 1) return 0.0
        val stepMs = (min(1000.0, max(350.0, d / cfg.moveSpeed)) * (0.85 + 0.25 * Math.random())).toLong()
        human.joyStep(dx, dy, stepMs)
        lastDirX = dx; lastDirY = dy
        sleep(if (human.chance(0.12)) human.r(500, 1100) else human.r(120, 450))   // иногда "задумался"
        return stepMs * cfg.moveSpeed
    }

    /** Упёрлись в препятствие: шаг вбок (поворот на 90 градусов, стороны чередуются), в тупике сначала назад. */
    private fun avoid() {
        val sign = if (stuckWalks % 2 == 1) 1.0 else -1.0
        if (stuckWalks >= 3) { human.joyStep(-lastDirX, -lastDirY, human.r(450, 800)); sleep(human.r(150, 350)) }
        human.joyStep(-lastDirY * sign, lastDirX * sign, human.r(650, 1100))
        sleep(human.r(150, 400))
        if (stuckWalks >= 5) stuckWalks = 0
    }

    /** Центральная часть кадра, серая, уменьшенная - для оценки сдвига мира. */
    private fun smallOf(scr: Mat): Mat {
        val roi = Rect((scr.cols() * 0.25).toInt(), (scr.rows() * 0.20).toInt(), (scr.cols() * 0.50).toInt(), (scr.rows() * 0.60).toInt())
        val gray = Mat(); Imgproc.cvtColor(Mat(scr, roi), gray, Imgproc.COLOR_BGR2GRAY)
        val small = Mat(); Imgproc.resize(gray, small, Size(), 0.25, 0.25, Imgproc.INTER_AREA)
        val f = Mat(); small.convertTo(f, CvType.CV_32F)
        gray.release(); small.release()
        return f
    }
    private fun shiftPx(a: Mat, b: Mat): Double {
        val p = Imgproc.phaseCorrelate(a, b)
        return hypot(p.x, p.y) / 0.25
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
        var lastWalkSmall: Mat? = null
        var lastWalkExpected = 0.0
        log("работаю: встань рядом с мешком")

        while (isRunning()) {
            if (isPaused()) { sleep(300); continue }
            val scr = grab()
            if (scr == null) { sleep(500); continue }
            val chx = (w * Cfg.CHAR_X).toInt(); val chy = (h * Cfg.CHAR_Y).toInt()

            // 0) проверяем, сдвинулся ли мир после прошлого шага; нет - упёрлись в препятствие
            val before = lastWalkSmall
            if (before != null) {
                lastWalkSmall = null
                val after = smallOf(scr)
                val moved = try { shiftPx(before, after) } catch (e: Exception) { 1e9 }
                before.release(); after.release()
                if (lastWalkExpected > 80 && moved < lastWalkExpected * 0.25) {
                    stuckWalks++
                    log("препятствие (сдвиг ${moved.toInt()} из ${lastWalkExpected.toInt()} px), обхожу")
                    avoid()
                    continue
                } else stuckWalks = 0
            }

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
                lastWalkSmall = smallOf(scr)                  // кадр ДО шага
                lastWalkExpected = walkToward(best.x, best.y)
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
