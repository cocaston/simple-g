package org.example.suiji

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

internal object OfflineSpeech {
    private const val MODEL_NAME = "vosk-model-small-cn-0.22"
    internal const val SAMPLE_RATE = 16000
    private val cjkSpaces = Regex("(?<=[\\p{IsHan}0-9])\\s+(?=[\\p{IsHan}0-9])")

    @Synchronized
    internal fun modelDirectory(context: Context): File {
        val destination = File(context.noBackupFilesDir, MODEL_NAME)
        if (destination.isDirectory) return destination
        val stage = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "speech-model-").toFile()
        try {
            val root = stage.canonicalPath + File.separator
            ZipInputStream(context.assets.open("$MODEL_NAME.zip").buffered()).use { archive ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    val target = File(stage, entry.name).canonicalFile
                    if (!target.path.startsWith(root)) throw IOException("语音模型路径有误")
                    if (entry.isDirectory) target.mkdirs()
                    else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { archive.copyTo(it) }
                    }
                    archive.closeEntry()
                }
            }
            val model = File(stage, MODEL_NAME)
            if (!File(model, "am/final.mdl").isFile || !model.renameTo(destination)) {
                throw IOException("离线语音模型安装失败")
            }
            return destination
        } finally {
            stage.deleteRecursively()
        }
    }

    fun openModel(context: Context) = Model(modelDirectory(context).absolutePath)

    fun transcribe(context: Context, model: Model, listening: AtomicBoolean,
        onReady: () -> Unit, onLevel: (Float) -> Unit,
    ): String {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("未获得麦克风权限")
        }
        if (!listening.get()) return ""
        return Recognizer(model, SAMPLE_RATE.toFloat()).use { recognizer ->
            capture(recognizer, listening, onReady, onLevel)
        }
    }

    @SuppressLint("MissingPermission")
    private fun capture(recognizer: Recognizer, listening: AtomicBoolean, onReady: () -> Unit, onLevel: (Float) -> Unit): String {
        val samples = ShortArray(SAMPLE_RATE / 25)
        val channels = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channels, encoding)
        if (minimum <= 0) throw IOException("无法使用麦克风")
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channels,
            encoding, maxOf(minimum, samples.size * Short.SIZE_BYTES * 2))
        val transcript = StringBuilder()
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("无法使用麦克风")
            if (!listening.get()) return ""
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("麦克风未开始录音")
            onReady()
            while (listening.get()) {
                val length = recorder.read(samples, 0, samples.size)
                if (length < 0) throw IOException("麦克风读取失败")
                if (length == 0) continue
                var energy = 0.0
                for (i in 0 until length) energy += samples[i].toDouble() * samples[i]
                onLevel((sqrt(energy / length) / 3500.0).toFloat().coerceIn(0f, 1f))
                if (recognizer.acceptWaveForm(samples, length) && transcript.length < 1000) {
                    transcript.append(' ').append(textOf(recognizer.result))
                }
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
        transcript.append(' ').append(textOf(recognizer.finalResult))
        return transcript.toString().trim().replace(cjkSpaces, "").take(500)
    }

    private fun textOf(result: String) = JSONObject(result).optString("text").trim()
}
