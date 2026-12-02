package org.example.suiji

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

internal class EntrySheet(
    private val context: Context,
    private val existing: Entry?,
    private val categories: List<Category>,
    initialDate: LocalDate,
    private val voiceDraft: VoiceDraft?,
    private val commit: (Entry, (String?) -> Unit) -> Unit,
    private val delete: (() -> Unit)?,
    editSource: (() -> Unit)?,
) {
    val dialog = Dialog(context)
    private val body = context.column()
    private val typeTabs = context.row()
    private val categoryGrid = context.column()
    private val amountDisplay = context.label("", 33f, Palette.dark, true)
    private val errorText = context.label("", 12f, Palette.amber)
    private val dateLabel = detailLabel()
    private val noteLabel = detailLabel()
    private lateinit var saveKey: TextView
    private var kind = existing?.kind ?: voiceDraft?.kind ?: "expense"
    private var category = (existing?.category ?: voiceDraft?.category).orEmpty()
    private var activeGroup = categories.find { it.id == category }?.parentName ?: voiceDraft?.parent
    private var date = existing?.date ?: voiceDraft?.date ?: initialDate
    private var amount = (existing?.cents ?: voiceDraft?.cents)?.let(::amountText).orEmpty()
    private var note = (existing?.note ?: voiceDraft?.note).orEmpty()
    private var saving = false

    init {
        body.apply {
            background = context.rectangle(Palette.paper, 26)
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(12))
        }
        val header = context.row()
        val title = when {
            existing != null -> "修改账目"
            voiceDraft != null -> "语音草稿"
            else -> "记一笔"
        }
        header.addView(context.label(title, 22f, Palette.ink, true).asHeading(),
            LinearLayout.LayoutParams(0, -2, 1f))
        if (delete != null) header.addView(context.button("删除") { if (!saving) delete.invoke() },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(7) })
        if (editSource != null) header.addView(context.button("查看原文") { if (!saving) editSource() },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(7) })
        header.addView(context.iconAction(LedgerIcon.CLOSE, "关闭记账", false) { if (!saving) dialog.dismiss() })
        body.addView(header)
        body.space(8)
        typeTabs.apply {
            background = context.rectangle(Palette.soft, 15)
            setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
        }
        body.addView(typeTabs)
        body.space(4)
        body.addView(categoryGrid)
        addDetails()
        body.space(8)
        amountDisplay.apply {
            setSingleLine()
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            useFixedWidthNumbers()
            setAutoSizeTextTypeUniformWithConfiguration(18, 33, 1, TypedValue.COMPLEX_UNIT_SP)
            setPadding(context.dp(12), 0, context.dp(12), 0)
            gravity = Gravity.CENTER_VERTICAL
            background = context.rectangle(Palette.softAmber, 14, Palette.heroHighlight)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(amountDisplay, LinearLayout.LayoutParams(-1, context.dp(54)))
        errorText.visibility = View.GONE
        errorText.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        errorText.setPadding(context.dp(4), context.dp(4), 0, 0)
        voiceDraft?.issue?.let(::showError)
        body.addView(errorText)
        body.space(4)
        addKeypad()
        updateType()
        updateAmount()
        dialog.setContentView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        })
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.35f)
            setGravity(Gravity.BOTTOM)
        }
    }

    fun sizeWindow() {
        val width = context.resources.displayMetrics.widthPixels.coerceAtMost(context.dp(560))
        dialog.window?.setLayout(width, -2)
    }

    private fun updateType() {
        typeTabs.removeAllViews()
        kinds.forEach { (value, title) ->
            val selected = kind == value
            val tab = context.button(title, selected) {
                if (!saving && kind != value) {
                    kind = value
                    category = ""
                    activeGroup = null
                    clearError()
                    updateType()
                }
            }.apply {
                background = context.actionSurface(if (selected) Palette.dark else Palette.soft, 12, lightInk = selected)
                setPadding(context.dp(2), 0, context.dp(2), 0)
                isSelected = selected
            }
            typeTabs.addView(tab, LinearLayout.LayoutParams(0, -2, 1f))
        }
        updateCategories()
    }

    private fun updateCategories() {
        categoryGrid.removeAllViews()
        if (kind == "transfer") return
        val type = if (kind == "income") "income" else "expense"
        val priority = listOf("food", "bus", "grocery", "salary")
        val groups = categories.groupsOf(type).sortedBy { group ->
            priority.indexOfFirst { id -> group.direct?.id == id || group.children.any { it.id == id } }
                .let { if (it < 0) Int.MAX_VALUE else it }
        }
        if (groups.isEmpty()) {
            categoryGrid.addView(context.label("暂无可用分类", 13f, Palette.muted))
            categoryGrid.space(8)
            return
        }
        val selected = groups.firstOrNull { it.name == activeGroup } ?: groups.first()
        val visibleGroups = visibleChoices(groups, selected)
        val parents = visibleGroups.map { group ->
            val highlighted = group == selected && (group.children.isNotEmpty() || category.isNotEmpty())
            categoryTile(group.name, group.icon, highlighted) { selectGroup(group) }
        }.toMutableList()
        if (groups.size > 4) parents += categoryTile("全部大类", LedgerIcon.MORE, false) {
            AlertDialog.Builder(context).setTitle("选择大类")
                .setItems(groups.map(CategoryGroup::name).toTypedArray()) { _, index -> selectGroup(groups[index]) }
                .setNegativeButton("取消", null).show()
        }
        addCategoryRow(parents)
        if (selected.children.isNotEmpty()) {
            val children = selected.children + listOfNotNull(selected.direct)
            val visibleChildren = visibleChoices(children, children.firstOrNull { it.id == category })
            val tiles = visibleChildren.map { item ->
                val title = if (item == selected.direct) "不细分" else item.shortName()
                categoryTile(title, categoryIcon(item, kind), item.id == category) { selectCategory(item) }
            }.toMutableList()
            if (children.size > 4) tiles += categoryTile("更多子类", LedgerIcon.MORE, false) {
                chooseCategory(children, selected.direct)
            }
            addCategoryRow(tiles)
        }
    }

    private fun <T> visibleChoices(items: List<T>, selected: T?): List<T> {
        if (items.size <= 4) return items
        val visible = items.take(3).toMutableList()
        if (selected != null && selected !in visible) visible[visible.lastIndex] = selected
        return visible
    }

    private fun addCategoryRow(tiles: List<View>) {
        val row = context.row()
        tiles.forEach { tile ->
            row.addView(tile, LinearLayout.LayoutParams(0, context.dp(65), 1f).apply {
                setMargins(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
            })
        }
        repeat(4 - tiles.size) { row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)) }
        categoryGrid.addView(row)
    }

    private fun selectGroup(group: CategoryGroup) {
        if (activeGroup != group.name) category = ""
        activeGroup = group.name
        if (group.children.isEmpty()) category = group.direct?.id.orEmpty()
        clearError()
        updateCategories()
    }

    private fun selectCategory(item: Category) {
        activeGroup = item.parentName.ifBlank { item.name }
        category = item.id
        clearError()
        updateCategories()
    }

    private fun chooseCategory(items: List<Category>, direct: Category?) {
        AlertDialog.Builder(context).setTitle("选择子类")
            .setSingleChoiceItems(items.map { if (it == direct) "不细分" else it.shortName() }.toTypedArray(),
                items.indexOfFirst { it.id == category }) { picker, index ->
                selectCategory(items[index])
                picker.dismiss()
            }
            .setNegativeButton("取消", null).show()
    }

    private fun categoryTile(title: String, icon: LedgerIcon, selected: Boolean, action: () -> Unit) =
        context.column().apply {
            val (tint, fill) = categoryColors(icon)
            gravity = Gravity.CENTER
            background = context.actionSurface(if (selected) fill else Palette.paper, 13,
                if (selected) tint else null)
            addView(context.iconBadge(icon, if (selected) Palette.paper else tint,
                if (selected) tint else fill, 20, 18),
                LinearLayout.LayoutParams(context.dp(36), context.dp(36)))
            space(3)
            addView(context.label(title, 12f, Palette.ink, selected).apply {
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(context.dp(3), 0, context.dp(3), 0)
            }, LinearLayout.LayoutParams(-1, -2))
            isSelected = selected
            contentDescription = title
            asButton { if (!saving) action() }
        }

    private fun addDetails() {
        val row = context.row()
        dateLabel.text = dateText()
        val dateView = detail(LedgerIcon.CALENDAR, dateLabel) { chooseDate() }
        row.addView(dateView, LinearLayout.LayoutParams(-2, -2))
        updateNote()
        val noteView = detail(LedgerIcon.NOTE, noteLabel) { editNote() }
        row.addView(noteView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(8) })
        body.addView(row)
    }

    private fun detailLabel() = context.label("", 13f, Palette.muted, true).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun detail(icon: LedgerIcon, title: TextView, action: () -> Unit) = context.row().apply {
        minimumHeight = context.dp(48)
        setPadding(context.dp(9), 0, context.dp(9), 0)
        background = context.actionSurface(Palette.paper, 12, Palette.line)
        addView(IconView(context, icon, Palette.accent), LinearLayout.LayoutParams(context.dp(17), context.dp(17)))
        addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(5) })
        asButton { if (!saving) action() }
    }

    private fun dateText(): String {
        val today = LocalDate.now()
        val pattern = if (date.year == today.year) "M月d日" else "yyyy年M月d日"
        val text = date.format(DateTimeFormatter.ofPattern(pattern, Locale.SIMPLIFIED_CHINESE))
        return if (date == today) "今天 · $text" else text
    }

    private fun chooseDate() {
        DatePickerDialog(context, { _, year, month, day ->
            date = LocalDate.of(year, month + 1, day)
            dateLabel.text = dateText()
        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
    }

    private fun editNote() {
        val input = EditText(context).apply {
            hint = "写点备注"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(500))
            setText(note)
            setSelection(text.length)
        }
        val content = context.column().apply {
            setPadding(context.dp(20), context.dp(8), context.dp(20), 0)
            addView(input)
        }
        val prompt = AlertDialog.Builder(context).setTitle("备注").setView(content)
            .setNegativeButton("取消", null).setPositiveButton("确定") { _, _ ->
                note = input.text.toString().trim()
                updateNote()
            }.create()
        prompt.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        input.requestFocus()
        prompt.show()
    }

    private fun updateNote() {
        noteLabel.text = note.ifEmpty { "添加备注" }
    }

    private fun addKeypad() {
        val keys = listOf(listOf("1", "2", "3", "退格"), listOf("4", "5", "6", "清空"),
            listOf("7", "8", "9", if (existing == null && voiceDraft == null) "再记一笔" else null),
            listOf(".", "0", "00", "保存"))
        keys.forEach { values ->
            val row = context.row()
            values.forEachIndexed { index, value ->
                val child = if (value == null) View(context)
                else if (value == "退格") context.iconAction(LedgerIcon.ERASE, value, false) {
                    if (!saving) press(value)
                }.apply { background = context.actionSurface(Palette.light, 13) }
                else context.button(value, value == "保存") {
                    if (!saving) press(value)
                }.apply {
                    textSize = if (index == 3) 14f else 23f
                    setPadding(0, 0, 0, 0)
                    if (index != 3) {
                        useFixedWidthNumbers()
                        background = context.actionSurface(Palette.soft, 13)
                    }
                    if (value == "保存") saveKey = this
                    if (value == ".") contentDescription = "小数点"
                }
                row.addView(child, LinearLayout.LayoutParams(0, context.dp(48), if (index == 3) 1.24f else 1f).apply {
                    setMargins(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
                })
            }
            body.addView(row)
        }
    }

    private fun press(key: String) {
        clearError()
        when (key) {
            "保存", "再记一笔" -> save(keepOpen = key == "再记一笔")
            "清空" -> amount = ""
            "退格" -> amount = amount.dropLast(1)
            "." -> if ('.' !in amount) amount = amount.ifEmpty { "0" } + "."
            else -> {
                val candidate = (amount + key).let { raw ->
                    if ('.' in raw) raw else raw.trimStart('0').ifEmpty { "0" }
                }
                if (candidate.substringBefore('.').length <= 10 && candidate.substringAfter('.', "").length <= 2) {
                    amount = candidate
                }
            }
        }
        updateAmount()
    }

    private fun updateAmount() {
        amountDisplay.text = "¥ " + amount.ifEmpty { "0.00" }
        amountDisplay.contentDescription = "金额 ${amount.ifEmpty { "0.00" }} 元"
    }

    private fun clearError() {
        errorText.visibility = View.GONE
    }

    fun showError(message: String) {
        errorText.text = message
        errorText.visibility = View.VISIBLE
    }

    private fun save(keepOpen: Boolean) {
        val cents = try {
            parseAmount(amount)
        } catch (error: IllegalArgumentException) {
            showError(error.message ?: "请输入金额")
            return
        }
        if (kind != "transfer" && category.isBlank()) {
            showError("请选择分类")
            return
        }
        val value = Entry(existing?.id ?: UUID.randomUUID().toString(), date, kind, cents,
            if (kind == "transfer") "" else category, note, existing?.version ?: 0)
        saving = true
        saveKey.text = "保存中…"
        dialog.setCancelable(false)
        commit(value) { error ->
            saving = false
            saveKey.text = "保存"
            dialog.setCancelable(true)
            when {
                error != null -> showError(error)
                keepOpen -> {
                    amount = ""
                    note = ""
                    updateAmount()
                    updateNote()
                }
                else -> dialog.dismiss()
            }
        }
    }
}
