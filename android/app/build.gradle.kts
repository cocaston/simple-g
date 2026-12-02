import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val connectionDefaults = Properties().apply {
    rootProject.file("server.properties.example").reader(Charsets.UTF_8).use { load(it) }
}
val localConnections = Properties(connectionDefaults).apply {
    val file = rootProject.file("server.local.properties")
    if (file.isFile) file.reader(Charsets.UTF_8).use { load(it) }
}

fun setting(property: String, variable: String): String = providers.gradleProperty(property)
    .orElse(providers.environmentVariable(variable)).orElse(localConnections.getProperty(property)).get().trim()

fun connectionUrl(property: String, variable: String, allowQuery: Boolean = false): URI {
    val address = setting(property, variable)
    require(address.isNotEmpty()) {
        "请在 server.local.properties 中设置 $property，或通过 $variable / -P$property 提供。"
    }
    val uri = runCatching { URI(address) }.getOrNull()
    require(uri != null && uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
        uri.userInfo == null && uri.rawFragment == null && (allowQuery || uri.rawQuery == null)) {
        "$property 须为有效的 HTTPS 地址"
    }
    return uri
}

val apiUri = connectionUrl("suijiApiBase", "SUIJI_API_BASE")
val ledgerModelUri = connectionUrl("suijiLedgerModelUrl", "SUIJI_LEDGER_MODEL_URL", allowQuery = true)
val speechModelUri = connectionUrl("suijiSpeechModelUrl", "SUIJI_SPEECH_MODEL_URL", allowQuery = true)
val configuredAppId = setting("suijiApplicationId", "SUIJI_ANDROID_APPLICATION_ID")

val speechModelName = "vosk-model-small-cn-0.22.zip"
val speechModelSha256 = "3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba"
val suppliedSpeechModel = providers.gradleProperty("suijiSpeechModel").map { file(it) }
val speechAssets = layout.buildDirectory.dir("generated/offlineSpeech/assets")
val prepareSpeechModel = tasks.register("prepareSpeechModel") {
    inputs.property("modelName", speechModelName)
    inputs.property("sha256", speechModelSha256)
    inputs.property("downloadUrl", speechModelUri.toASCIIString())
    inputs.files(suppliedSpeechModel.map { listOf(it) }.orElse(emptyList()))
    outputs.dir(speechAssets)
    doLast {
        val temporary = temporaryDir.resolve(speechModelName)
        val archive = suppliedSpeechModel.orNull ?: temporary.also { target ->
            val source = speechModelUri.toURL().openConnection()
            source.connectTimeout = 15_000
            source.readTimeout = 30_000
            source.getInputStream().buffered().use { input ->
                target.outputStream().buffered().use { output -> input.copyTo(output) }
            }
        }
        val hash = MessageDigest.getInstance("SHA-256")
        archive.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size == -1) break
                hash.update(buffer, 0, size)
            }
        }
        check(hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == speechModelSha256) {
            "离线语音模型校验失败，请检查 $speechModelName"
        }
        archive.copyTo(speechAssets.get().asFile.resolve(speechModelName), overwrite = true)
    }
}

android {
    namespace = "org.example.suiji"
    compileSdk = 36

    defaultConfig {
        applicationId = configuredAppId
        minSdk = 26
        targetSdk = 35
        versionCode = 9
        versionName = "1.6.0"
        buildConfigField("String", "SERVER_URL", "\""+apiUri.toASCIIString().trimEnd('/')+"\"")
        buildConfigField("String", "LEDGER_MODEL_URL", "\""+ledgerModelUri.toASCIIString()+"\"")
    }
    sourceSets.getByName("main").assets.srcDir(speechAssets)
    androidResources.noCompress += "zip"
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild").configure { dependsOn(prepareSpeechModel) }

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("dev.ffmpegkit-maintained:llama-android:0.1.1") {
        exclude(group = "androidx.core")
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin { jvmToolchain(17) }
