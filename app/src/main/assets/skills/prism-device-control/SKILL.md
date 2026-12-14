---
name: prism-device-control
description: 查询设备状态和应用使用时长，调整音量、读写前台剪贴板，或用系统语音朗读文字。
---

# 手机状态与控制

查应用使用时长用 `get_screen_time(range="today")` 或 `range="week"`（最近七天）。指定时段可传 `begin`、`end`，结束时刻不计入。将 `totalForegroundMs` 和各应用的 `foregroundMs` 从毫秒换算成时长。结果按 Android 留存的前台事件估算，排除桌面和锁屏。排名列表可能只含前几项。

用户要求朗读时用 `text_to_speech(text, language)`，语言标签可省略。返回 `queued` 表示已入队。需要确认播放进度时用 `get_speech_status()`，用户要求停止时用 `stop_speech()`。结束任务后仍可播放。

按所问项目调用 `get_device_info()`、`get_power_status()`、`get_storage_status()` 或 `get_network_status()`。存储结果 `totalBytes`、`availableBytes` 对应 Prism 数据所在卷，换算 GiB 时除以 1024³；网络结果以 `hasDefaultNetwork`、`validated`、`captivePortal` 和 `metered` 描述，未返回的状态记为未知。

音量先用 `get_volume(stream)`，通道只取 `media`、`ring`、`notification`、`alarm`。根据 `min`、`max`、`level` 和用户意图换算档位，使用 `set_volume(stream, level)`，以回读的 `matched`、`level`、`muted` 汇报。设备音量固定、受勿扰策略限制或需改系统开关时，`open_settings_panel(panel)` 可打开相应设置；由用户调节，再用可用的状态工具回读。

用户要求复制文字时先确保 Prism 在前台且有焦点。`write_clipboard_text(text)` 会覆盖原剪贴板，回执含 `status: written` 与 `length`。需要核对时用 `read_clipboard_text()`，检查 `truncated`；读取只返回第一项文字，上限 16000 字符。来源标为敏感时停止读取；遇口令、验证码等请用户自行粘贴，不将内容转述、截图或转发。
