package org.example.suiji

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException

internal class LedgerModel(context: Context) {
    companion object {
        const val NAME = "Qwen2.5-0.5B-Instruct · Q4_0"
        const val FILE_NAME = "qwen2.5-0.5b-instruct-q4_0.gguf"
        private const val SIZE = 428_730_208L
        private const val SHA256 = "7671c0c304e6ce5a7fc577bcb12aba01e2c155cc2efd29b2213c95b18edaf6ed"
        private val downloadLock = Any()
    }

    private val file = File(context.noBackupFilesDir, FILE_NAME)
    private val weights = ModelDownload(file, BuildConfig.LEDGER_MODEL_URL, SIZE, SHA256)
    private val engine = NativeEngines.ledger(context)
    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    val supported = Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
    val downloadSize get() = SIZE + (engine?.size ?: 0L)
    val installed get() = supported && weights.installed && engine?.installed != false
    val bytesComplete get() = weights.bytesComplete && engine?.bytesComplete != false
    val downloadProgress get() = ((weights.downloadedBytes + (engine?.downloadedBytes ?: 0L)) * 100 / downloadSize).toInt()

    fun automaticNetwork(): Network? = connectivity.activeNetwork?.takeIf(::allowsAutomaticDownload)

    private fun allowsAutomaticDownload(network: Network) = connectivity.canDownloadModel(network, unmetered = true)

    fun download(network: Network? = null, verifyOnly: Boolean = false, onProgress: (Int) -> Unit) = synchronized(downloadLock) {
        if (!supported) throw IOException("当前设备使用本机规则解析账目")
        val allowed = { !verifyOnly && (network == null || allowsAutomaticDownload(network)) }
        engine?.download(network, allowed) { onProgress(downloadProgress) }
        weights.download(network, allowed) { onProgress(downloadProgress) }
    }

    fun supplement(draft: VoiceDraft, categories: List<Category>, possible: List<Category>): VoiceDraft {
        if (!installed || possible.isEmpty()) return draft
        engine?.load()
        val choices = possible.mapIndexed { index, category -> "${index + 1}. ${category.name.take(36)}" }
        val source = draft.source.replace('\n', ' ').replace('\r', ' ').take(350)
        val input = "记账原文：$source\n候选分类：\n${choices.joinToString("\n")}"
        return runBlocking {
            val model = Llama.loadModel(file.absolutePath, LlamaConfig(contextSize = 2048, temperature = 0f))
            try {
                val result = Llama.complete(model, input,
                    systemPrompt = "你是中文记账助手。只有明确匹配时才选具体子类。只能判断大类时选该大类的其他，大类也不明确或没有对应选项时输出0。只输出编号。",
                    maxTokens = 12)
                val index = result.text.trim().toIntOrNull() ?: return@runBlocking draft
                val selected = possible.getOrNull(index - 1) ?: return@runBlocking draft
                if (selected.id.isEmpty()) draft.withCategoryFallback(categories, selected.parentName)
                else draft.copy(category = selected.id, parent = selected.parentName, fallbackCategory = null)
            } finally {
                Llama.releaseModel(model)
            }
        }
    }
}
