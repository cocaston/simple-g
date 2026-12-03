package org.example.suiji

import android.content.Context
import android.net.Network
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

internal class NativeEngine(
    files: File, address: String, val size: Long, private val sha256: String, val libraries: List<String>,
) {
    private val directory = File(files, "native-engines/arm64-v8a/$sha256")
    private val archive = ModelDownload(File(directory, "engine.zip"), address, size, sha256)
    private var loaded = false

    val installed get() = archive.installed
    val downloadedBytes get() = archive.downloadedBytes
    val bytesComplete get() = archive.bytesComplete

    @Synchronized
    fun download(network: Network?, allowed: () -> Boolean, onProgress: (Int) -> Unit = {}) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建离线引擎目录")
        archive.download(network, allowed, onProgress)
    }

    @Synchronized
    fun load() {
        if (loaded) return
        if (!archive.installed) throw IOException("离线引擎尚未就绪")
        if (archive.file.sha256() != sha256) {
            archive.file.delete()
            throw IOException("离线引擎校验失败，请重新下载")
        }
        ZipFile(archive.file).use { zip ->
            val manifest = requireNotNull(zip.getEntry("SHA256SUMS"))
            val hashes = zip.getInputStream(manifest).bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.associate { line -> line.substringAfter("  ") to line.substringBefore("  ") }
            }
            check(hashes.keys == libraries.mapTo(mutableSetOf()) { System.mapLibraryName(it) }) { "离线引擎清单不匹配" }
            val files = libraries.map { library ->
                val name = System.mapLibraryName(library)
                val expected = hashes.getValue(name)
                val zipped = requireNotNull(zip.getEntry(name))
                val file = File(directory, name)
                if (!file.isFile || file.length() != zipped.size || file.sha256() != expected) {
                    val temporary = File.createTempFile("native-", ".so", directory)
                    try {
                        FileOutputStream(temporary).use { output ->
                            if (!temporary.setReadOnly()) throw IOException("无法保护离线引擎文件")
                            zip.getInputStream(zipped).use { it.copyTo(output) }
                            output.fd.sync()
                        }
                        check(temporary.sha256() == expected) { "离线引擎文件校验失败" }
                        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        temporary.delete()
                    }
                } else if (!file.setReadOnly()) throw IOException("无法保护离线引擎文件")
                file
            }
            files.forEach { System.load(it.absolutePath) }
        }
        loaded = true
    }
}

internal object NativeEngines {
    private var speech: NativeEngine? = null
    private var ledger: NativeEngine? = null
    private val speechLibraries = listOf("onnxruntime", "sherpa-onnx-jni")
    private val ledgerLibraries = listOf("c++_shared", "ggml-base", "ggml-cpu", "ggml", "llama", "llama_jni")

    @Synchronized
    fun speech(context: Context): NativeEngine? {
        if (speech == null && BuildConfig.SPEECH_ENGINE_URL.isNotEmpty()) speech = NativeEngine(context.noBackupFilesDir,
            BuildConfig.SPEECH_ENGINE_URL, BuildConfig.SPEECH_ENGINE_SIZE, BuildConfig.SPEECH_ENGINE_SHA256, speechLibraries)
        return speech
    }

    @Synchronized
    fun ledger(context: Context): NativeEngine? {
        if (ledger == null && BuildConfig.LEDGER_ENGINE_URL.isNotEmpty()) ledger = NativeEngine(context.noBackupFilesDir,
            BuildConfig.LEDGER_ENGINE_URL, BuildConfig.LEDGER_ENGINE_SIZE, BuildConfig.LEDGER_ENGINE_SHA256, ledgerLibraries)
        return ledger
    }

    @JvmStatic
    fun loadLibrary(name: String) {
        val engine = synchronized(this) {
            when (name) {
                in speechLibraries -> speech
                in ledgerLibraries -> ledger
                else -> null
            }
        }
        if (engine == null) System.loadLibrary(name) else engine.load()
    }
}
