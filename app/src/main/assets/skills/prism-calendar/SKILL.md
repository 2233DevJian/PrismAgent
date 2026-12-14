---
name: prism-calendar
description: 在 Android 系统日历查找日程，创建、改期、重命名或取消 Prism 提醒，并将其他可写日程交给日历应用编辑。
---

# 日历与提醒

先用 `device_status` 确定设备时间和时区，再把“明天下午”等表达转换为日期和带 UTC 偏移的时间。`search_calendar_events` 支持标题片段和本地日期范围，`to` 是不含在结果内的结束日。用户给出的标题有多个匹配时，用日历名称、日期和时间区分。

新建通知用 `create_calendar_reminder` 提供标题、起止时间、IANA 时区与提前分钟数，同一任务有多个日程时分别使用稳定的 `operationKey`。重复提交同一操作时沿用原参数。`read_calendar_reminder` 可核对 Prism 日程的时间和各条提醒。

若选定结果的 `canUpdate` 为真，用 `update_calendar_reminder` 提供 `eventId`、`expectedTitle` 和需要修改的字段。只传 `start` 会保留原时长，只传 `timeZone` 会保留原来的绝对时刻。例如将选中的“课程汇报”改到次日上午并提前 10 分钟通知：

```json
{"eventId":42,"expectedTitle":"课程汇报","start":"2026-12-02T09:00:00+08:00","minutesBefore":10}
```

取消设备提醒并保留日程用 `"minutesBefore":null`。有多条设备通知时按读取到的原提前量提供 `currentMinutesBefore`。修改标题用 `newTitle`。重试保留原请求及原 `expectedTitle`。以回读的起止时间和提醒为准告知用户。

对于其他应用创建、重复或需在日历中处理的事件，如果搜索结果的 `canOpenEditor` 为真，用 `open_calendar_event_editor(eventId, expectedTitle)` 传入已选定 ID 和完整标题。该工具请求打开编辑页，用户在日历里选择范围并保存。之后重新搜索核对。用户明确要删除整条 Prism 单次日程时，向用户确认选定的日期和完整标题后用 `delete_calendar_event(eventId, title)`，并核对 `verifiedAbsent`。
