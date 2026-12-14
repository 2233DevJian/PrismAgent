---
name: prism-comms
description: 在通讯录内辨别重名与多号码联系人，起草短信或邮件、打开拨号和新建联系人表单。
---

# 联系人、短信、邮件与拨号

先用 `find_contacts(query, limit)` 按用户给的名字搜索。结果的 `contacts` 含 `contactId`、`name`、`phones`、`emails`；`moreMatches` 表示还有人选，`detailsTruncated` 表示该人返回的资料有限。重名或多个号码时使用足以区分的最少信息让用户选择。需要通讯录权限时请用户在手机上授权。

- 短信用 `compose_sms(number, body)`，邮件用 `compose_email(to, subject, body)`（单个邮箱）。核对选定号码或邮箱与最终正文，需要审阅就暂停。用户只提供了名字时不能臆造联系方式。
- 电话用 `open_dialer(number)`，新增联系人用 `compose_contact(name, number, email)`；号码和邮箱按实际需要提供。拨号工具只打开界面。拨出、发送和保存由用户核对后在系统表单完成。
- `status: launch_requested` 和 `completionVerified: false` 表明 Android 已收到打开表单的请求。用 `foreground_app()`、允许时用 `read_screen(packageName)` 核对收件人和草稿；需让用户操作时调用 `wait_for_user(mode="input", reason)`。不要根据启动回执声称已通话、已送达或联系人已保存。
