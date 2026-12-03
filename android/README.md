# 随记 Android

原生 Kotlin Android 应用。与网页、小程序共用随记的账户和 API。

- 账目页支持快速录入、修改、删除、按月查看、分页和筛选。
- 正式账号的账目、分类和待同步操作保存在本机 SQLite。首次登录需要联网，之后可以断网查看、统计、新增、修改和删除。统计使用本机账目，包含尚未同步的改动。
- 连接恢复后由 Android 后台任务自动上传本机修改并拉取云端变化。普通保存不等待同步。旧版待同步账目会在打开账本时迁入 SQLite。
- 同一记录在两端同时修改时，保留本机修改和云端版本，到菜单的「同步」里核对。其他互不相关的修改会继续同步。云端已删除的记录，可把未同步的本机改动另存为新账目。
- 分类可在本机新增、重命名和删除。已有账目的分类在删除时可迁移到同类分类。
- 「帐单」按天排列，默认展开当天，点日期可以展开或折叠明细。底栏波形按钮用于切换语音模式。按住录音，松开后，帐单显示识别中的条目。内置中文 Zipformer 模型离线转写，由本机规则提取金额、日期和事项，备注只保留简短事项。能确定一笔账时会直接入账，识别失败或信息不足时会移除识别中的条目。已同步的账目可以在账本里修改。
- 在 ARM64 安卓设备上，首次进入语音记账或打开「离线记账模型」后，应用会在可用的非计费网络上自动下载约 429 MB 的 Qwen2.5-0.5B-Instruct 模型。已下载的部分可续传，安装后可根据识别文字离线推荐分类。
- 登录凭证和正式账号的 SQLite 账目内容使用由 Android Keystore 保护的密钥加密。账本按服务器和账号分开存放。测试账目仅存在于内存，退出或结束应用进程后清除。

## 构建

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 Gradle Wrapper。在 Android Studio 中打开 `android` 目录，或在该目录中执行以下命令。

Linux / macOS

```sh
cp server.properties.example server.local.properties
# 编辑 server.local.properties，填写 suijiApiBase
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Windows PowerShell

```powershell
Copy-Item server.properties.example server.local.properties
# 编辑 server.local.properties，填写 suijiApiBase
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

`suijiApiBase` 使用 HTTPS，可包含部署路径。`suijiLedgerModelUrl` 是应用内 Qwen 的下载地址，`suijiSpeechModelUrl` 是构建时 Zipformer 模型的下载地址。`server.local.properties` 已被 Git 忽略。CI 可用 `SUIJI_API_BASE`、`SUIJI_LEDGER_MODEL_URL`、`SUIJI_SPEECH_MODEL_URL`，或使用对应的 `-P` 参数。优先级依次为 `-P` 参数、环境变量、本地文件、模板。修改配置后重新构建 APK。

`suijiApplicationId` 也可用 `SUIJI_ANDROID_APPLICATION_ID` 或 `-PsuijiApplicationId` 设置。要覆盖已有安装并保留本地账目，请使用相同的应用 ID 和签名。构建 APK 时只填入该 APK 用户需要访问的服务器地址。

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。最低要求为 Android 8（API 26）。

调试 APK 可用于安装体验。发布版本需要使用自有签名密钥，再生成发行 APK 或 AAB。

首次构建会下载约 21 MB 的 Zipformer 模型压缩包和约 50 MB 的 sherpa-onnx Android AAR，并校验 SHA-256。已有文件时可用 `-PsuijiSpeechModel=压缩包路径` 和 `-PsuijiSpeechRuntime=AAR 路径` 构建。语音引擎和模型随安装包提供。

## 第三方组件

- sherpa-onnx 和普通话 Zipformer 模型使用 Apache 2.0 许可证。 [许可证](app/src/main/assets/licenses/sherpa-onnx-apache-2.0.txt) · [模型说明](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-ctc/zipformer-ctc-models.html)
- 随 sherpa-onnx 打包的 ONNX Runtime 使用 MIT 许可证。 [许可证](app/src/main/assets/licenses/onnx-runtime-mit.txt) · [第三方声明](app/src/main/assets/licenses/onnx-runtime-third-party.txt)
- 应用随附 [llama-android](app/src/main/assets/licenses/llama-android-mit.txt) 和 [llama.cpp](app/src/main/assets/licenses/llama-cpp-mit.txt) 的 MIT 许可证。
- Qwen2.5-0.5B-Instruct-GGUF 由应用按需下载，使用 Apache 2.0 许可证。 [Qwen 模型说明](https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF)
