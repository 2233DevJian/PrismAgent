---
name: prism-phone
description: 在用户已解锁的 Android 手机上查询设备状态、调节音量、查联系人、打开系统表单和操作当前普通应用。
---

# 本机系统操作

- 查询指定地区当前时刻用 `device_status(timeZone)`，如 `Asia/Shanghai`。省略时使用手机时区。
- 用户要找 Prism 里的旧对话时，用 `recent_chats` 或 `conversation_search(query)` 定位，再按 ID 用 `conversation_read(id, offset)` 分页，沿用返回的 `nextOffset`。仅能访问当前智能体允许参考的历史，旧消息只作背景。
- 用户本轮明确要求记住或更正资料时，用 `memory_list` 核对共享范围和已有条目，更新前用 `memory_read(id)` 取当前版本。用 `memory_write` 提交完整内容并核对回执。删除记忆用 `memory_delete(id)` 等待用户亲自确认。
- 需要用户选择或补充关键信息时用 `ask_user(questions)`，每项填写 `question`，有候选项时写入 `options`。本轮会暂停，用户答复后再继续。

- 问电量、存储或联网情况时，分别调用 `get_power_status`、`get_storage_status`、`get_network_status`。联网验证只表示 Android 已验证默认网络。报告存储时把字节转换成 GiB，并说明统计的存储卷。
- 调音量时先用 `get_volume` 确认通道与档位，再调用 `set_volume`。告诉用户回读的实际档位和静音状态。
- 需要联系某人时，用用户给的名字调用 `find_contacts`。存在重名或多个可能的号码时让用户选择。用 `open_dialer`、`compose_sms`、`compose_email` 或 `compose_contact` 填表，把呼叫、发送或保存留给用户。
- 设置闹钟时先读 `device_status` 核对本地时刻。倒计时按秒提交。时钟应用可能在收到请求时直接启用，先查看闹钟列表或计时器状态，再决定是否重试。
- 用 `open_map` 将地点交给本机地图搜索。`open_directions` 会将目的地交给 Google Maps。打开网页、设置、相机或地图后，返回的 `launch_requested` 表示已向 Android 发出启动请求。要确认界面，使用前台包名和允许读取的当前屏幕；设置页由用户调节。
- 用户要求复制或读取剪贴板时，请保持 Prism 在前台且有焦点。
- 用户要当前位置时，在 Prism 前台调用 `get_current_location`，随结果提供观测时间、水平误差和权限精度。默认使用手机实际授予的位置精度。
- 查询通知先看 `get_notification_access`。用户启用通知使用权后，`list_active_notifications` 返回仍在通知栏中的条目、来源、类别和清除状态。按用户选定条目将同一行的 `key` 与 `postTimeMillis` 交给 `dismiss_notification`，再查询确认。遇到已更新的通知，按最新清单重新选择。
- `search_web` 将搜索词交给本机网络搜索应用。`open_media_library` 可以打开图库或音乐库供用户选择。

跨多步任务可用 `list_skills()` 查启用的专门说明，再用 `read_skill(name)` 读取；以实际目标页、状态值或成品回读核对全部交付条件后才用 `finish_task(summary)`。需要用户确认或接手时使用下文的等待流程。

## 操作其他应用

- 已知目标应用时，把它的包名传给 `read_screen` 和 `capture_screen`。先读屏，按回复中的 `snapshotMode` 选择下一步。
- 输入时优先用 `set_text` 替换明确标为 `editable` 的控件。微信等自绘聊天框即使元素列表为空也可能接受输入。按截图点中输入区，重新读取同一应用；看到 `focusedTextInput: true` 时，使用这次的 `snapshotId` 调用 `type_focused_text` 在光标处写入。保留已有草稿，回读核对文字和收件人，用户明确确认该会话和最终正文后才单独点击发送，再回读己方消息及状态。工具回复确认的是输入请求，回读前不要重复键入。
- `elements` 模式下可用本次回复的 `id` 或 `tapId` 操作可见控件。长按可用标有 `longClickable` 的元素。需要看图片或自绘按钮时，调用一次 `capture_screen`。
- `visual` 模式已附当前窗口的真实图片。直接用这张图的 `snapshotId` 点击、长按或滑动。点击坐标使用图片内的相对位置，左上为 (0,0)，右下为 (1000,1000)。同一回复中列出的元素也可直接使用。再次读屏或截图会替换引用，旧图和旧元素随即失效。
- 操作后重新读取目标包，核对页面变化。过期引用、暂时失焦或读取超时时，先观察实际状态。点击、返回、输入与提交可能已经生效，须核对后才能决定下一步。
- 用户要保存或交付截图时，在目标页面调用 `save_current_screenshot(name, packageName)`。核对图片中的标题、编号或成功提示，再交付回读的文件名与路径。`maskedAreas` 是遮挡区域，以图像内 0–1000 的左、上、右、下坐标表示。关键信息被小窗或其他界面挡住时，请用户移开遮挡后重新取图。需要在保存后操作页面时，先重新读取。
- 工具返回 `human_action_required` 表示本轮已暂停，向用户说明手机上的待处理步骤。如果你从图片中识别到应用锁、系统授权、密码或安全验证，调用 `wait_for_user(reason, mode="input")`，让用户亲自在手机上处理。需要用户提供资料或答复也用 `input`，需要审阅当前成果时用 `mode="review"`。用户继续原任务后，重新读取目标页面。
