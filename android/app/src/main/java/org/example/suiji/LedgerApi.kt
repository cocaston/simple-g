package org.example.suiji

import android.os.Build
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

internal class ApiFailure(val status: Int, val code: String, message: String, val details: JSONObject? = null) : Exception(message)
internal class LoginRequired(message: String) : Exception(message)
private const val LOCAL_SESSION_FILE = "session.bin"
private val localSessionLock = Any()
internal fun readLocalSession(vault: Vault): JSONObject? = synchronized(localSessionLock) { vault.read(LOCAL_SESSION_FILE) }

/** Called on the repository's single background executor. */
internal class LedgerApi(private val vault: Vault, server: String = BuildConfig.SERVER_URL) {
    private val base = server.trimEnd('/') + "/api/v1"
    @get:Synchronized var session: Session? = null
        private set

    @Synchronized fun restore(): Session? {
        session?.let { return it }
        session = readLocalSession(vault)?.let(Session::read)
        return session
    }

    @Synchronized fun login(name: String, password: String): Session {
        val result = raw("POST", "/auth/login", json(
            "username" to name.trim(), "password" to password, "mode" to "token",
            "device" to ("Android " + Build.MODEL).take(100),
        ))
        return Session.read(result).also(::save)
    }

    private fun save(updated: Session) {
        synchronized(localSessionLock) { vault.write(LOCAL_SESSION_FILE, updated.body()) }
        session = updated
    }

    private fun clear() {
        session = null
        synchronized(localSessionLock) { vault.delete(LOCAL_SESSION_FILE) }
    }

    @Synchronized fun logout(): Boolean {
        var revoked = true
        try {
            if (session != null) call("POST", "/auth/logout", JSONObject())
        } catch (_: LoginRequired) {
            // No active server session remains.
        } catch (_: Exception) {
            revoked = false
        } finally {
            clear()
        }
        return revoked
    }

    @Synchronized fun changePassword(current: String, replacement: String) {
        try {
            call("POST", "/auth/password", json("currentPassword" to current, "newPassword" to replacement))
        } catch (error: ApiFailure) {
            if (error.code != "CREDENTIALS_CHANGED") throw error
            clear()
            throw LoginRequired("密码已有更新，请重新登录")
        } catch (error: LoginRequired) {
            clear()
            throw error
        }
        clear()
    }

    @Synchronized fun profile(): Session = cacheProfile(call("GET", "/auth/me"))

    @Synchronized fun changeDisplayName(name: String): Session =
        cacheProfile(call("POST", "/auth/profile", json("displayName" to name)))

    private fun cacheProfile(data: JSONObject): Session {
        val current = session ?: throw LoginRequired("请先登录")
        if (data.getString("userId") != current.userId) throw LoginRequired("会话账号已变化，请重新登录")
        val updated = current.copy(displayName = Session.readDisplayName(data),
            accountNumber = Session.readAccountNumber(data) ?: current.accountNumber)
        return if (updated == current) current else updated.also(::save)
    }

    private fun refresh(previous: Session): Session {
        val updated = try {
            Session.read(raw("POST", "/auth/refresh",
                json("mode" to "token", "refreshToken" to previous.refresh), expected = previous.userId))
        } catch (error: ApiFailure) {
            if (error.status !in listOf(401, 403)) throw error
            clear()
            throw LoginRequired("登录已失效，请重新登录")
        } catch (error: LoginRequired) {
            clear()
            throw error
        }
        if (updated.userId != previous.userId) {
            clear()
            throw LoginRequired("会话账号已变化，请重新登录")
        }
        return updated.copy(accountNumber = updated.accountNumber ?: previous.accountNumber).also(::save)
    }

    @Synchronized fun call(
        method: String, path: String, body: JSONObject? = null, key: String? = null,
        parameters: Map<String, String> = emptyMap(), expectedUser: String? = null,
    ): JSONObject {
        val query = parameters.filterValues { it.isNotBlank() }.entries.joinToString("&") { (name, value) ->
            "${encode(name)}=${encode(value)}"
        }
        val route = if (query.isEmpty()) path else "$path?$query"
        return authenticated(expectedUser) { raw(method, route, body, it, key) }
    }

    @Synchronized fun openUpdate(version: Int, user: String): HttpsURLConnection = authenticated(user) { current ->
        val connection = open("/app-updates/android/$version/apk", "GET", current, null, user)
        try {
            val status = connection.responseCode
            if (status != 200) throw ApiFailure(status, "UPDATE_DOWNLOAD_FAILED", "此版本暂不可下载")
            if (connection.getHeaderField("X-Suiji-User") != user) throw LoginRequired("会话账号已变化，请重新登录")
            connection
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        }
    }

    @Synchronized fun transcribeVoice(wav: ByteArray, user: String, mayUpload: () -> Boolean): String? {
        if (!mayUpload()) return null
        val previous = session ?: throw LoginRequired("请先登录")
        if (previous.userId != user) throw LoginRequired("会话账号已变化，请重新登录")
        // Refresh before sending the recording so failed authentication never replays an upload.
        val current = if (previous.expiresAt <= System.currentTimeMillis() + 15_000) refresh(previous) else previous
        if (!mayUpload()) return null
        return raw("POST", "/speech/transcribe", current = current, audio = wav).getString("text")
    }

    private fun <T> authenticated(expectedUser: String?, request: (Session) -> T): T {
        val previous = session ?: throw LoginRequired("请先登录")
        if (expectedUser != null && previous.userId != expectedUser) throw LoginRequired("会话账号已变化，请重新登录")
        try {
            return request(previous)
        } catch (error: ApiFailure) {
            if (error.status != 401) throw error
        }
        val latest = refresh(previous)
        try {
            return request(latest)
        } catch (error: ApiFailure) {
            if (error.status != 401) throw error
            clear()
            throw LoginRequired("登录已失效，请重新登录")
        }
    }

    private fun open(path: String, method: String, current: Session?, key: String?, expected: String?): HttpsURLConnection {
        val connection = URL(base + path).openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        connection.useCaches = false
        connection.requestMethod = method
        if (current != null) connection.setRequestProperty("Authorization", "Bearer ${current.access}")
        if (expected != null) connection.setRequestProperty("X-Suiji-User", expected)
        if (key != null) connection.setRequestProperty("Idempotency-Key", key)
        return connection
    }

    private fun raw(
        method: String, path: String, body: JSONObject? = null,
        current: Session? = null, key: String? = null, expected: String? = current?.userId,
        audio: ByteArray? = null,
    ): JSONObject {
        val connection = open(path, method, current, key, expected)
        try {
            connection.setRequestProperty("Accept", "application/json")
            val bytes = audio ?: body?.toString()?.toByteArray(Charsets.UTF_8)
            if (bytes != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", if (audio == null) "application/json; charset=utf-8" else "audio/wav")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            if (code in 300..399) throw IOException("服务地址发生跳转，连接已终止")
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val content = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val data = runCatching { JSONObject(content) }.getOrNull()
            if (code !in 200..299) {
                val failure = data?.optJSONObject("error")
                throw ApiFailure(code, failure?.optString("code").orEmpty(),
                    failure?.optString("message")?.takeIf(String::isNotBlank) ?: "服务器返回 HTTP $code", failure?.optJSONObject("details"))
            }
            val responseOwner = connection.getHeaderField("X-Suiji-User")
            if (expected != null && responseOwner != null && responseOwner != expected) {
                throw LoginRequired("会话账号已变化，请重新登录")
            }
            return data ?: throw IOException("服务器响应格式不正确")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
