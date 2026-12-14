---
name: prism-clock-schedule
description: 向系统时钟请求闹钟或倒计时，在时钟界面核验本地时间、启用状态和计时是否开始。
---

# 闹钟与倒计时

1. 用 `device_status()` 取得 `deviceTime`、`timeZone`。把“半小时后”“明早”等表达换为设备本地时刻，核对日期、跨午夜和上午/下午。日历约会、日期范围与提前通知可交给 prism-calendar。
2. `request_alarm(hour, minute, label)` 支持本地 24 小时制的时和分，标签可省略。需要特定日期、重复星期或时区规则时，请用户核对时钟应用的选项，切勿用一次性时分来保证重复计划。倒计时用 `request_timer(seconds, label)`，1–86400 秒。
3. `launch_requested` 表示时钟收到了请求。不同应用可能直接启用或只显示确认表单。用 `foreground_app()` 取得实际时钟包名，再用 `read_screen(packageName)` 检查目标标签、时间、开关或倒计时剩余时间。闹钟可用 `show_alarms()` 请求列表再核对；计时器需观察其计时页。需要系统确认或安全界面操作时用 `wait_for_user(mode="input", reason)`。
4. 回执超时、后台恢复或看到相同标签时，先看现有条目；未能核对就报告已请求、待确认。用户要求删除旧闹钟时列明时间、标签与重复规则，让用户确认目标。
