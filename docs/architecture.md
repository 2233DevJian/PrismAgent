[← Prism](../README.md)　·　**简体中文**　·　[English](architecture.en.md)

# 一次任务怎样在手机上完成

以「读取会议记录，生成 Word 待办，发送前停下」为例。手机负责接收材料、运行工具和交付文件，选定的模型服务负责理解内容、规划步骤和生成回复。

| 阶段 | 手机上的行为 | 源码入口 |
| --- | --- | --- |
| 1 · 接收 | 从输入框、分享菜单或通知取得指令。加载当前智能体的设置，建立或继续会话 | [MainActivity](../app/src/main/java/dev/prism/agent/MainActivity.kt) · [OpticalHome](../app/src/main/java/dev/prism/agent/OpticalHome.kt) |
| 2 · 选择服务 | 前台服务根据提供商启动 CLI 会话或发起 API 请求，为任务选择可用工具和技能 | [PrismService](../app/src/main/java/dev/prism/agent/PrismService.kt) · [SkillBook](../app/src/main/java/dev/prism/agent/skills/SkillBook.kt) |
| 3 · 操作 | 模型请求读取文件。Android 端检查参数和访问范围，返回读取结果，模型据此决定下一步 | [ToolCatalog](../app/src/main/java/dev/prism/agent/tools/ToolCatalog.kt) · [FileTools](../app/src/main/java/dev/prism/agent/tools/FileTools.kt) |
| 4 · 交付 | 写入新文件、回读核验，并在对话中提供文件卡片。需要审阅时，任务暂停等待答复 | [WordPdfTools](../app/src/main/java/dev/prism/agent/tools/WordPdfTools.kt) · [任务界面](../app/src/main/assets/optical/app.js) |

## 三种模型通路

- **ChatGPT**　[LinuxRuntime](../app/src/main/java/dev/prism/agent/runtime/LinuxRuntime.kt) 准备 ARM64 Linux 用户空间。[CodexSession](../app/src/main/java/dev/prism/agent/session/CodexSession.kt) 通过标准输入输出连接 Codex App Server。
- **Gemini**　[GoogleSubscription](../app/src/main/java/dev/prism/agent/session/GoogleSubscription.kt) 启动 Android 版 Antigravity CLI，通过 ACP 管理对话。CLI 使用独立的应用私有目录。
- **API**　[ProviderApi](../app/src/main/java/dev/prism/agent/session/ProviderApi.kt) 在 Android 进程内请求兼容接口并处理工具调用。自定义接口的 API Key 由 [ProviderSettings](../app/src/main/java/dev/prism/agent/session/ProviderSettings.kt) 使用 Android Keystore 中的密钥加密，绑定提供商、协议和基础地址。

CLI 通过[本机回环 MCP 服务](../app/src/main/java/dev/prism/agent/tools/LoopbackMcp.kt)访问手机工具。API 路径调用相同的 Android 工具实现。PRoot 与宿主共享 Android 内核和应用权限，不能把它当成额外的安全隔离层。

## 改动一项功能时

- **界面**　从 [WebView 资源](../app/src/main/assets/optical) 和 [界面回归测试](../tools/optical-tests) 开始。首次设置只记录步骤和已知提供商标识，见 [OnboardingProgress](../app/src/main/java/dev/prism/agent/OnboardingProgress.kt)。
- **工具**　检查工具定义、[分发逻辑](../app/src/main/java/dev/prism/agent/tools/PhoneToolsServer.kt)与 Android 权限边界。对有副作用的操作，分别覆盖拒绝授权、执行中断、重复请求和回读失败。
- **技能**　说明位于 [skills](../app/src/main/assets/skills)，安装与同步见 [SkillInstallation](../app/src/main/java/dev/prism/agent/skills/SkillInstallation.kt)。技能只能使用当前任务可用的工具。
- **用户数据**　[ContextTools](../app/src/main/java/dev/prism/agent/tools/ContextTools.kt) 约束记忆与历史查询，[ChatExport](../app/src/main/java/dev/prism/agent/ChatExport.kt) 明确导出字段。测试请使用虚构材料。

## 来源与致谢

Prism 保留了 [AndCode](https://github.com/yuga-hashimoto/and-code/tree/6ae7b5ba214d486ceab0db54e7606b24a5ec27e3) 的 JSON-RPC 客户端、登录跟踪器、对应测试及 [MIT 许可](../third_party/andcode/LICENSE)。[本仓库中的 AndCode 文件](../third_party/andcode) 保留原包名。跨应用操作和授权目录设计分别参考 [Buddy](https://github.com/ghorbelhamdi/buddy-android/tree/ee230f712807dba4f18916433cc5a046cb58097d) 与 [Operit](https://github.com/AAswordman/Operit/tree/7a39941bad80209973c535046a18195c5da9e647)。

[运行时来源](../app/src/main/assets/runtime/SOURCES.md)列出了 Codex、Antigravity CLI、PRoot、Alpine 和依赖组件。版本固定在[准备脚本](../tools/runtime/prepare.py)中，构建时提取运行文件。第三方组件保留各自的许可和使用条款。

[构建与验证](build.md) · [数据与权限](guide.md#数据与权限)
