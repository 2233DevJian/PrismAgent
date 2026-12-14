package dev.prism.agent.tools

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.serialization.json.JsonObject

/** Android receives a fixed public action for each tool. Only its typed form fields come from the task. */
internal object SystemIntentTools {
    private val settingsPages = mapOf(
        "internet" to Settings.Panel.ACTION_INTERNET_CONNECTIVITY,
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "volume" to Settings.Panel.ACTION_VOLUME,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "battery_saver" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS
    )

    fun build(name: String, args: JsonObject): Intent = when (name) {
        "open_web_page" -> Intent(Intent.ACTION_VIEW, Uri.parse(webAddress(args.toolText("url", 4096))))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        "search_web" -> Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, args.toolText("query", 1000))
        "open_media_library" -> {
            val category = when (args.string("library")) {
                "photos" -> Intent.CATEGORY_APP_GALLERY
                "music" -> Intent.CATEGORY_APP_MUSIC
                else -> throw ToolProblem("library 应为 photos 或 music。")
            }
            Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, category)
        }
        "open_map" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(args.toolText("query", 500))))
        "open_directions" -> {
            val destination = args.toolText("destination", 500)
            val mode = if ("mode" in args) args.string("mode") else "driving"
            if (mode !in setOf("driving", "walking", "bicycling", "transit")) throw ToolProblem("不支持此出行方式。")
            val uri = Uri.parse("https://www.google.com/maps/dir/").buildUpon()
                .appendQueryParameter("api", "1").appendQueryParameter("destination", destination)
                .appendQueryParameter("travelmode", mode).build()
            if (uri.toString().length > 2048) throw ToolProblem("路线链接过长，请缩短目的地名称。")
            Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        "open_settings_panel" -> Intent(settingsPages[args.string("panel")] ?: throw ToolProblem("不支持此设置页。"))
        "open_dialer" -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", dialNumber(args.toolText("number", 80)), null))
        "compose_sms" -> Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", dialNumber(args.toolText("number", 80)), null)).apply {
            if ("body" in args) putExtra("sms_body", args.toolText("body", 8000))
        }
        "compose_email" -> {
            val to = mailRecipient(args.toolText("to", 320))
            val subject = if ("subject" in args) args.toolText("subject", 500) else null
            if (subject?.any(Char::isISOControl) == true) throw ToolProblem("邮件主题需要单行文本。")
            val body = if ("body" in args) args.toolText("body", 8000) else null
            // mailto is opaque. Encode each field independently so a drafted subject cannot add recipients.
            val fields = listOfNotNull(subject?.let { "subject=" + Uri.encode(it) }, body?.let { "body=" + Uri.encode(it) })
            val mailto = "mailto:" + Uri.encode(to, "@") + (if (fields.isEmpty()) "" else fields.joinToString("&", "?"))
            Intent(Intent.ACTION_SENDTO, Uri.parse(mailto))
        }
        "compose_contact" -> Intent(Intent.ACTION_INSERT).setType(ContactsContract.RawContacts.CONTENT_TYPE).apply {
            putExtra(ContactsContract.Intents.Insert.NAME, args.toolText("name", 160))
            if ("number" in args) putExtra(ContactsContract.Intents.Insert.PHONE, dialNumber(args.toolText("number", 80)))
            if ("email" in args) putExtra(ContactsContract.Intents.Insert.EMAIL, mailRecipient(args.toolText("email", 320)))
        }
        "request_alarm" -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, args.toolInt("hour", 0..23))
            putExtra(AlarmClock.EXTRA_MINUTES, args.toolInt("minute", 0..59))
            if ("label" in args) putExtra(AlarmClock.EXTRA_MESSAGE, args.toolText("label", 200))
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        "request_timer" -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, args.toolInt("seconds", 1..86400))
            if ("label" in args) putExtra(AlarmClock.EXTRA_MESSAGE, args.toolText("label", 200))
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        "show_alarms" -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        "open_camera" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        else -> throw ToolProblem("未知系统工具。")
    }

    private fun text(description: String) = schemaField("string", description)
    private val phone = text("单个电话号码，可含国际区号。")
    private val label = text("可选的时钟标签。")
    val definitions = listOf(
        tool("open_web_page", "向系统请求打开 http/https 网页。", mapOf("url" to text("完整网址。"))),
        tool("search_web", "将关键词交给已安装的系统网络搜索应用，不回读搜索结果。", mapOf("query" to text("搜索关键词。"))),
        tool("open_media_library", "打开系统默认图库或音乐库，由用户选择媒体。", mapOf("library" to text("photos 或 music。"))),
        tool("open_map", "向本机地图应用请求显示地点或坐标搜索结果。", mapOf("query" to text("地点名称、详细地址或纬度,经度。"))),
        tool("open_directions", "使用 Google Maps 路线链接，在地图应用或浏览器查看从当前位置出发的路线。目的地随链接交给 Google Maps。", mapOf(
            "destination" to text("目的地名称、地址或纬度,经度。"), "mode" to text("driving（默认）、walking、bicycling 或 transit。")), setOf("mode")),
        tool("open_settings_panel", "打开指定的 Android 设置页，由用户调节。", mapOf("panel" to text(settingsPages.keys.joinToString("、")))),
        tool("open_dialer", "在拨号界面填入号码，由用户发起通话。", mapOf("number" to phone)),
        tool("compose_sms", "在短信应用起草一条短信，由用户发送。", mapOf("number" to phone, "body" to text("短信正文。")), setOf("body")),
        tool("compose_email", "在邮件应用起草邮件，由用户发送。", mapOf("to" to text("单个收件人邮箱。"),
            "subject" to text("主题。"), "body" to text("正文。")), setOf("subject", "body")),
        tool("compose_contact", "在通讯录的新建联系人表单填入资料，由用户保存。", mapOf("name" to text("联系人姓名。"),
            "number" to phone, "email" to text("一个邮箱地址。")), setOf("number", "email")),
        tool("request_alarm", "向系统时钟提交一次闹钟请求。时钟应用决定是否直接启用，核对前勿重复提交。", mapOf(
            "hour" to schemaField("integer", "设备本地时间，0–23 时。"), "minute" to schemaField("integer", "0–59 分。"),
            "label" to label), setOf("label")),
        tool("request_timer", "向时钟应用提交计时请求。请在该应用核对是否开始，勿重复提交。", mapOf(
            "seconds" to schemaField("integer", "总秒数，1–86400。"), "label" to label), setOf("label")),
        tool("show_alarms", "请求打开时钟的闹钟列表。"),
        tool("open_camera", "请求打开系统相机的拍照界面，由用户拍摄和保存。")
    )
}
