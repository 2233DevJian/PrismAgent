[← Prism](../README.md)　·　**简体中文**　·　[English](build.en.md)

# 构建与验证

生成一个可在 ARM64 手机上安装的调试 APK。首次构建要下载运行时和 Gradle 依赖，请预留磁盘空间和网络流量。

| 工具 | 要求 |
| --- | --- |
| Java | JDK 21，确认 `java -version` 和 Gradle 使用同一 JDK |
| Android SDK | Platform 36、Build Tools 36.0.0。设置 `ANDROID_HOME`，或在本机 `local.properties` 里指定 `sdk.dir` |
| Python | 3.9 或以上。下文的 `python` 可替换为 `python3` |
| Node.js 与 npm | 仅运行界面测试时需要，建议 Node.js 22 或 24 |

## 1. 准备运行时

```sh
git clone https://github.com/2233DevJian/PrismAgent.git
cd PrismAgent
python tools/runtime/prepare.py
```

[准备脚本](../tools/runtime/prepare.py)下载固定版本的上游文件并校验摘要，提取 ARM64 程序、基础文件和许可。默认缓存目录为用户主目录下的 `.cache/prism-android-runtime`，可用 `--cache` 改写。不要把下载包、登录状态、签名密钥或生成的 `.so` 提交到仓库。

## 2. 编译与安装

**Windows PowerShell**

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

**macOS / Linux**

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。使用下方命令检查 APK 中运行文件的大小和摘要、ELF 加载段，以及应用 DEX 是否与本次构建一致。

```sh
python tools/runtime/verify_apk.py app/build/outputs/apk/debug/app-debug.apk --project-dex app/build/intermediates/dex/debug/mergeProjectDexDebug
```

复制 APK 到手机安装。也可连接一台已授权的测试手机，使用 `adb install -r app/build/outputs/apk/debug/app-debug.apk`。覆盖安装要求签名相同。换机器后如遇签名冲突，先检查签名和备份数据，卸载会清除应用内数据。

## 3. 运行界面测试

```sh
npm ci --prefix tools/optical-tests
npm test --prefix tools/optical-tests
```

这组测试使用 jsdom。请另外在手机上核对浏览器登录、无障碍连接、系统目录授权和任务恢复。推荐用[首页示例](../README.md#开始使用)确认能生成文件并在其他应用打开。

## 更新清单

默认地址为 `https://prismagent.top/updates.json`。可在构建命令末尾追加 `-PprismUpdateManifestUrl=https://updates.example.org/prism/updates.json`，把示例域名替换为自己的 HTTPS 服务。清单应直接返回 HTTP 200，客户端不跟随重定向。

```json
{
  "stable": { "versionCode": 9, "versionName": "0.6.1" },
  "beta": null
}
```

`null` 表示对应渠道暂无版本。客户端比较 `versionCode`。开启自动检查后，应用回到前台会按渠道判断是否检查。上次成功后间隔 12 小时，失败后间隔 15 分钟。手动检查可以立即重试。示例展示清单格式，实际发布状态以服务响应为准。

[运行时来源与许可](../app/src/main/assets/runtime/SOURCES.md) · [更新检查实现](../app/src/main/java/dev/prism/agent/UpdateSettings.kt)
