package org.example.suiji

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class LedgerModel(context: Context) {
    companion object {
        const val FILE_NAME = "qwen2.5-0.5b-instruct-q4_0.gguf"
        private const val SIZE = 428_730_208L
        private const val SHA256 = "7671c0c304e6ce5a7fc577bcb12aba01e2c155cc2efd29b2213c95b18edaf6ed"
        private val downloadLock = Any()
    }

    private val file = File(context.noBackupFilesDir, FILE_NAME)
    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    val supported = Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
    val installed get() = supported && file.length() == SIZE

    fun automaticNetwork(): Network? = connectivity.activeNetwork?.takeIf(::allowsAutomaticDownload)

    private fun allowsAutomaticDownload(network: Network): Boolean {
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun download(network: Network? = null, onProgress: (Int) -> Unit) = synchronized(downloadLock) {
        if (!supported) throw IOException("当前设备使用本机规则解析账目")
        if (installed) return
        val partial = File(file.parentFile, "$FILE_NAME.part")
        if (partial.length() > SIZE) partial.delete()
        if (partial.length() < SIZE) fetch(partial, network, onProgress)
        if (partial.length() != SIZE) throw IOException("下载未完成，可继续下载")
        onProgress(100)
        val digest = MessageDigest.getInstance("SHA-256")
        partial.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (hash != SHA256) {
            partial.delete()
            throw IOException("模型校验失败，请重新下载")
        }
        Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Unit
    }

    private fun fetch(partial: File, network: Network?, onProgress: (Int) -> Unit) {
        val offset = partial.length()
        val url = URI(BuildConfig.LEDGER_MODEL_URL).toURL()
        if (network != null && !allowsAutomaticDownload(network)) throw IOException("等待非计费网络")
        val connection = (network?.openConnection(url) ?: url.openConnection()) as javax.net.ssl.HttpsURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
        try {
            val append = when (connection.responseCode) {
                200 -> false
                206 -> {
                    val expected = "bytes $offset-${SIZE - 1}/$SIZE"
                    if (connection.getHeaderField("Content-Range") != expected) {
                        throw IOException("模型下载范围无效")
                    }
                    true
                }
                else -> throw IOException("暂时无法连接模型下载源")
            }
            var written = if (append) offset else 0L
            var lastPercent = -1
            var nextNetworkCheck = 0L
            connection.inputStream.use { stream ->
                partial.outputStreamForDownload(append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val now = SystemClock.elapsedRealtime()
                        if (network != null && now >= nextNetworkCheck) {
                            if (!allowsAutomaticDownload(network)) throw IOException("等待非计费网络")
                            nextNetworkCheck = now + 1000
                        }
                        val count = stream.read(buffer)
                        if (count < 0) break
                        written += count
                        if (written > SIZE) throw IOException("模型文件大小不符")
                        output.write(buffer, 0, count)
                        val percent = (written * 100 / SIZE).toInt().coerceAtMost(99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    fun supplement(draft: VoiceDraft, categories: List<Category>): VoiceDraft {
        if (!installed || !needsCategory(draft)) return draft
        val eligible = categories.filter { it.type == VoiceDraftParser.categoryType(draft.kind) }
        val parents = eligible.filter { it.childName.isNotBlank() }.map(Category::parentName).toSet()
        val possible = eligible.filter {
            (draft.parent == null || it.parentName == draft.parent) &&
                (it.childName.isNotBlank() || it.name !in parents)
        }.take(36)
        if (possible.isEmpty()) return draft
        val choices = possible.mapIndexed { index, category -> "${index + 1}. ${category.name.take(36)}" }
        val source = draft.source.replace('\n', ' ').replace('\r', ' ').take(350)
        val input = "记账原文：$source\n候选分类：\n${choices.joinToString("\n")}"
        return runBlocking {
            val model = Llama.loadModel(file.absolutePath, LlamaConfig(contextSize = 2048, temperature = 0f))
            try {
                val result = Llama.complete(model, input, systemPrompt = "你是中文记账助手。从候选分类中选最贴切的一项，原样输出编号，无合适的输出0。", maxTokens = 12)
                val index = result.text.trim().toIntOrNull() ?: return@runBlocking draft
                val selected = possible.getOrNull(index - 1) ?: return@runBlocking draft
                val issue = draft.issue?.takeUnless { it.startsWith("请在「") }
                draft.copy(category = selected.id, issue = issue)
            } finally {
                Llama.releaseModel(model)
            }
        }
    }

    fun needsCategory(draft: VoiceDraft) = !draft.hasSeveralEntries && draft.kind != "transfer" && draft.category.isEmpty()
}

private fun File.outputStreamForDownload(append: Boolean) = java.io.FileOutputStream(this, append).buffered()
