package org.example.suiji

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

internal object OfflineSpeech {
    internal const val SAMPLE_RATE = 16000
    private const val MAX_SECONDS = 60
    private val cjkSpaces = Regex("(?<=[\\p{IsHan}0-9])\\s+(?=[\\p{IsHan}0-9])")

    fun openModel(model: File, tokens: File) = OnlineRecognizer(
        assetManager = null,
        config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                zipformer2Ctc = OnlineZipformer2CtcModelConfig(model = model.absolutePath),
                tokens = tokens.absolutePath,
                numThreads = 2,
            ),
            enableEndpoint = false,
        ),
    )

    @SuppressLint("MissingPermission")
    fun capture(context: Context, listening: AtomicBoolean, onReady: () -> Unit, onLevel: (Float) -> Unit): ShortArray {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("未获得麦克风权限")
        }
        if (!listening.get()) return ShortArray(0)
        val chunk = ShortArray(SAMPLE_RATE / 50)
        val channels = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channels, encoding)
        if (minimum <= 0) throw IOException("无法使用麦克风")
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channels,
            encoding, maxOf(minimum, chunk.size * Short.SIZE_BYTES * 2))
        var samples = ShortArray(SAMPLE_RATE * 5)
        var length = 0
        val limit = SAMPLE_RATE * MAX_SECONDS
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("无法使用麦克风")
            if (!listening.get()) return ShortArray(0)
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("麦克风未开始录音")
            onReady()
            while (listening.get()) {
                val count = recorder.read(chunk, 0, chunk.size)
                if (count < 0) throw IOException("麦克风读取失败")
                if (count == 0) continue
                val end = length + count
                if (end > limit) throw IOException("单次录音最多 ${MAX_SECONDS} 秒")
                if (end > samples.size) samples = samples.copyOf(minOf(limit, samples.size * 2))
                chunk.copyInto(samples, destinationOffset = length, endIndex = count)
                length = end
                var energy = 0.0
                for (i in 0 until count) energy += chunk[i].toDouble() * chunk[i]
                onLevel((sqrt(energy / count) / 3500.0).toFloat().coerceIn(0f, 1f))
            }
            return samples.copyOf(length)
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
    }

    fun transcribe(model: OnlineRecognizer, samples: ShortArray): String {
        // Give the decoder trailing silence to flush the last words after the microphone stops.
        val waveform = FloatArray(samples.size + SAMPLE_RATE * 3 / 10)
        for (i in samples.indices) waveform[i] = samples[i] / 32768f
        val stream = model.createStream()
        return try {
            stream.acceptWaveform(waveform, SAMPLE_RATE)
            stream.inputFinished()
            while (model.isReady(stream)) model.decode(stream)
            model.getResult(stream).text.trim().replace(cjkSpaces, "").take(500)
        } finally {
            stream.release()
        }
    }

    fun wav(samples: ShortArray): ByteArray {
        val size = samples.size * Short.SIZE_BYTES
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + size)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * Short.SIZE_BYTES)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(size)
            asShortBuffer().put(samples)
        }.array()
    }
}
