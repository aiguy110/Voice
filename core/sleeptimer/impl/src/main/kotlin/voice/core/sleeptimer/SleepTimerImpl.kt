package voice.core.sleeptimer

import androidx.datastore.core.DataStore
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.data.sleeptimer.SleepTimerPreference
import voice.core.data.store.FadeOutStore
import voice.core.data.store.SleepTimerPreferenceStore
import voice.core.logging.api.Logger
import voice.core.playback.PlayerController
import voice.core.playback.playstate.PlayStateManager
import voice.core.playback.playstate.PlayStateManager.PlayState.Playing
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class SleepTimerImpl internal constructor(
  private val playStateManager: PlayStateManager,
  private val shakeDetector: ShakeDetector,
  private val motionDetector: MotionDetector,
  @SleepTimerPreferenceStore
  private val sleepTimerPreferenceStore: DataStore<SleepTimerPreference>,
  private val playerController: PlayerController,
  @FadeOutStore
  private val fadeOutStore: DataStore<Duration>,
  dispatcherProvider: DispatcherProvider,
  private val tracker: SleepTimerTracker,
) : SleepTimer {

  private val scope = MainScope(dispatcherProvider)
  override val state: StateFlow<SleepTimerState>
    field = MutableStateFlow<SleepTimerState>(SleepTimerState.Disabled)

  private var job: Job? = null
  private var countdownDuration: Duration? = null

  override fun enable(mode: SleepTimerMode) {
    tracker.enabled(mode)
    disable() // cancel any active job first

    job = scope.launch {
      when (mode) {
        is SleepTimerMode.TimedWithDuration -> startCountdown(mode.duration)
        SleepTimerMode.TimedWithDefault -> {
          val pref = sleepTimerPreferenceStore.data.first()
          startCountdown(pref.duration)
        }
        SleepTimerMode.EndOfChapter -> {
          state.value = SleepTimerState.Enabled.WithEndOfChapter
        }
      }
    }
  }

  override fun onPlaybackInteraction() {
    val activeJob = job ?: return
    scope.launch {
      if (sleepTimerPreferenceStore.data.first().resetOnPlaybackInteraction &&
        job === activeJob && state.value is SleepTimerState.Enabled.WithDuration
      ) {
        val duration = countdownDuration ?: return@launch
        enable(SleepTimerMode.TimedWithDuration(duration))
      }
    }
  }

  override fun disable() {
    tracker.disabled()
    job?.cancel()
    job = null
    countdownDuration = null
    state.value = SleepTimerState.Disabled
    playerController.setVolume(1F)
  }

  private tailrec suspend fun startCountdown(duration: Duration) {
    Logger.d("startCountdown(duration=$duration)")
    countdownDuration = duration
    var left = duration
    state.value = SleepTimerState.Enabled.WithDuration(left)
    playerController.setVolume(1F)

    val fadeOutDuration = fadeOutStore.data.first()
    var interval = 500.milliseconds

    coroutineScope {
      val motionReset = launch { resetOnMotion(duration) }
      while (left > Duration.ZERO) {
        suspendUntilPlaying()
        if (left < fadeOutDuration) {
          interval = 200.milliseconds
          updateVolume(left, fadeOutDuration)
        }
        delay(interval)
        left = max((left - interval).inWholeMilliseconds, 0).milliseconds
        state.value = SleepTimerState.Enabled.WithDuration(left)
      }
      motionReset.cancel()
    }
    playerController.setVolume(1f)
    state.value = SleepTimerState.Disabled

    playerController.pauseWithRewind(fadeOutDuration)

    val shakeDetected = detectShakeWithTimeout()
    playerController.setVolume(1F)
    if (shakeDetected) {
      Logger.i("Shake detected, resetting timer")
      playerController.play()
      startCountdown(duration)
    }
  }

  /**
   * While the countdown runs and the setting is on, restarts it when the phone moves. The
   * accelerometer is only on while playing, and rests for [MOTION_RESET_COOLDOWN] after each start
   * so that continuous movement doesn't restart the countdown several times a second.
   */
  private suspend fun resetOnMotion(duration: Duration) {
    combine(
      sleepTimerPreferenceStore.data,
      playStateManager.playStateFlow,
    ) { preference, playState ->
      preference.resetOnMotion && playState == Playing
    }
      .distinctUntilChanged()
      .collectLatest { listen ->
        if (listen) {
          delay(MOTION_RESET_COOLDOWN)
          motionDetector.detect()
          Logger.i("Motion detected, resetting timer")
          enable(SleepTimerMode.TimedWithDuration(duration))
        }
      }
  }

  private suspend fun detectShakeWithTimeout(): Boolean {
    Logger.d("Waiting $SHAKE_TO_RESET_TIME for shake...")
    return withTimeoutOrNull(SHAKE_TO_RESET_TIME) {
      shakeDetector.detect()
      true
    } ?: false
  }

  private fun updateVolume(
    left: Duration,
    fadeOutDuration: Duration,
  ) {
    val percentage = (left / fadeOutDuration).toFloat().coerceIn(0f, 1f)
    val volume = 1 - FastOutSlowInInterpolator().getInterpolation(1 - percentage)
    playerController.setVolume(volume)
  }

  private suspend fun suspendUntilPlaying() {
    if (playStateManager.playState != Playing) {
      Logger.i("Not playing. Waiting for playback to continue.")
      playStateManager.playStateFlow.first { it == Playing }
      Logger.i("Playback resumed.")
    }
  }

  internal companion object {
    val SHAKE_TO_RESET_TIME = 30.seconds
    val MOTION_RESET_COOLDOWN = 10.seconds
  }
}
