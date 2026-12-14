---
name: prism-notifications
description: 查看当前 Android 通知的来源、类别和进度，按用户确认的精确条目逐条清理。
---

# 核对并清理活动通知

用 `get_notification_access()` 检查 `granted` 与 `connected`。授权或解锁由用户操作；暂未连接时先等待，不模拟系统授权。仅在需要的来源上使用 `list_active_notifications(packageName, limit)`，两个参数均可省略，`limit` 为 1–60。结果提供 `total`、`truncated` 和 `notifications`；每行含来源包名、类别、`key`、`postTimeMillis`、`ongoing`、`canDismiss`，部分公开进度通知还有 `progressPercent`。工具不读取通知正文。

列明将移除的来源、类别与发布时间，确认用户要清除哪些条目。对 `canDismiss: true` 的选中行，将同一行完整 `key` 和整型毫秒时间传给 `dismiss_notification(key, postTimeMillis)`。`dismiss_requested` 只表示发出清除请求。重新按来源查询，检查原来的键和发布时间组合；若结果截断且无法覆盖该条，报告尚未证实。若同一个键出现新的发布时间，视为新通知，重新列出并确认。不要清理未选定条目、分组摘要或正在运行且不可移除的服务。
