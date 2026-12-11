# 随记 Android

原生 Kotlin Android 应用。与网页、小程序共用随记的账户和 API。

- 账目页支持快速录入、修改、删除、按月查看、分页和筛选。
- 正式账号的账目、分类和待同步操作保存在本机 SQLite。首次登录需要联网，之后可以断网查看、统计、新增、修改和删除。统计使用本机账目，包含尚未同步的改动。
- 连接恢复后由 Android 后台任务自动上传本机修改并拉取云端变化。普通保存不等待同步。旧版待同步账目会在打开账本时迁入 SQLite。
- 同一记录在两端同时修改时，保留本机修改和云端版本，到菜单的「同步」里核对。其他互不相关的修改会继续同步。云端已删除的记录，可把未同步的本机改动另存为新账目。
- 首页右上角的标签图标进入分类管理。分类可在本机新增、重命名和删除，已使用的分类可迁移到同类分类。
- 从左上角菜单点用户名进入「个人资料」，可查看和复制服务端分配的唯一数字用户 ID、修改密码或退出登录。资料用户名可重复，在支持资料接口的服务端上可修改并跨设备同步，原登录名继续用于登录。改密完成后所有设备都需要重新登录，待同步账目保留在本机。
- 左上角菜单底部打开「设置」页。点太阳或月亮图标可切换主题，还可选择字体、调整字号和管理离线模型。返回会重新打开侧栏。
- 「帐单」按天排列，默认展开当天，点日期可以展开或折叠明细。底栏波形按钮用于切换语音模式。按住录音，松开后，帐单显示识别中的条目。中文 Zipformer 模型在本机离线转写，由本机规则提取金额、日期和事项，备注只保留简短事项。能确定一笔账时会直接入账，识别失败或信息不足时会移除识别中的条目。已同步的账目可以在账本里修改。
- 「设置 → 在线语音识别」默认关闭，开关按当前设备上的账号保存。开启后，联网时松手会将本次录音经随记服务器发送给 DeepSeek 转写。关闭开关、取消录音或确认退出登录会阻止等待中的录音上传。断网、在线识别失败或返回空文本时使用已下载的 Zipformer。线上转写产生的文字继续走现有记账流程。 [DeepSeek 开放平台隐私政策](https://cdn.deepseek.com/policies/zh-CN/deepseek-open-platform-privacy-policy.html) · [随记部署文档](../docs/deployment-and-backup.txt)
- 首次打开应用或网络恢复时，随记在非计费网络上检查并自动下载约 26.4 MB 的 Zipformer 语音模型及词表。计费网络下使用语音而模型尚未就绪时，随记会显示预计流量，由用户确认是否下载。下载支持续传，覆盖安装会复用同一版本的模型。
- 「设置 → 离线模型」显示 Qwen2.5-0.5B-Instruct Q4_0 和 Zipformer Small CTC 中文 INT8 的状态。在 ARM64 设备上，首次进入语音记账或打开「离线模型」后，应用会在可用的非计费网络上自动下载约 429 MB 的 Qwen 模型。未下载完的部分可续传，安装后可根据识别文字离线推荐分类。
- 登录凭证和正式账号的 SQLite 账目内容使用由 Android Keystore 保护的密钥加密。账本按服务器和账号分开存放。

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

`suijiApiBase` 使用 HTTPS，可包含部署路径。`suijiLedgerModelUrl` 是应用内 Qwen 的下载地址，`suijiSpeechOnnxUrl` 和 `suijiSpeechTokensUrl` 分别指向固定版本的 Zipformer 模型和词表。可改成提供相同文件的 HTTPS 镜像，下载时应用会校验大小和 SHA-256。`server.local.properties` 已被 Git 忽略。CI 可用 `SUIJI_API_BASE`、`SUIJI_LEDGER_MODEL_URL`、`SUIJI_SPEECH_ONNX_URL`、`SUIJI_SPEECH_TOKENS_URL`，或使用对应的 `-P` 参数。优先级依次为 `-P` 参数、环境变量、本地文件、模板。修改配置后重新构建 APK。

开源模板默认从 Hugging Face 下载 Zipformer。正式分发时可把同一版本的两个原文件放在自有 HTTPS 站点，将这两个地址写入本地配置或 CI。镜像应支持 HTTP Range，便于断点续传。

`suijiApplicationId` 也可用 `SUIJI_ANDROID_APPLICATION_ID` 或 `-PsuijiApplicationId` 设置。要覆盖已有安装并保留本地账目，请使用相同的应用 ID 和签名。构建 APK 时只填入该 APK 用户需要访问的服务器地址。

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。调试和发布 APK 均面向 `arm64-v8a` 设备，最低要求为 Android 8（API 26）。

调试 APK 可用于安装体验。发布版本需要使用自有签名密钥，再生成发行 APK 或 AAB。

默认构建不含瑞龙行楷。字体文件应保存在仓库外。自用构建可以通过 `-PsuijiRuiLongFont=/路径/瑞龙行楷.ttf` 加载本机字体。对外分发含字体的 APK 前，需确认字体授权覆盖应用内嵌和分发。

自用 APK 可通过随记的「设置 → 关于随记 → 检查更新」分发。将更新清单的 RSA 公钥放入本地配置 `suijiUpdatePublicKey`，也可以用 `SUIJI_UPDATE_PUBLIC_KEY` 或 `-PsuijiUpdatePublicKey` 提供。未配置公钥时，App 隐藏更新入口。版本号可用 `-PsuijiVersionCode` 和 `-PsuijiVersionName` 设置。具体打包和按用户 ID 发布步骤见 [部署文档](../docs/deployment-and-backup.txt)。

首次构建会下载约 50 MB 的 sherpa-onnx Android AAR，并校验 SHA-256。已有文件时可用 `-PsuijiSpeechRuntime=AAR 路径` 构建。

可用 `python3 tools/package-engines.py 已含引擎的APK 输出目录` 生成两个 ARM64 引擎 ZIP。把它们放在支持 HTTPS 和 HTTP Range 的版本目录中，再将对应的 `suijiSpeechEngineUrl`、`suijiLedgerEngineUrl` 及其 `Size`、`Sha256` 写入本地构建配置。配置过的引擎首次使用时跟随离线模型的下载策略获取，后续可复用同一个版本的引擎文件。每组配置的地址留空时，该引擎随 APK 提供。

## 第三方组件

- sherpa-onnx 和普通话 Zipformer 模型使用 Apache 2.0 许可证。 [许可证](app/src/main/assets/licenses/sherpa-onnx-apache-2.0.txt) · [模型说明](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-ctc/zipformer-ctc-models.html)
- 随 sherpa-onnx 打包的 ONNX Runtime 使用 MIT 许可证。 [许可证](app/src/main/assets/licenses/onnx-runtime-mit.txt) · [第三方声明](app/src/main/assets/licenses/onnx-runtime-third-party.txt)
- 应用随附 [llama-android](app/src/main/assets/licenses/llama-android-mit.txt) 和 [llama.cpp](app/src/main/assets/licenses/llama-cpp-mit.txt) 的 MIT 许可证。
- Qwen2.5-0.5B-Instruct-GGUF 由应用按需下载，使用 Apache 2.0 许可证。 [Qwen 模型说明](https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF)
