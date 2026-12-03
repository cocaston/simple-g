package org.example.suiji

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import java.io.File
import java.io.IOException

internal class SpeechModel(context: Context) {
    companion object {
        const val NAME = "Zipformer Small CTC 中文 INT8"
        private const val MODEL_SIZE = 26_342_340L
        private const val TOKEN_SIZE = 13_366L
        private val downloadLock = Any()
    }

    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val directory = File(context.noBackupFilesDir, "zipformer-zh-int8-2025-04-01")
    private val engine = NativeEngines.speech(context)
    private val onnx = ModelDownload(File(directory, "model.int8.onnx"), BuildConfig.SPEECH_ONNX_URL, MODEL_SIZE,
        "68c9c943840f7d9cf3e8a4970ba50f404feb5277f611fa82b7e72267786fa84a")
    private val tokens = ModelDownload(File(directory, "tokens.txt"), BuildConfig.SPEECH_TOKENS_URL, TOKEN_SIZE,
        "6fed8c6c248516f38e7faa19404b57413e8ce259f1cbc1fa4aebc86eac32fdfd")
    val supported = Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
    val downloadSize get() = MODEL_SIZE + TOKEN_SIZE + (engine?.size ?: 0L)
    val installed get() = onnx.installed && tokens.installed && engine?.installed != false
    val downloadedBytes get() = onnx.downloadedBytes + tokens.downloadedBytes + (engine?.downloadedBytes ?: 0L)
    val bytesComplete get() = onnx.bytesComplete && tokens.bytesComplete && engine?.bytesComplete != false

    fun network(unmetered: Boolean): Network? = connectivity.activeNetwork?.takeIf {
        connectivity.canDownloadModel(it, unmetered)
    }

    fun download(network: Network?, unmetered: Boolean) = synchronized(downloadLock) {
        if (installed) return
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建语音模型目录")
        val allowed = { network != null && connectivity.activeNetwork == network && connectivity.canDownloadModel(network, unmetered) }
        engine?.download(network, allowed)
        tokens.download(network, allowed)
        onnx.download(network, allowed)
    }

    fun openRecognizer(): OnlineRecognizer {
        if (!installed) throw IOException("语音模型尚未就绪")
        engine?.load()
        return OfflineSpeech.openModel(onnx.file, tokens.file)
    }
}
