package dev.prism.agent.session

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import dev.prism.agent.OpticalDialog
import dev.prism.agent.PrismFonts
import dev.prism.agent.R
import dev.prism.agent.showStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only the native form holds credentials. Callers can refresh public provider metadata on changes. */
internal object ProviderAccountDialog {
    fun show(activity: Activity, settings: ProviderSettings, id: String, onChanged: () -> Unit) {
        val title = when (id) {
            "claude" -> "Anthropic Claude API"
            "deepseek" -> "DeepSeek 官方 API"
            "custom" -> "自定义模型提供商"
            else -> return
        }
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        val dialog = OpticalDialog(activity, title, secure = true)
        val ui = dialog.ui
        var protocol = settings.customProtocol()
        val address: EditText?
        val protocolGroup: RadioGroup?
        if (id == "custom") {
            address = dialog.field("API 基础地址", "https://example.com/v1",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, 2048)
            address.setText(settings.customAddress())
            dialog.add(ui.text("API 协议", 13, ui.ink, true), 14)
            protocolGroup = protocolSwitch(activity, dialog, protocol) { protocol = it }
            dialog.add(protocolGroup, 6)
        } else {
            address = null
            protocolGroup = null
            dialog.note(ProviderEndpoint.forProvider(id, "", "").baseUrl)
        }
        val secret = dialog.field("API Key", "", InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 4096, secret = true)
        val localMode = if (id == "custom") CheckBox(activity).apply {
            typeface = PrismFonts.ui(activity)
            text = "本机服务免密钥（localhost 或 127.0.0.1）"
            textSize = 13f
            minHeight = ui.dp(48)
            setTextColor(ui.muted)
            buttonTintList = ColorStateList.valueOf(ui.green)
            isChecked = settings.localWithoutKey()
            dialog.add(this)
        } else null
        val manual = dialog.field("手动添加模型 ID（选填）", "服务商提供的模型 ID",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 200)
        val modelsButton = dialog.button("已保存模型")
        val remove = dialog.button("移除 API Key", destructive = true)
        val modelActions = ui.row()
        modelActions.addView(modelsButton, ui.params(0, -2, 1f))
        ui.gap(modelActions, 8)
        modelActions.addView(remove, ui.params(0, -2, 1f))
        dialog.add(modelActions, 12)
        val status = dialog.status()
        val discover = dialog.action("保存并获取模型")
        val saveOnly = dialog.action("保存", primary = true)
        var fetching = false

        fun updateForm() {
            val count = settings.models(id).size
            val hasKey = settings.hasKey(id)
            val editing = id != "custom" || !fetching
            modelsButton.text = "已保存模型（$count）"
            modelsButton.isEnabled = editing && count > 0
            remove.isEnabled = editing && hasKey
            secret.hint = if (hasKey) "已保存，留空保留当前密钥" else "输入此提供商的 API Key"
            listOfNotNull(address, localMode, secret, manual).forEach { it.isEnabled = editing }
            if (protocolGroup != null) {
                for (i in 0 until protocolGroup.childCount) protocolGroup.getChildAt(i).isEnabled = editing
            }
            discover.isEnabled = !fetching
            saveOnly.isEnabled = !fetching
        }
        fun save(fetch: Boolean) {
            val newKey = secret.text.toString().trim()
            val localWithoutKey = localMode?.isChecked == true
            if (fetch && newKey.isEmpty() && !settings.hasKey(id) && !localWithoutKey) {
                status.showStatus("请先输入 API Key，或手动填写模型 ID 后保存。")
                return
            }
            try {
                settings.saveAccount(id, address?.text?.toString().orEmpty(), protocol, newKey,
                    manual.text.toString(), localWithoutKey)
            } catch (error: IllegalArgumentException) {
                status.showStatus(error.message ?: "请核对提供商设置。")
                return
            } catch (error: IllegalStateException) {
                status.showStatus(error.message ?: "未能保存提供商设置。")
                return
            }
            secret.text.clear()
            manual.text.clear()
            fetching = fetch
            updateForm()
            onChanged()
            if (!fetch) {
                dialog.dismiss()
                return
            }
            val revision = settings.revision(id)
            status.showStatus("正在获取模型列表…")
            scope.launch {
                try {
                    val found = withContext(Dispatchers.IO) {
                        ProviderApi(settings.discoveryConnection(id, revision)).models()
                    }
                    if (!dialog.isShowing) return@launch
                    settings.saveDiscovery(id, revision, found)
                    onChanged()
                    val saved = settings.models(id).toHashSet()
                    when {
                        id == "custom" && found.any(saved::contains) -> dialog.dismiss()
                        id == "custom" || saved.isEmpty() -> status.showStatus("未返回可用模型，可手动填写模型 ID 后保存。")
                        else -> status.showStatus("已更新模型列表，可在提供商页面设置快捷栏位。")
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    val http = Regex("""(?i)HTTP\s+([1-5][0-9]{2})\b""")
                        .find(error.message.orEmpty())?.groupValues?.get(1)
                    val suffix = http?.let { "（HTTP $it）" }.orEmpty()
                    status.showStatus("未能获取模型列表$suffix。请检查连接设置，也可手动填写模型 ID 后保存。")
                } finally {
                    fetching = false
                    if (dialog.isShowing) updateForm()
                }
            }
        }

        discover.setOnClickListener { save(fetch = true) }
        saveOnly.setOnClickListener { save(fetch = false) }
        modelsButton.setOnClickListener {
            showModels(activity, settings, id, select = {
                manual.setText(it)
                manual.setSelection(manual.length())
            }, changed = { updateForm(); onChanged() })
        }
        remove.setOnClickListener {
            dialog.confirmRemoval("移除此提供商的 API Key？", "此设备将删除已保存的密钥及获取的模型列表。手动添加的模型会保留。") {
                try {
                    settings.removeKey(id)
                    secret.text.clear()
                    updateForm()
                    status.showStatus("已移除密钥。")
                    onChanged()
                } catch (_: Exception) {
                    status.showStatus("未能移除密钥，请重试。")
                }
            }
        }
        updateForm()
        dialog.show { scope.cancel() }
    }

    private fun protocolSwitch(activity: Activity, dialog: OpticalDialog, selected: String,
                               select: (String) -> Unit): RadioGroup {
        val ui = dialog.ui
        val group = RadioGroup(activity).apply {
            orientation = RadioGroup.HORIZONTAL
            background = ui.shape(ui.inset, 14, ui.line)
            ui.pad(this, 3, 3)
        }
        for ((key, label) in listOf("openai" to "OpenAI", "anthropic" to "Anthropic")) {
            val segment = RadioButton(activity).apply {
                id = View.generateViewId()
                text = label
                contentDescription = if (key == "openai") "OpenAI Chat Completions" else "Anthropic Messages"
                buttonDrawable = null
                gravity = Gravity.CENTER
                textSize = 14f
                minHeight = ui.dp(48)
                setPadding(0, 0, 0, 0)
                typeface = PrismFonts.ui(activity, 500)
                setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(ui.green, ui.muted)))
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_checked), ui.touch(ui.paper, 11, ui.line))
                    addState(intArrayOf(), ui.touch(Color.TRANSPARENT, 11))
                }
                setOnCheckedChangeListener { _, checked -> if (checked) select(key) }
            }
            group.addView(segment, RadioGroup.LayoutParams(0, -2, 1f))
            if (selected == key) group.check(segment.id)
        }
        return group
    }

    private fun showModels(activity: Activity, settings: ProviderSettings, id: String,
                           select: (String) -> Unit, changed: () -> Unit) {
        val dialog = OpticalDialog(activity, "已保存模型", secure = true)
        val ui = dialog.ui
        val pageSize = 8
        val search = if (settings.models(id).size > pageSize) dialog.field("查找模型", "输入模型 ID",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 200) else null
        val list = ui.stack()
        dialog.add(list)
        val status = dialog.status()
        val pagination = ui.row()
        val previous = dialog.button("上一页")
        val count = ui.text("", 13, ui.muted).apply { gravity = Gravity.CENTER }
        val next = dialog.button("下一页")
        pagination.addView(previous, ui.params(0, -2, 1f))
        pagination.addView(count, ui.params(0, -2, 1f))
        pagination.addView(next, ui.params(0, -2, 1f))
        dialog.add(pagination, 8)
        var page = 0
        fun display() {
            val query = search?.text?.toString().orEmpty()
            val models = settings.models(id).filter { it.contains(query, ignoreCase = true) }
            val pages = ((models.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            page = page.coerceIn(0, pages - 1)
            list.removeAllViews()
            if (models.isEmpty()) list.addView(ui.text(if (query.isBlank()) "尚无已保存模型" else "没有匹配的模型", 14, ui.muted))
            for (model in models.drop(page * pageSize).take(pageSize)) {
                val row = ui.row()
                row.addView(dialog.button(model).apply {
                    setTextColor(ui.green)
                    textSize = 13f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    background = ui.touch(ui.mint, 14)
                    setOnClickListener { select(model); dialog.dismiss() }
                }, ui.params(0, -2, 1f))
                ui.gap(row, 4)
                row.addView(ui.iconButton(R.drawable.ic_close, "移除模型 $model") {
                    dialog.confirmRemoval("移除模型？", "从本机列表移除 $model。重新获取列表时，服务商仍可能返回此模型。") {
                        try {
                            settings.removeModel(id, model)
                            changed()
                            status.showStatus("已移除模型。")
                            display()
                        } catch (error: IllegalArgumentException) {
                            status.showStatus(error.message ?: "请重新选择模型。")
                        } catch (_: IllegalStateException) {
                            status.showStatus("未能保存模型列表，请重试。")
                        }
                    }
                }, ui.params(48, 48))
                list.addView(row, ui.params().apply { topMargin = ui.dp(6) })
            }
            pagination.visibility = if (pages > 1) View.VISIBLE else View.GONE
            count.text = "${page + 1} / $pages"
            previous.isEnabled = page > 0
            next.isEnabled = page < pages - 1
        }
        previous.setOnClickListener { page--; display() }
        next.setOnClickListener { page++; display() }
        search?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                page = 0
                display()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        display()
        dialog.show()
    }
}
