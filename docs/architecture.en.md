[← Prism](../README.en.md)　·　[简体中文](architecture.md)　·　**English**

# How a task runs on the phone

Consider “Read these meeting notes, create a Word checklist and pause before sending.” The phone receives the material, runs tools and saves the result. The selected model service interprets the request, plans steps and generates replies.

| Stage | On the phone | Entry points |
| --- | --- | --- |
| 1 · Receive | Accept input from the composer, share sheet or notification. Load the active agent’s settings and start or resume a session | [MainActivity](../app/src/main/java/dev/prism/agent/MainActivity.kt) · [OpticalHome](../app/src/main/java/dev/prism/agent/OpticalHome.kt) |
| 2 · Route | The foreground service selects a CLI session or API request and prepares the available tools and skills | [PrismService](../app/src/main/java/dev/prism/agent/PrismService.kt) · [SkillBook](../app/src/main/java/dev/prism/agent/skills/SkillBook.kt) |
| 3 · Act | The model requests file contents. Android checks parameters and access, then returns the result so the model can choose its next step | [ToolCatalog](../app/src/main/java/dev/prism/agent/tools/ToolCatalog.kt) · [FileTools](../app/src/main/java/dev/prism/agent/tools/FileTools.kt) |
| 4 · Deliver | Save and verify a new file, present a file card and wait for a response at a review point | [WordPdfTools](../app/src/main/java/dev/prism/agent/tools/WordPdfTools.kt) · [Conversation UI](../app/src/main/assets/optical/app.js) |

## Model connections

- **ChatGPT.** [LinuxRuntime](../app/src/main/java/dev/prism/agent/runtime/LinuxRuntime.kt) prepares an ARM64 Linux userspace. [CodexSession](../app/src/main/java/dev/prism/agent/session/CodexSession.kt) talks to the Codex App Server over standard input and output.
- **Gemini.** [GoogleSubscription](../app/src/main/java/dev/prism/agent/session/GoogleSubscription.kt) starts the Android build of Antigravity CLI and uses ACP for conversations. The CLI has its own app-private home directory.
- **API providers.** [ProviderApi](../app/src/main/java/dev/prism/agent/session/ProviderApi.kt) handles compatible model requests and tool calls in the Android process. [ProviderSettings](../app/src/main/java/dev/prism/agent/session/ProviderSettings.kt) encrypts custom API keys with an Android Keystore key and binds them to the provider, protocol and base URL.

The CLIs reach phone tools through a [loopback MCP service](../app/src/main/java/dev/prism/agent/tools/LoopbackMcp.kt). Direct API sessions use the same Android tool implementations. PRoot shares the Android kernel and app permissions. It provides no additional security boundary.

## Where to make changes

- **Interface.** Start with the [WebView assets](../app/src/main/assets/optical) and [UI regression tests](../tools/optical-tests). [OnboardingProgress](../app/src/main/java/dev/prism/agent/OnboardingProgress.kt) persists the setup step and a known provider identifier.
- **Tools.** Review the tool definition, [dispatch logic](../app/src/main/java/dev/prism/agent/tools/PhoneToolsServer.kt) and Android permissions together. For operations with side effects, test rejected access, interruptions, repeated requests and failed verification.
- **Skills.** Instructions live in [skills](../app/src/main/assets/skills). [SkillInstallation](../app/src/main/java/dev/prism/agent/skills/SkillInstallation.kt) handles installation and synchronization. A skill can only use tools available to the task.
- **Data.** [ContextTools](../app/src/main/java/dev/prism/agent/tools/ContextTools.kt) controls memory and history queries. [ChatExport](../app/src/main/java/dev/prism/agent/ChatExport.kt) defines the export fields. Use fictional data in tests.

## Credits

Prism includes the JSON-RPC client, login tracker and corresponding tests from [AndCode](https://github.com/yuga-hashimoto/and-code/tree/6ae7b5ba214d486ceab0db54e7606b24a5ec27e3) under the [original MIT license](../third_party/andcode/LICENSE). The [vendored files](../third_party/andcode) retain their package names. [Buddy](https://github.com/ghorbelhamdi/buddy-android/tree/ee230f712807dba4f18916433cc5a046cb58097d) and [Operit](https://github.com/AAswordman/Operit/tree/7a39941bad80209973c535046a18195c5da9e647) informed the design of app interaction and folder access.

[Runtime sources](../app/src/main/assets/runtime/SOURCES.md) list Codex, Antigravity CLI, PRoot, Alpine and their dependencies. The [preparation script](../tools/runtime/prepare.py) pins versions and extracts the required files. Third-party components retain their own licenses and terms.

[Build and verify](build.en.md) · [Data and permissions](guide.en.md#data-and-permissions)
