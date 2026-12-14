[← Prism](../README.en.md)　·　[简体中文](guide.md)　·　**English**

# User guide

Open the top-left menu and select **Control Center**. From there you can reach **Model Providers**, **Plugins**, **Skills** and **All Settings**. Settings paths below start at **All Settings**.

## Menu reference

The APK currently displays Chinese labels. This illustration translates the six main settings entries in their original positions.

<img src="images/settings-en.png" width="300" alt="All Settings showing Updates, Models & Services, Appearance, Permissions, Data and Support">

<details>
<summary>Find a control by its English or Chinese name</summary>

| English in this guide | Label in the app |
| --- | --- |
| Control Center / All Settings | 控制中心 / 全部设置 |
| Updates / Support / Quick Setup | 更新设置 / 支持 / 快速设置 |
| Prepare Runtime | 准备运行环境 |
| Appearance / Theme / Chat Text Size | 个性化 / 主题 / 对话字号 |
| Next / Skip / Finish Setup | 下一步 / 跳过 / 完成设置 |
| Connect a model / Subscriptions / API providers | 连接模型 / 官方订阅 / API 接口 |
| Models & Services / Model Providers | 模型与服务 / 模型提供商 |
| Custom Provider / Configure Connection | 自定义模型提供商 / 配置连接 |
| Save and Fetch Models / Fetch Models | 保存并获取模型 / 获取模型 |
| Default Model / Model Settings | 默认模型设置 / 模型设置 |
| Custom Agent / Memory / Reference Chat History | 自定义智能体 / 记忆 / 参考历史对话 |
| Permissions / Screen Control / Connected | 权限管理 / 无障碍屏幕操作 / 已连接 |
| System Permissions / Task Notifications | 系统权限设置 / 后台任务通知 |
| Background / Persistent Notification | 后台运行 / 通知栏驻留 |
| Behavior / Show Task Island Over Other Apps | 操作 / 跨应用显示任务岛 |
| Battery & Background Restrictions | 电池与后台限制 |
| Task progress / Tool calls / Delivered | 折射光路 / 调用工具 / 已交付 |
| Done, Continue / I’ve Finished | 已处理，继续 / 我已办妥 |
| Plugins / Skills / Custom Skills | 插件 / 技能 / 自定义技能 |
| Data / Manage Tasks / Export All Chats | 数据管理 / 管理任务记录 / 导出全部聊天数据 |
| Add Folder / Save to Prism | 添加文件夹 / 保存到 Prism |

</details>

## Models and reasoning

| Goal | Where to go | What happens |
| --- | --- | --- |
| Sign in with a subscription | Models & Services → Model Providers | Pick ChatGPT or Gemini, sign in with the provider and return to fetch models |
| Use an API | Models & Services → Model Providers | Pick Claude, DeepSeek or a custom provider, save the connection and fetch models |
| Edit a name or sampling parameters | Custom Provider → Model Settings | Select a model ID to configure its display name, temperature and Top P |
| Set the default for new chats | Models & Services → Default Model | Choose the default and keep up to three models in quick slots |
| Switch an existing chat | Model button below the composer | Select the model for the next turn from the quick slots or full list |

Use an HTTPS base URL and put the key in the separate key field. HTTP is available for services on the phone at `localhost` or `127.0.0.1`. Display names appear in chat and agent settings. Requests still use the original ID. If you approve a switch between services, the next request and relevant conversation context go to the new provider.

### Reasoning levels

- **ChatGPT.** The initial selection is GPT 6.2 Sol with Medium reasoning. Max and Ultra request `max` and `ultra` from Codex. Availability depends on the model and account.
- **Gemini.** Prism groups reasoning variants under one display name and resolves the chosen level to an ID returned by your account. For a base model it passes the level through the CLI’s `--effort` option. Ultra uses xHigh and encourages delegation to subagents.
- **Custom OpenAI-compatible APIs.** Enable reasoning controls per supported model. Ultra requests `reasoning_effort=xhigh` and encourages delegation. With controls off, the provider chooses its default.

Actual subagent support depends on the selected service and runtime.

## Complete a task

**Attach a file.** Use the paperclip or choose **Save to Prism** in another app’s share sheet. Files imported before starting go to the next task. Files shared during a task join that task. Ask for a separate copy if you need to preserve the original.

**Read another app.** On Android 14 or later, go to **Permissions → Screen Control**, enable the accessibility service in Android settings, then return to Prism and check for **Connected**. Prism can read visible controls, tap, scroll, enter text and inspect a screenshot when a window allows capture. Handle app locks and protected screens yourself.

