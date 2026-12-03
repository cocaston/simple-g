package org.example.suiji

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

internal class AppUpdate private constructor(
    val versionCode: Int, val versionName: String, val minSdk: Int, val size: Long, val notes: String,
    private val sha256: String,
) {
    companion object {
        fun read(envelope: JSONObject, publicKey: String): AppUpdate {
            val manifest = SignedUpdateManifest.verify(envelope, publicKey)
            require(manifest.getString("packageName") == BuildConfig.APPLICATION_ID) { "安装包与随记的应用 ID 不一致" }
            val version = manifest.getInt("versionCode")
            val minSdk = manifest.getInt("minSdk")
            val size = manifest.getLong("size")
            val hash = manifest.getString("sha256")
            require(version > BuildConfig.VERSION_CODE && version <= 2_100_000_000 && minSdk in 26..Build.VERSION.SDK_INT) {
                "此版本与当前安装不兼容"
            }
            require(size in 1..(512L * 1024 * 1024) && Regex("[a-f0-9]{64}").matches(hash)) { "更新清单内容无效" }
            return AppUpdate(version, manifest.getString("versionName"), minSdk, size, manifest.getString("notes"), hash)
        }
    }

    fun stage(context: Context, connect: () -> HttpsURLConnection): Int {
        val apk = File.createTempFile("suiji-update-", ".apk", context.cacheDir)
        try {
            download(apk, connect)
            validateApk(context, apk)
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(size)
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
            val id = installer.createSession(params)
            try {
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk", 0, size).use { output ->
                        apk.inputStream().use { it.copyTo(output) }
                        session.fsync(output)
                    }
                }
            } catch (error: Exception) {
                runCatching { installer.abandonSession(id) }
                throw error
            }
            return id
        } finally { apk.delete() }
    }

    private fun download(apk: File, connect: () -> HttpsURLConnection) {
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = connect()
        try {
            require(connection.getHeaderField("Content-Length")?.toLongOrNull() == size) { "下载大小与更新清单不一致" }
            connection.inputStream.use { input ->
                apk.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        require(received <= size) { "下载大小与更新清单不一致" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    require(received == size) { "更新下载未完成，请重试" }
                }
            }
            require(digest.digest().joinToString("") { "%02x".format(it) } == sha256) { "APK 完整性校验失败" }
        } finally { connection.disconnect() }
    }

    @Suppress("DEPRECATION")
    private fun validateApk(context: Context, apk: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.path, flags)) { "无法读取安装包" }
        val code = if (Build.VERSION.SDK_INT >= 28) candidate.longVersionCode else candidate.versionCode.toLong()
        require(candidate.packageName == context.packageName && code == versionCode.toLong() &&
            candidate.versionName == versionName && candidate.applicationInfo?.minSdkVersion == minSdk) { "APK 信息与更新清单不一致" }
        val installed = pm.getPackageInfo(context.packageName, flags)
        fun signers(info: PackageInfo): List<String> {
            val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
            return signatures.orEmpty().map { it.toCharsString() }.sorted()
        }
        val actual = signers(candidate)
        require(actual.isNotEmpty() && actual == signers(installed)) { "安装包的签名与当前随记不一致" }
    }
}

internal object SignedUpdateManifest {
    fun verify(envelope: JSONObject, publicKey: String): JSONObject {
        val payload = verifiedBytes(envelope.getString("manifest"), envelope.getString("signature"), publicKey)
        return JSONObject(payload.toString(Charsets.UTF_8))
    }

    fun verifiedBytes(manifest: String, signature: String, publicKey: String): ByteArray {
        require(manifest.length <= 24_000 && signature.length <= 4096) { "更新清单超过大小限制" }
        val decoder = Base64.getDecoder()
        val payload = decoder.decode(manifest)
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(decoder.decode(publicKey)))
        require(Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update(payload)
            verify(decoder.decode(signature))
        }) { "更新清单签名无效" }
        return payload
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    companion object {
        private const val ACTION = "org.example.suiji.APP_UPDATE_RESULT"

        internal fun commit(context: Context, id: Int) {
            val result = PendingIntent.getBroadcast(context, id, Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            try { context.packageManager.packageInstaller.openSession(id).use { it.commit(result.intentSender) } }
            catch (error: Exception) { result.cancel(); throw error }
        }
    }

    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirmation != null && runCatching {
                    context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess) return
            if (id >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(id) }
        }
        if (id >= 0) PendingIntent.getBroadcast(context, id, Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_MUTABLE)?.cancel()
        if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
            Toast.makeText(context, "未能安装更新，请检查应用安装权限后重试", Toast.LENGTH_LONG).show()
        }
    }
}
