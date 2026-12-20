package com.drishti.lite.core.df

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Which way the operator is facing, in degrees from TRUE north.
 *
 * Uses the rotation-vector sensor (accelerometer + gyro + magnetometer,
 * fused by Android). The direction reported is the one the phone points:
 * the top edge when the phone lies flat, the back (camera side) when it is
 * held upright against the chest - which is how body-shield DF is done.
 */
class HeadingSensor(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rv: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val r = FloatArray(9)

    @Volatile var headingDeg: Double = Double.NaN
        private set
    /** SensorManager.SENSOR_STATUS_*; LOW or UNRELIABLE means "wave the phone in a figure 8". */
    @Volatile var accuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
        private set
    @Volatile private var declination = 0.0

    val available: Boolean get() = rv != null

    fun start() { rv?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } }

    fun stop() { sm.unregisterListener(this); headingDeg = Double.NaN }

    /** Magnetic to true north, from where the operator is. */
    fun setLocation(lat: Double, lon: Double, altM: Double) {
        declination = GeomagneticField(lat.toFloat(), lon.toFloat(), altM.toFloat(), System.currentTimeMillis()).declination.toDouble()
    }

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(r, e.values)
        // Columns of r are the device axes in world (East, North, Up).
        val yE = r[1]; val yN = r[4]; val yU = r[7]
        val (east, north) = if (abs(yU) < 0.7f) yE to yN else -r[2] to -r[5]
        val mag = Math.toDegrees(atan2(east.toDouble(), north.toDouble()))
        headingDeg = ((mag + declination) % 360 + 360) % 360
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) { accuracy = a }
}
