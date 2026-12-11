package org.example.suiji

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal class OnlineSpeechUnavailable : IOException()

internal class HoldVoice(
    private val activity: Activity,
    private val host: FrameLayout,
    private val worker: Executor,
    private val openRecognizer: () -> OnlineRecognizer,
    private val offlineAvailable: () -> Boolean,
    private val onReleased: () -> Unit,
    private val onComplete: (Result<String>) -> Unit,
) {
    private class Capture(val indicator: VoiceIndicator, val anchor: View) {
        val listening = AtomicBoolean(true)
        val cancelled = AtomicBoolean()
        var result: Result<String>? = null
    }

    private var capture: Capture? = null
    // The model is accessed only from the single-threaded worker.
    private var model: OnlineRecognizer? = null
    val active get() = capture != null
    val isHolding get() = capture?.listening?.get() == true

    private fun model() = model ?: openRecognizer().also { model = it }

    fun begin(anchor: View, online: ((ShortArray, () -> Boolean) -> String?)?): Boolean {
        if (active) return false
        val indicator = VoiceIndicator(host)
        val current = Capture(indicator, anchor)
        capture = current
        indicator.show()
        anchor.announceForAccessibility("正在准备录音")
        worker.execute {
            val result = runCatching {
                val audio = OfflineSpeech.capture(
                    activity.applicationContext, current.listening,
                    onReady = { activity.runOnUiThread {
                        if (capture === current && current.listening.get()) {
                            indicator.listening()
                            anchor.announceForAccessibility("正在录音")
                        }
                    } },
                    onLevel = { level -> activity.runOnUiThread {
                        if (capture === current && current.listening.get()) indicator.level(level)
                    } },
                )
                if (audio.isEmpty() || current.cancelled.get()) return@runCatching ""
                val text = try { online?.invoke(audio) { !current.cancelled.get() } } catch (_: Exception) { null }
                when {
                    current.cancelled.get() -> ""
                    !text.isNullOrBlank() -> text
                    offlineAvailable() -> OfflineSpeech.transcribe(model(), audio)
                    text != null -> ""
                    else -> throw OnlineSpeechUnavailable()
                }
            }
            activity.runOnUiThread {
                if (capture !== current) return@runOnUiThread
                current.result = result
                if (!current.listening.get()) complete(current)
                else if (result.isFailure) indicator.failed()
            }
        }
        return true
    }

    fun release(anchor: View) {
        val current = capture ?: return
        if (current.anchor !== anchor || !current.listening.getAndSet(false)) return
        current.indicator.hide()
        onReleased()
        if (current.result != null) complete(current)
    }

    private fun complete(current: Capture) {
        val result = requireNotNull(current.result)
        cancel()
        onComplete(result)
    }

    fun cancel() {
        val current = capture ?: return
        capture = null
        current.cancelled.set(true)
        current.listening.set(false)
        current.anchor.isPressed = false
        current.indicator.hide()
    }

    fun releaseModel() {
        worker.execute {
            model?.release()
            model = null
        }
    }
}
