package voice.core.sleeptimer

interface MotionDetector {

  /**
   * Returns once the device moved. Never returns on devices without an accelerometer.
   */
  suspend fun detect()
}
