package org.example.suiji

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import org.vosk.Model
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal class HoldVoice(
    private val activity: Activity,
    private val host: FrameLayout,
    private val worker: Executor,
    private val onComplete: (Result<String>) -> Unit,
) {
    private class Capture(val indicator: VoiceIndicator, val anchor: View) {
        val listening = AtomicBoolean(true)
        var result: Result<String>? = null
    }

    private var capture: Capture? = null
    private var warmed = false
    // The model is accessed only from the single-threaded worker.
    private var model: Model? = null
    val active get() = capture != null
    val isHolding get() = capture?.listening?.get() == true

    private fun model() = model ?: OfflineSpeech.openModel(activity.applicationContext).also { model = it }

    fun warmUp() {
        if (warmed) return
        warmed = true
        worker.execute { runCatching { model() } }
    }

    fun begin(anchor: View): Boolean {
        if (active) return false
        val indicator = VoiceIndicator(host)
        val current = Capture(indicator, anchor)
        capture = current
        indicator.show()
        anchor.announceForAccessibility("正在准备录音")
        worker.execute {
            val result = runCatching {
                if (!current.listening.get()) "" else OfflineSpeech.transcribe(
                    activity.applicationContext, model(), current.listening,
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
        current.indicator.finishing()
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
        current.listening.set(false)
        current.anchor.isPressed = false
        current.indicator.hide()
    }

    fun releaseModel() {
        cancel()
        warmed = false
        worker.execute {
            model?.close()
            model = null
        }
    }
}
