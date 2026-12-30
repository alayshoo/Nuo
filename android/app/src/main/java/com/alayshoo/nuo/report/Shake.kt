package com.alayshoo.nuo.report

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.sqrt

/**
 * Tells a hard, deliberate shake from everyday movement: [Jolts] separate
 * jolts within [WindowMs]. Between two jolts the phone must have calmed down,
 * so one long push, a knock or a drop counts once.
 */
class ShakeDetector {
    private val jolts = ArrayDeque<Long>()
    private var calm = true

    /** Takes a reading in m/s², gravity included; true when it completes a shake. */
    fun add(x: Float, y: Float, z: Float, atMs: Long): Boolean {
        val g = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        if (g < CalmG) calm = true
        if (g < JoltG || !calm) return false
        calm = false
        while (jolts.isNotEmpty() && atMs - jolts.first() > WindowMs) jolts.removeFirst()
        jolts.addLast(atMs)
        if (jolts.size < Jolts) return false
        jolts.clear()
        return true
    }

    companion object {
        /** Lying still is 1 g, and walking stays under 2. */
        const val JoltG = 2.7f
        const val CalmG = 1.8f
        /** Five in a second is four a second: running passes [JoltG], but lands three times a second or so. */
        const val Jolts = 5
        const val WindowMs = 1_000L
    }
}

/** The accelerometer, or null on a device without one. */
internal fun accelerometer(context: Context): Sensor? =
    context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

/** Calls [onShake] on a hard shake. The sensor is only read while the app is in front. */
@Composable
fun OnShake(onShake: () -> Unit) {
    val context = LocalContext.current
    val shaken by rememberUpdatedState(onShake)
    LifecycleResumeEffect(context) {
        val detector = ShakeDetector()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                if (detector.add(e.values[0], e.values[1], e.values[2], e.timestamp / 1_000_000)) shaken()
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        val sensors = context.getSystemService(SensorManager::class.java)
        accelerometer(context)?.let { sensors.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        onPauseOrDispose { sensors?.unregisterListener(listener) }
    }
}
