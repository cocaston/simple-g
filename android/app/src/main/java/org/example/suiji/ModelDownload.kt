package org.example.suiji

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal fun ConnectivityManager.canDownloadModel(network: Network, unmetered: Boolean): Boolean {
    val capabilities = getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
        (!unmetered || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
}

internal fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal class ModelDownload(val file: File, private val address: String, private val size: Long, private val sha256: String) {
    private val partial = File(file.parentFile, "${file.name}.part")
    val installed get() = file.length() == size
    val downloadedBytes get() = if (installed) size else partial.length().takeIf { it <= size } ?: 0L
    val bytesComplete get() = downloadedBytes == size

    fun download(network: Network?, networkAllowed: () -> Boolean, onProgress: (Int) -> Unit = {}) {
        if (installed) return
        if (partial.length() > size) partial.delete()
        if (partial.length() < size) fetch(partial, network, networkAllowed, onProgress)
        if (partial.length() != size) throw IOException("下载未完成，可继续下载")
        onProgress(100)
        if (partial.sha256() != sha256) {
            partial.delete()
            throw IOException("模型校验失败，请重新下载")
        }
        Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun fetch(partial: File, network: Network?, networkAllowed: () -> Boolean, onProgress: (Int) -> Unit) {
        val offset = partial.length()
        val url = URI(address).toURL()
        if (!networkAllowed()) throw IOException("等待可用网络")
        val connection = (network?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        connection.useCaches = false
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
        try {
            val append = when (connection.responseCode) {
                200 -> false
                206 -> {
                    if (connection.getHeaderField("Content-Range") != "bytes $offset-${size - 1}/$size") {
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
                FileOutputStream(partial, append).buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (network != null) {
                            val now = SystemClock.elapsedRealtime()
                            if (now >= nextNetworkCheck) {
                                if (!networkAllowed()) throw IOException("等待可用网络")
                                nextNetworkCheck = now + 1000
                            }
                        }
                        val count = stream.read(buffer)
                        if (count < 0) break
                        written += count
                        if (written > size) throw IOException("模型文件大小不符")
                        output.write(buffer, 0, count)
                        val percent = (written * 100 / size).toInt().coerceAtMost(99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
        } finally { connection.disconnect() }
    }
}
