---
name: prism-app-automation
description: 在已解锁的普通应用内逐步打开页面、读屏、点击、滚动和填表，每一步用最新画面验证。
---

# 多步操作应用

1. 先明确目标应用、页面和完成条件。用 `list_apps(query)` 取得准确的 `packageName`，用 `open_app(packageName)` 启动。`foreground: true` 或 `wait_for_app(packageName, timeoutSeconds)` 的 `matched: true` 只确认包名。下一步用 `read_screen(packageName)` 核对页面标题、控件和目标记录。
2. `snapshotMode: elements` 时，选择本次 `elements` 里的 `id` 或 `tapId` 传给 `tap_element(elementId)`；需长按时确认 `longClickable` 后用 `long_press_element(elementId)`。可滚动节点使用 `scroll(elementId, direction)`，按 `scrollForward` 或 `scrollBackward` 选择 `forward` 或 `backward`。
3. `snapshotMode: visual` 已含图片，自绘控件若需补图才用 `capture_screen(packageName)`。按当前图的 `snapshotId` 用 `tap_point(snapshotId, x, y)`，两个坐标均为图内 0–1000。没有滚动节点时用 `swipe_screen(snapshotId, direction)`，方向指手指移动方向。需要长按自绘控件时，用 `long_press_point(snapshotId, x, y)` 并回读菜单，避开 `maskedAreas`。
4. 用户要求填表时先读原值。`set_text(elementId, text)` 会替换可编辑控件全部内容。自绘输入框先点中并重新读屏，确认 `focusedTextInput: true` 再用 `type_focused_text(snapshotId, text)`。回读后才可继续。需返回上一页时用 `navigate_back(snapshotId)`。回桌面用 `navigate_home()`，需要用户在最近任务中选应用可用 `navigate_recents()`。这两个系统操作返回 `requestAccepted`，清空旧快照，回读 `foreground_app()` 再判断去向。
5. 每次改变页面、返回、输入或从后台恢复后重新读目标包。匹配标题、输入内容或成功提示后再进行下一步。遇超时或旧引用，先检查动作是否生效。登录、应用锁、密码、验证码、授权、付款页面交给用户，通过 `wait_for_user(mode="input", reason)` 说明具体步骤。收到 `human_action_required` 即已暂停。发送、呼出、删除和对外提交须确认明确对象和内容。
