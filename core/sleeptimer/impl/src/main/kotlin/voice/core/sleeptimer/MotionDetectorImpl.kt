package voice.core.sleeptimer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.core.content.getSystemService
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Watches the accelerometer at its slowest standard rate with batched delivery: lying still, slow
 * drift and breathing are tracked by a moving baseline, while picking up, tilting or jostling the
 * phone leaves it by more than [THRESHOLD].
 */
@ContributesBinding(AppScope::class)
class MotionDetectorImpl(private val context: Context) : MotionDetector {

  override suspend fun detect() {
    val sensorManager = context.getSystemService<SensorManager>() ?: awaitCancellation()
    val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: awaitCancellation()
    suspendCancellableCoroutine { cont ->
      val listener = object : SensorEventListener {
        private var baseline: FloatArray? = null

        override fun onSensorChanged(event: SensorEvent) {
          val values = event.values
          val baseline = baseline ?: run {
            baseline = values.copyOf(3)
            return
          }
          var distanceSquared = 0F
          for (axis in 0..2) {
            val delta = values[axis] - baseline[axis]
            distanceSquared += delta * delta
            baseline[axis] += SMOOTHING * delta
          }
          if (distanceSquared > THRESHOLD * THRESHOLD) {
            sensorManager.unregisterListener(this)
            if (cont.isActive) cont.resume(Unit)
          }
        }

        override fun onAccuracyChanged(
          sensor: Sensor,
          accuracy: Int,
        ) {}
      }
      sensorManager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_NORMAL, MAX_REPORT_LATENCY_US)
      cont.invokeOnCancellation { sensorManager.unregisterListener(listener) }
    }
  }

  private companion object {
    // m/s² away from the baseline: about a 9° tilt or a light jostle; breathing stays well below it.
    const val THRESHOLD = 1.5F

    // At SENSOR_DELAY_NORMAL (about 5 Hz) the baseline follows slow drift within a few seconds.
    const val SMOOTHING = 0.1F

    // Lets the sensor hub batch samples so the CPU wakes for them about once a second.
    const val MAX_REPORT_LATENCY_US = 1_000_000
  }
}
