package com.giftbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Нажимает на экран и водит пальцем (тап / свайп джойстика) вместо ADB. */
class BotAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: BotAccessibilityService? = null
    }

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Отправить штрих и дождаться окончания (блокирует вызывающий поток). */
    fun stroke(sd: StrokeDescription, waitMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val g = GestureDescription.Builder().addStroke(sd).build()
        val posted = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, null)
        if (!posted) return false
        latch.await(waitMs + 1500, TimeUnit.MILLISECONDS)
        return ok
    }

    fun tap(x: Float, y: Float, durMs: Long): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return stroke(StrokeDescription(p, 0, durMs.coerceAtLeast(1)), durMs)
    }

    /** Один непрерывный жест по точкам (палец не отрывается): так джойстик не "отпускается" посреди шага. */
    fun path(points: List<Pair<Float, Float>>, durMs: Long): Boolean {
        if (points.isEmpty()) return false
        val p = Path().apply {
            moveTo(points[0].first, points[0].second)
            for (i in 1 until points.size) lineTo(points[i].first, points[i].second)
        }
        return stroke(StrokeDescription(p, 0, durMs.coerceAtLeast(1)), durMs)
    }
}
