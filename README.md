<p align="center"><strong>简体中文</strong>　·　<a href="README.en.md">English</a></p>

![Prism · Android 个人 AI 助手](docs/images/prism.svg)

<h1 align="center">Prism</h1>
<p align="center">用已有的 ChatGPT 或 Gemini 订阅，让手机读屏、整理文件、安排日程。</p>
<p align="center"><b>0.6.1</b>　·　Android 11+　·　ARM64　·　107 个工具　·　18 个内置技能</p>
<p align="center"><a href="#开始使用">开始使用</a>　·　<a href="#连接模型">连接模型</a>　·　<a href="docs/guide.md">使用指南</a>　·　<a href="docs/build.md">源码构建</a>　·　<a href="docs/architecture.md">工作原理</a></p>

## 试着交给 Prism 一件事

> 把这份会议记录整理成 Word，按日期列出待办、负责人和截止时间。没写负责人的标为「待确认」。保存副本，先给我看，别发送。

分享一份文档给 Prism，发出指令后，可以展开「折射光路」查看进度，在「调用工具」里核对操作。完成后，点文件卡片打开结果。下一句说「再按负责人分组」，就能在同一段对话里继续修改。

Prism 在 Android 手机上运行任务和工具，电脑关机后也能工作。模型推理由你选择的在线服务完成，手机需要联网。

<p align="center">
  <img width="31%" src="docs/images/quick.png" alt="快速设置里预览主题与对话字号">
  <img width="31%" src="docs/images/connect.png" alt="选择官方订阅或 API">
  <img width="31%" src="docs/images/task.png" alt="示例任务显示两次工具调用、待办和可打开的 Word 文件">
</p>
<p align="center"><sub>个性化　／　连接模型　／　交付文档　·　应用界面使用虚构示例数据渲染</sub></p>

## 开始使用

**当前提供源码构建。** [按构建指南生成调试 APK](docs/build.md)，安装到 Android 11 或更高版本的 ARM64 手机。跨应用读屏与操作需要 **Android 14+**。应用界面以中文为主。

1. **快速设置**　轻触点亮棱镜，向左滑动，选择主题和字号。每一步都可以跳过。以后从「全部设置 → 支持 → 快速设置」重新进入。
2. **连接模型**　在「连接模型」选择订阅或 API，按提示登录或配置接口，获取模型并选择默认项。跳过的项目可从左上角「控制中心 → 模型提供商」补上。
3. **选择权限**　只授予本次任务需要的权限。处理单个文件可以直接点回形针添加附件。跳过授权后，需要相应权限的工具仍不可用。
4. **验证交付**　试试下方指令，无需读取其他应用。打开回复里的文件卡片，核对文件名、金额和合计。

```text
把车票 84 元、午餐 152 元、门票 116 元做成出游账单.xlsx。
最后一行求和，告诉我 4 人平摊后每人该付多少。
```

应得 **352 元**，每人 **88 元**。普通成品默认保存在 `Download/Prism/`。

## 连接模型

| 入口 | 准备什么 | 连接方式 |
| --- | --- | --- |
| ChatGPT 官方订阅 | 具有 Codex 使用权限的账号 | 手机内置 Codex CLI，在浏览器完成授权 |
| Gemini 官方订阅 | 可使用 Antigravity CLI 的 Google 账号 | 按官方登录流程授权，获取账号可用的模型 |
| Claude API / DeepSeek API | 对应服务的 API Key | 直接连接提供商接口 |
| 自定义模型提供商 | 基础地址、协议和密钥 | OpenAI Chat Completions 或 Anthropic Messages 兼容接口 |

实际模型、额度与可用能力取决于账号和服务方。连接 API 时请先核对目标地址和计费方式。Prism 是独立项目。

- **新对话**　在「全部设置 → 模型与服务 → 默认模型设置」中选择。可配置三个快捷槽位。
- **已有对话**　点输入框下方的模型按钮。跨服务切换会先询问是否共享上下文。模型别名只改变显示，接口仍收到原始模型 ID。

[查看推理强度、订阅登录和自定义参数](docs/guide.md#模型与推理)

## 常用任务

| 任务 | 可以直接这样说 | 在哪里核对 |
| --- | --- | --- |
| 群聊摘要 | 只看当前群聊最近 5 条消息，整理成 TXT。不要发群消息。 | 对照可见原文和文件卡片 |
| 日历提醒 | 把这张通知里的讲座记到日历，提前 15 分钟提醒。信息不全先问我。 | 系统日历中的时间、地点和提醒 |
| 文档处理 | 从报告中取出第 4 页和第 2 页，按这个顺序另存为 PDF。 | 新文件的页数和顺序 |
| 自定义技能 | `$prism-skill-creator` 把刚才整理会议纪要的方法存为 meeting-notes，删掉本次人名。 | 「技能 → 自定义技能」中的规则 |
| 后台跟进 | 找齐材料后停在提交前，等我审阅。 | 任务岛、通知或任务记录里的等待状态 |

运行中可以补充要求或停止任务。需要解锁、授权或确认时，回到提示的应用处理，再从通知或对话继续。后台保活受 Android 与厂商电池策略影响。

## 数据与权限

> [!IMPORTANT]
> 任务用到的对话、屏幕文字、截图和附件内容可能会发送给所选模型服务。第一次尝试时建议使用示例材料。敏感页面请先退出，外发和提交操作请明确要求停下审阅。

- **目录范围**　「数据管理」里的全局授权文件夹供所有智能体和模型使用。专属文件夹只供指定智能体使用。
- **历史与记忆**　临时对话不进入历史列表，已交付文件仍保留。启用记忆后，明确要求时才保存或修改，删除前需要确认。
- **聊天导出**　「全部设置 → 数据管理 → 导出全部聊天数据」生成 ZIP，含已归档对话、JSON 和每段对话的 Markdown。请按私人文件保管。

[了解权限、临时对话和导出范围](docs/guide.md#数据与权限) · [排查登录、读屏与后台问题](docs/guide.md#常见问题)

## 开发与来源

| 资源 | 内容 |
| --- | --- |
| [构建与验证](docs/build.md) | 准备 ARM64 运行时、生成 APK、运行测试、配置更新源 |
| [工作原理](docs/architecture.md) | Android 宿主、模型会话、手机工具与交付核验 |
| [技能目录](app/src/main/assets/skills) · [工具注册表](app/src/main/java/dev/prism/agent/tools/ToolCatalog.kt) | 查看技能原文和工具定义 |

提交问题时请提供 Android 版本、复现步骤和预期结果。公开截图与日志前，请移除账号、授权链接、密钥和聊天原文。

第三方组件的来源及许可见 [ARM64 运行时](app/src/main/assets/runtime/SOURCES.md)、[AndCode](third_party/andcode/LICENSE)、[字体](app/src/main/assets/optical/fonts/SOURCES.txt)、[提供商图标](app/src/main/assets/optical/providers/SOURCE.txt) 与 [Markdown 渲染器](app/src/main/assets/optical/vendor/markdown-it-LICENSE.txt)。
