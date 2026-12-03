import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.FramesComputationMode
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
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
val speechOnnxUri = connectionUrl("suijiSpeechOnnxUrl", "SUIJI_SPEECH_ONNX_URL", allowQuery = true)
val speechTokensUri = connectionUrl("suijiSpeechTokensUrl", "SUIJI_SPEECH_TOKENS_URL", allowQuery = true)
val configuredAppId = setting("suijiApplicationId", "SUIJI_ANDROID_APPLICATION_ID")
val updatePublicKey = setting("suijiUpdatePublicKey", "SUIJI_UPDATE_PUBLIC_KEY")
require(updatePublicKey.isEmpty() || (updatePublicKey.length <= 4096 &&
    runCatching { Base64.getEncoder().encodeToString(Base64.getDecoder().decode(updatePublicKey)) == updatePublicKey }.getOrDefault(false))) {
    "suijiUpdatePublicKey 须为标准 Base64 文本"
}

data class EngineDownload(val url: String, val size: Long, val sha256: String)

fun engineDownload(prefix: String, environment: String): EngineDownload {
    if (setting(prefix + "Url", environment + "_URL").isEmpty()) return EngineDownload("", 0L, "")
    val size = setting(prefix + "Size", environment + "_SIZE").toLongOrNull()
    val sha256 = setting(prefix + "Sha256", environment + "_SHA256")
    require(size != null && size in 1L..(64L * 1024 * 1024) && sha256.matches(Regex("[a-f0-9]{64}"))) {
        "$prefix 须配置引擎包大小及 SHA-256"
    }
    return EngineDownload(connectionUrl(prefix + "Url", environment + "_URL").toASCIIString(), size, sha256)
}

val speechEngine = engineDownload("suijiSpeechEngine", "SUIJI_SPEECH_ENGINE")
val ledgerEngine = engineDownload("suijiLedgerEngine", "SUIJI_LEDGER_ENGINE")

abstract class EngineLoadCalls : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData) =
        classData.className.startsWith("com.k2fsa.sherpa.onnx.") || classData.className == "dev.ffmpegkit.llama.LlamaJNI"

    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?,
                exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                        val libraryLoad = opcode == Opcodes.INVOKESTATIC && owner == "java/lang/System" && name == "loadLibrary"
                        super.visitMethodInsn(opcode, if (libraryLoad) "org/example/suiji/NativeEngines" else owner,
                            name, descriptor, isInterface)
                    }
                }
        }
}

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

val speechRuntimeName = "sherpa-onnx-2.0.3.aar"
val speechRuntimeUri = URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/$speechRuntimeName")
val speechRuntimeSha256 = "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50"
val suppliedSpeechRuntime = providers.gradleProperty("suijiSpeechRuntime").map { file(it) }

abstract class PrepareRuiLongFont : DefaultTask() {
    @get:InputFile
    abstract val font: RegularFileProperty

    @get:OutputDirectory
    abstract val assetsDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        font.get().asFile.copyTo(assetsDirectory.file("fonts/ruilongxingkai.ttf").get().asFile, overwrite = true)
    }
}

val suppliedRuiLongFont = providers.gradleProperty("suijiRuiLongFont").map { file(it) }.orNull
val prepareRuiLongFont = suppliedRuiLongFont?.let { source ->
    require(source.isFile && source.length() > 0) { "suijiRuiLongFont 须指向瑞龙行楷字体文件" }
    tasks.register<PrepareRuiLongFont>("prepareRuiLongFont") {
        font.set(source)
        assetsDirectory.set(layout.buildDirectory.dir("generated/ruilongFont/assets"))
    }
}

androidComponents {
    onVariants { variant ->
        prepareRuiLongFont?.let { task ->
            variant.sources.assets?.addGeneratedSourceDirectory(task, PrepareRuiLongFont::assetsDirectory)
        }
        if (speechEngine.url.isNotEmpty() || ledgerEngine.url.isNotEmpty()) {
            variant.instrumentation.transformClassesWith(EngineLoadCalls::class.java, InstrumentationScope.ALL) {}
            variant.instrumentation.setAsmFramesComputationMode(FramesComputationMode.COPY_FRAMES)
        }
    }
}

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
        ndk { abiFilters.add("arm64-v8a") }
        versionCode = providers.gradleProperty("suijiVersionCode").orElse("18").get().toInt().also { require(it in 1..2_100_000_000) }
        versionName = providers.gradleProperty("suijiVersionName").orElse("1.9.6").get()
        buildConfigField("String", "SERVER_URL", "\""+apiUri.toASCIIString().trimEnd('/')+"\"")
        buildConfigField("String", "LEDGER_MODEL_URL", "\""+ledgerModelUri.toASCIIString()+"\"")
        buildConfigField("String", "SPEECH_ONNX_URL", "\""+speechOnnxUri.toASCIIString()+"\"")
        buildConfigField("String", "SPEECH_TOKENS_URL", "\""+speechTokensUri.toASCIIString()+"\"")
        buildConfigField("String", "UPDATE_PUBLIC_KEY", "\"$updatePublicKey\"")
        for ((name, engine) in listOf("SPEECH" to speechEngine, "LEDGER" to ledgerEngine)) {
            buildConfigField("String", "${name}_ENGINE_URL", "\"${engine.url}\"")
            buildConfigField("long", "${name}_ENGINE_SIZE", "${engine.size}L")
            buildConfigField("String", "${name}_ENGINE_SHA256", "\"${engine.sha256}\"")
        }
    }
    packaging.jniLibs.excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
    if (speechEngine.url.isNotEmpty()) packaging.jniLibs.excludes += setOf("**/libonnxruntime.so", "**/libsherpa-onnx-jni.so")
    if (ledgerEngine.url.isNotEmpty()) packaging.jniLibs.excludes += setOf("**/libc++_shared.so", "**/libggml*.so", "**/libllama*.so")
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(files(speechRuntime).builtBy(prepareSpeechRuntime))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("dev.ffmpegkit-maintained:llama-android:0.1.1") {
        exclude(group = "androidx.core")
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin { jvmToolchain(17) }
