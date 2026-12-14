<p align="center"><a href="README.md">简体中文</a>　·　<strong>English</strong></p>

![Prism · AI agent for Android](docs/images/prism.svg)

<h1 align="center">Prism</h1>
<p align="center">Use your ChatGPT or Gemini subscription to work across apps, edit files and schedule reminders on Android.</p>
<p align="center"><b>0.6.1</b>　·　Android 11+　·　ARM64　·　107 tools　·　18 built-in skills</p>
<p align="center"><a href="#quick-start">Quick start</a>　·　<a href="#connect-a-model">Models</a>　·　<a href="docs/guide.en.md">User guide</a>　·　<a href="docs/build.en.md">Build</a>　·　<a href="docs/architecture.en.md">Architecture</a></p>

## From a meeting note to a document

> Turn these notes into a Word checklist. Sort by date and include the owner and deadline for each item. Mark missing owners as unassigned. Save a copy and let me review it before sending anything.

Share a document with Prism and send the prompt. Expand **Task progress** to follow the work and **Tool calls** to see which tools ran. Tap the file card to open the result. Ask “Now group it by owner” to revise it in the same conversation.

Prism runs the task and its tools on your phone. Your computer can stay off. The selected provider runs model inference, so the phone needs an internet connection.

<p align="center">
  <img width="31%" src="docs/images/quick-en.png" alt="Theme and text size preview in quick setup">
  <img width="31%" src="docs/images/connect-en.png" alt="Subscription and API options">
  <img width="31%" src="docs/images/task-en.png" alt="Sample conversation with two tool calls, three action items and a Word document">
</p>
<p align="center"><sub>Appearance　／　Model connection　／　File delivery　·　English illustrations using sample data</sub></p>

## Quick start

**Build from source** using the [APK build guide](docs/build.en.md). Install the debug APK on an ARM64 phone running Android 11 or later. Reading and controlling other apps requires **Android 14+**.

> The current APK uses Chinese menus. The screenshots and menu names here are translated for this guide. Use the [English–Chinese menu reference](docs/guide.en.md#menu-reference) to find each control on your phone.

1. **Set up the app.** Tap the prism, swipe left and choose a theme and text size. Use **Skip** at any step. Reopen the wizard from **All Settings → Support → Quick Setup**.
2. **Connect a model.** Under **Connect a model**, sign in or configure an API, fetch the available models and choose a default. You can return through the top-left menu under **Control Center → Model Providers**.
3. **Grant only what the task needs.** For a single document, attach it using the paperclip. Skipping a permission leaves the corresponding tools unavailable.
4. **Check a result.** Try the prompt below. It requires no access to other apps. Open the resulting file card to verify the rows and total.

```text
Create trip.xlsx with three expenses in yuan. Train tickets cost 84,
lunch cost 152 and admission cost 116. Add a total row and tell me
how much each of four people owes if we split it equally.
```

Expect **¥352 in total** and **¥88 per person**. Files normally appear in `Download/Prism/`.

## Connect a model

| Option | What you need | How it connects |
| --- | --- | --- |
| ChatGPT subscription | An account with Codex access | The bundled Codex CLI opens the provider’s browser sign-in flow |
| Gemini subscription | A Google account with Antigravity CLI access | Sign in with Google and fetch the models available to your account |
| Claude API / DeepSeek API | An API key for that service | Direct provider API |
| Custom provider | Base URL, protocol and API key | OpenAI Chat Completions or Anthropic Messages compatible endpoint |

Access, quotas and available models depend on the provider and your account. Check the endpoint and billing terms before connecting an API. Prism is an independent project.

- **New chats** use the default selected under **All Settings → Models & Services → Default Model**. You can also assign three quick slots.
- **Existing chats** use the model button below the composer. Switching services prompts you before sharing context. A custom display name leaves the original model ID unchanged in requests.

[Reasoning levels, sign-in and per-model settings](docs/guide.en.md#models-and-reasoning)

## Tasks to try

| Task | Example request | What to check |
| --- | --- | --- |
| Chat summary | Summarize the last five visible messages in this group as a TXT file. Don’t post anything. | Compare the file with the messages on screen |
| Calendar | Add the talk in this notice to my calendar. Remind me 15 minutes early and ask if anything is missing. | Check the time, location and alert in Calendar |
| Documents | Save pages 4 and 2 of the report in that order as a new PDF. | Open the copy and check the page order |
| Reusable skills | `$prism-skill-creator` Save this workflow as meeting-notes. Leave out the names. | Inspect the saved rules under **Skills → Custom Skills** |
| Background work | Gather the files and pause for my review before submitting. | Check the task island, notification or conversation |

You can add instructions or stop a running task. If Prism asks you to unlock an app, grant access or review something, complete that step and resume from the notification or chat. Android and vendor battery policies can interrupt background work.

## Data and permissions

> [!IMPORTANT]
> Conversations, screen text, screenshots and attachment contents used for a task may reach the selected model provider. Try sample data first. Close sensitive screens and explicitly ask Prism to pause before sending or submitting anything.

- **Folders.** All agents and models can use global folders under **Data**. A folder granted to a specific agent stays scoped to that agent.
- **History and memory.** Temporary chats stay out of history. Delivered files remain on the phone. With memory enabled, Prism saves or changes entries on explicit request and asks before deleting them.
- **Export.** **All Settings → Data → Export All Chats** creates a ZIP with JSON and a Markdown file for each saved conversation, including archived chats. Treat the archive as private.

[Permissions, temporary chats and exports](docs/guide.en.md#data-and-permissions) · [Troubleshooting](docs/guide.en.md#troubleshooting)

## Development and credits

| Resource | Contents |
| --- | --- |
| [Build and verify](docs/build.en.md) | Prepare the ARM64 runtime, assemble the APK, run tests and configure updates |
| [Architecture](docs/architecture.en.md) | Android host, model sessions, tools and verification |
| [Skills](app/src/main/assets/skills) · [Tool registry](app/src/main/java/dev/prism/agent/tools/ToolCatalog.kt) | Browse the bundled instructions and tool definitions |

When reporting a problem, include the Android version, steps to reproduce and expected result. Remove account details, authorization links, keys and chat content from public screenshots and logs.

Third-party notices and sources are available for the [ARM64 runtime](app/src/main/assets/runtime/SOURCES.md), [AndCode](third_party/andcode/LICENSE), [fonts](app/src/main/assets/optical/fonts/SOURCES.txt), [provider icons](app/src/main/assets/optical/providers/SOURCE.txt) and [Markdown renderer](app/src/main/assets/optical/vendor/markdown-it-LICENSE.txt).
