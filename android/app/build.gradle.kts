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
    .takeUnless { it.toString() == "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip" }
    ?: URI(connectionDefaults.getProperty("suijiSpeechModelUrl"))
val configuredAppId = setting("suijiApplicationId", "SUIJI_ANDROID_APPLICATION_ID")

fun verifiedArtifact(url: URI, supplied: File?, temporary: File, sha256: String): File {
    val artifact = supplied ?: temporary.also { target ->
        val source = url.toURL().openConnection()
        source.connectTimeout = 15_000
        source.readTimeout = 30_000
        source.getInputStream().buffered().use { input ->
            target.outputStream().buffered().use { output -> input.copyTo(output) }
        }
    }
    val hash = MessageDigest.getInstance("SHA-256")
    artifact.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size == -1) break
            hash.update(buffer, 0, size)
        }
    }
    check(hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == sha256) {
        "离线语音组件校验失败，请检查 ${artifact.name}"
    }
    return artifact
}

val speechModelName = "sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01"
val speechModelSha256 = "b3b309f7ce4a737195fcc6963ea19b0653a7d3401580af5ae0d3e284cbb71f0b"
val suppliedSpeechModel = providers.gradleProperty("suijiSpeechModel").map { file(it) }
val speechAssets = layout.buildDirectory.dir("generated/offlineSpeech/zipformerAssets")
val prepareSpeechModel = tasks.register("prepareSpeechModel") {
    inputs.property("sha256", speechModelSha256)
    inputs.property("downloadUrl", speechModelUri.toASCIIString())
    inputs.files(suppliedSpeechModel.map { listOf(it) }.orElse(emptyList()))
    outputs.dir(speechAssets)
    doLast {
        val archive = verifiedArtifact(speechModelUri, suppliedSpeechModel.orNull,
            temporaryDir.resolve("$speechModelName.tar.bz2"), speechModelSha256)
        sync {
            from(tarTree(resources.bzip2(archive))) {
                include("$speechModelName/model.int8.onnx", "$speechModelName/tokens.txt")
                includeEmptyDirs = false
                eachFile { path = "speech-zipformer/$name" }
            }
            into(speechAssets.get().asFile)
        }
    }
}

val speechRuntimeName = "sherpa-onnx-2.0.3.aar"
val speechRuntimeUri = URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/$speechRuntimeName")
val speechRuntimeSha256 = "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50"
val suppliedSpeechRuntime = providers.gradleProperty("suijiSpeechRuntime").map { file(it) }
val speechRuntime = layout.buildDirectory.file("generated/offlineSpeech/$speechRuntimeName")
val prepareSpeechRuntime = tasks.register("prepareSpeechRuntime") {
    inputs.property("sha256", speechRuntimeSha256)
    inputs.property("downloadUrl", speechRuntimeUri.toASCIIString())
    inputs.files(suppliedSpeechRuntime.map { listOf(it) }.orElse(emptyList()))
    outputs.file(speechRuntime)
    doLast {
        val aar = verifiedArtifact(speechRuntimeUri, suppliedSpeechRuntime.orNull,
            temporaryDir.resolve(speechRuntimeName), speechRuntimeSha256)
        aar.copyTo(speechRuntime.get().asFile, overwrite = true)
    }
}

android {
    namespace = "org.example.suiji"
    compileSdk = 36

    defaultConfig {
        applicationId = configuredAppId
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.7.0"
        buildConfigField("String", "SERVER_URL", "\""+apiUri.toASCIIString().trimEnd('/')+"\"")
        buildConfigField("String", "LEDGER_MODEL_URL", "\""+ledgerModelUri.toASCIIString()+"\"")
    }
    sourceSets.getByName("main").assets.srcDir(speechAssets)
    androidResources.noCompress += "onnx"
    packaging.jniLibs.excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild").configure { dependsOn(prepareSpeechModel) }

dependencies {
    implementation(files(speechRuntime).builtBy(prepareSpeechRuntime))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("dev.ffmpegkit-maintained:llama-android:0.1.1") {
        exclude(group = "androidx.core")
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin { jvmToolchain(17) }
