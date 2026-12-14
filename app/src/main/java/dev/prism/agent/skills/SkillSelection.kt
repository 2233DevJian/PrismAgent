package dev.prism.agent.skills

import java.util.Locale

// Match Latin words at word boundaries ("password" is unrelated to Word). File names contribute
// only their extensions, so names and prose in attachments cannot opt into custom instructions.
private val triggers = mapOf(
    "word" to "word|docx|文字文档|可编辑文档|Word 文档",
    "pdf" to "pdf|扫描件|扫描页|合并页面",
    "sheets" to "excel|xlsx|spreadsheet|workbook|工作簿|工作表|电子表格|单元格|表格公式",
    "slides" to "ppt|pptx|slides|powerpoint|slide deck|幻灯片|演示文稿",
    "calendar" to "calendar|reminder|appointment|日历|日程|提醒我|截止前|行程提醒|会议提醒",
    "files" to "zip|folder|archive|unzip|文件夹|授权目录|压缩包|解压|打包文件|打包成|历史文件|查找文件|导出文件|整理文件",
    "phone" to "phone status|android status|phone overview|手机状态|手机概况|操作手机|手机操作|设备概况|读群聊|长期记忆|更新记忆|删除记忆|历史对话",
    "app-automation" to "app automation|open app|open the app|launch app|switch apps|tap the|read screen|swipe|操作应用|打开应用|启动应用|切换应用|点击按钮|点一下|读取屏幕|读屏|长按|滑动屏幕|打开微信|打开支付宝|打开设置页|多步操作",
    "messaging-social" to "group chat|group chats|chat history|chat summary|wechat|whatsapp|telegram|群聊|群消息|群摘要|聊天记录|微信群|qq群|QQ群|微信消息|聊天草稿|发微信",
    "comms" to "contact|contacts|sms|text message|dialer|phone call|email|通讯录|联系人|短信|拨号|打电话|拨打|呼叫|邮件|电子邮箱",
    "notifications" to "notification|notifications|通知栏|清除通知|清理通知|查看通知|活动通知|通知使用权|当前通知",
    "device-control" to "clipboard|volume|battery|battery saver|storage space|network status|wifi|bluetooth|screen time|tts|text to speech|read aloud|剪贴板|粘贴板|音量|电量|存储空间|网络状态|网络连接|蓝牙|省电模式|手机型号|使用时长|屏幕使用时间|应用使用情况|朗读|读给我听|文字转语音",
    "clock-schedule" to "alarm|alarms|timer|countdown|闹钟|计时器|倒计时|叫醒",
    "travel-location" to "location|coordinates|map|maps|directions|navigation|路线|导航|定位|当前位置|经纬度|地图|公交换乘",
    "web-research" to "web search|search the web|browse the web|open website|website|webpage|查网页|搜索网页|搜索网站|上网查|联网查|网页|网址|网上搜索|网络搜索|查官网",
    "media-camera" to "screenshot|screen capture|camera|photo|photos|gallery|image conversion|截屏|截图|拍照|相机|图库|相册|照片|转换图片|压缩图片|音乐库",
    "data-workflow" to "csv|tsv|data workflow|tabular data|decimal calculation|javascript|line chart|bar chart|scatter plot|分隔表|数据表格|数据汇总|数据清洗|表格汇总|表格打包|十进制计算|统计平均值|百分比计算|折线图|柱状图|散点图|图表|数据可视化",
).mapKeys { "prism-" + it.key }.mapValues { (_, terms) ->
    val parts = terms.lowercase(Locale.ROOT).split('|').distinct().map { term ->
        if (term.first() in 'a'..'z' && term.last() in 'a'..'z')
            "(?<![a-z0-9_])" + Regex.escape(term) + "(?![a-z0-9_])"
        else Regex.escape(term)
    }
    Regex(parts.joinToString("|"))
}

private val extensions = mapOf(
    "docx" to "word", "pdf" to "pdf", "xlsx" to "sheets", "pptx" to "slides",
    "csv" to "data-workflow", "tsv" to "data-workflow", "zip" to "files",
    "png" to "media-camera", "jpeg" to "media-camera", "jpg" to "media-camera", "webp" to "media-camera",
)
private val explicitMention = Regex("""\$([a-z0-9][a-z0-9-]{1,48})(?![a-zA-Z0-9_-])""")
private val skillAuthoring = Regex(
    """(?:创建|新建|编写|写个|写一|写成|生成|设计|修改|编辑|更新|优化|封装|做成|变成|转成|整理成|保存[为成]|做个|做一|create|write|update|edit|build|turn|make)[^。！？\n]{0,64}(?:技能|skills?(?![a-z0-9_]))"""
)
private const val CREATOR_NAME = "prism-skill-creator"

internal fun selectSkills(prompt: String, skills: List<BundledSkill>, filenames: List<String> = emptyList()): List<BundledSkill> {
    val explicit = explicitMention.findAll(prompt).map { it.groupValues[1] }.toMutableSet()
    val hints = explicitMention.replace(prompt, " ").lowercase(Locale.ROOT)
    if (("skill-creator" in explicit && skills.none { it.name == "skill-creator" }) ||
        "skill-creator" in hints || "技能创建器" in hints || skillAuthoring.containsMatchIn(hints)) explicit.add(CREATOR_NAME)
    val fromFiles = filenames.mapNotNull { extensions[it.substringAfterLast('.', "").lowercase(Locale.ROOT)] }
        .map { "prism-$it" }.toSet()
    return skills.filter { skill ->
        skill.enabled && (skill.name in explicit || skill.builtIn &&
            (skill.name in fromFiles || triggers[skill.name]?.containsMatchIn(hints) == true))
    }
}