**Work in the background.** Enable **Permissions → Background → Persistent Notification**. Choose what happens after sending a task under **Appearance → Behavior**. Enable **Show Task Island Over Other Apps** and grant overlay access. Moving bars indicate work in progress. A yellow pause symbol means the task needs you. System picture-in-picture is available through the task window when the island is off.

**Resume or stop.** Check the task card or notification for the requested action. Choose **Done, Continue** after handling it. At a review point you can give feedback. If you finished the work yourself, select **I’ve Finished**. Stopping a task leaves files and calendar events already created in place.

| Result | Where to verify it |
| --- | --- |
| Generated files | Open the file card or browse `Download/Prism/` |
| Imported attachments | Open the attachments subfolder under `Download/Prism/`, named `附件` |
| Screenshots requested as deliverables | Look in the gallery under `Pictures/Prism/` |
| Calendar events | Check the time and alert in Calendar. Confirm notification delivery separately |

## Choose a skill

Prism uses the task description and attachment types to select skills. To specify one, start your request with its identifier, for example `$prism-word Append the table and save a copy.`

| Use case | Built-in skills | What to expect |
| --- | --- | --- |
| Word and PDF | `prism-word`, `prism-pdf` | Replace Word text or append tables. PDF text extraction requires Android 15+. Preview scanned pages visually. Reordered and merged PDFs are image-based |
| Spreadsheets and slides | `prism-sheets`, `prism-slides` | Spreadsheet apps recalculate formulas. Edit slide text boxes and save a copy |
| Files and data | `prism-files`, `prism-data-workflow` | Locate results, work with images and CSVs, prepare ZIP archives |
| Calendars and clocks | `prism-calendar`, `prism-clock-schedule` | Search events, edit or delete one-off events Prism created, or use the system editor |
| Apps and chat | `prism-phone`, `prism-app-automation`, `prism-messaging-social` | Specify the conversation, scope and whether to pause before sending |
| Communication | `prism-comms`, `prism-notifications` | Disambiguate contacts, prepare drafts and check notifications |
| Device, travel, web and media | `prism-device-control`, `prism-travel-location`, `prism-web-research`, `prism-media-camera` | Use the corresponding Android apps when needed |
| Create a skill | `prism-skill-creator` | Keep reusable steps and omit one-time personal details |

### Save a workflow

Create or import UTF-8 Markdown under **Skills**. Use at most 64 KiB. Names are 2–49 lowercase letters, digits or hyphens, starting with a letter or digit. The `prism-` prefix is reserved.

```markdown
---
name: meeting-notes
description: Extract decisions and action items from meeting notes.
---

List confirmed decisions first, then sort action items by due date.
Flag missing owners and deadlines for review.
Save a Word copy and wait for review. Do not send it.
```

Enable the skill and enter `$meeting-notes Organize these notes`. You can also ask `$prism-skill-creator` to create or update a skill. Read imported instructions first, especially any that involve sending data, deleting files or switching providers.

## Data and permissions

- **Grant access per task.** Calendar, system settings, accessibility, notifications and folders serve separate purposes. Contacts, location while in use, notification access, app usage and overlay access are optional. Posting Prism notifications and reading other apps’ notifications are separate permissions.
- **Limit folder access.** Folders added under **Data** are global. Folders added under **Models & Services → Custom Agent** stay with that agent across model changes. Attach individual files when possible.
- **Control reuse.** Under **Custom Agent → Memory**, manage saved entries, global sharing and history references. History search covers other unarchived chats of the same agent. Your personal memory library stays separate when you switch to a shared library.
- **Manage history.** Use **Data → Manage Tasks** to search, archive and restore conversations. Long-press an archived entry to restore it or confirm deletion. Delivered files remain in place.
- **Temporary chats.** These stay out of history and cannot use memory or history tools. Recovery data and delivered files may remain on the device. The model provider still processes requests.
- **Export.** **Data → Export All Chats** writes a ZIP to a location you select. It contains `chats.json` and a Markdown file per conversation under `chats/`, including archived chats. Back up attachment files separately. Messages, prompts and file names can contain personal information.

## Troubleshooting

| Symptom | First checks |
| --- | --- |
| Startup or login fails | Try **Support → Prepare Runtime**, check ARM64 support and connectivity, then return from the browser to fetch models |
| Accessibility is enabled but waiting | Toggle the Prism service off and on in Android settings. Check for app locks and resume on the intended screen |
| The task stops after switching apps | Check the task notification, conversation and **Permissions → Battery & Background Restrictions**. Force-stop, process cleanup and restarts can interrupt work |
| A result appears to be missing | Open the original conversation’s file card and verify the file name, path and folder access |
| A custom model only offers automatic reasoning | Check its reasoning toggle, API protocol and provider capabilities |

[Home](../README.en.md) · [Build and verify](build.en.md) · [Architecture](architecture.en.md)
