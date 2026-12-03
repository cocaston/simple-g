package org.example.suiji

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class Vault(context: Context) {
    private val directory = context.noBackupFilesDir
    private val alias = "suiji-app-storage-v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private val encryptionKey by lazy(::key)
    private val serverId = hash(BuildConfig.SERVER_URL).take(24)
    fun storageFile(name: String) = File(directory, "$serverId-$name")
    private fun file(name: String) = AtomicFile(storageFile(name))

    fun read(name: String): JSONObject? {
        val data = try { file(name).readFully() } catch (_: FileNotFoundException) { return null }
        return unseal(name, data)
    }

    fun unseal(name: String, data: ByteArray, key: SecretKey = encryptionKey): JSONObject {
        require(data.size > 29 && data[0].toInt() == 1) { "本地数据格式不正确" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data.copyOfRange(1, 13)))
        cipher.updateAAD("$serverId-$name".toByteArray(Charsets.UTF_8))
        return JSONObject(cipher.doFinal(data, 13, data.size - 13).toString(Charsets.UTF_8))
    }

    fun seal(name: String, value: JSONObject, key: SecretKey = encryptionKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == 12)
        cipher.updateAAD("$serverId-$name".toByteArray(Charsets.UTF_8))
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
    }

    fun write(name: String, value: JSONObject) {
        val encrypted = seal(name, value)
        val target = file(name)
        val output = target.startWrite()
        try {
            output.write(encrypted)
            target.finishWrite(output)
        } catch (error: Exception) {
            target.failWrite(output)
            throw error
        }
    }

    fun delete(name: String) = file(name).delete()

    fun dataKey(name: String): SecretKey {
        val stored = read(name)?.getString("key")
        val bytes = if (stored != null) Base64.getDecoder().decode(stored) else {
            ByteArray(32).also { requested ->
                SecureRandom().nextBytes(requested)
                write(name, json("key" to Base64.getEncoder().encodeToString(requested)))
            }
        }
        return SecretKeySpec(bytes, "AES")
    }

    fun accountFile(type: String, user: String) = "$type-${hash(user)}.bin"

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
}
