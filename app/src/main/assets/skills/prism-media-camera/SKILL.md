---
name: prism-media-camera
description: 保存目标应用截图、识别遮挡，打开相机或图库，校验和转换当前任务中的图片。
---

# 截图、相机与图片交付

1. 先用 `foreground_app()` 和 `read_screen(packageName)` 核对用户指定的应用、页面和内容。只想观察时用 `capture_screen(packageName)`；用户要求留存时用 `save_current_screenshot(name, packageName)`，传明确的目标包名和 JPEG 文件名。返回 `verified` 与 `file`（含 `fileId`、`width`、`height`、`path`）。截图保存在相册 Pictures/Prism。
2. 检查 `maskedAreas`，每项为图内 0–1000 的左、上、右、下边界。用 `preview_image(fileId)` 看已保存的成品，确认标题和交付所需证据清楚可见。目标被浮窗遮挡时，请用户移开再取图并说明最终使用哪张；遇应用锁、验证、口令或受保护界面用 `wait_for_user(mode="input", reason)`。
3. `open_camera()` 打开系统相机供用户拍摄和保存。`open_media_library(library)` 支持 `photos` 或 `music`，由用户选择媒体。`launch_requested` 不代表已拍摄、选取或导入。要继续处理照片，请用户分享或导入 Prism 后用 `list_task_files()` 核对当前任务新出现的 `fileId`。
4. 用 `inspect_image(fileId)` 读取尺寸、格式和 EXIF 方向；必要时 `preview_image(fileId)` 观察。`convert_image(fileId, name, format, maxEdge, quality, rotation)` 可另存 jpg、png、webp；后三项按需提供，`rotation` 取 0、90、180、270。校验返回副本的尺寸与方向后再交付。明确确认对外分享的图片与接收方时，使用 `share_task_file(fileId)` 打开系统面板，最后选择与发送交由用户完成。
