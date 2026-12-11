package org.example.suiji

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executor

internal class TodoPage(
    private val activity: Activity,
    private val worker: Executor,
    private val show: (Dialog) -> Unit,
    private val redraw: () -> Unit,
    private val navigateDetails: (Boolean) -> Unit,
    private val notice: (String) -> Unit,
    private val scheduleSync: () -> Unit,
    private val askNotificationPermission: () -> Unit,
) {
    private val store = TodoStore(activity.applicationContext)
    private val handler = Handler(Looper.getMainLooper())
    private var owner: String? = null
    private var snapshot: TodoSnapshot? = null
    private val items get() = snapshot?.items
    private val knownTags get() = snapshot?.tags.orEmpty()
    private val knownGroups get() = snapshot?.groups.orEmpty()
    private val collapsedGroups = mutableSetOf<String>()
    private var byPriority = activity.getPreferences(Activity.MODE_PRIVATE).getBoolean("todoSortByPriority", false)
    private val expandedSteps = mutableSetOf<String>()
    private var addingStepFor: String? = null
    private var stepDraft = ""
    private var focusStepEditor = false
    private var loading = false
    private var loadFailed = false
    private var saving = false
    private var reloadPending = false
    private var shownDate: LocalDate? = null
    private val expanded = mutableMapOf<Section, Boolean>()
    private val details = ArrayDeque<Detail>()
    private var undo: Pair<String, () -> Unit>? = null
    private val expireUndo = Runnable { clearUndo(); redraw() }
    val ready get() = items != null

    private enum class Section(val title: String, val icon: LedgerIcon) {
        TODAY("今天", LedgerIcon.SUN), YESTERDAY("昨天", LedgerIcon.HISTORY), OVERDUE("已逾期", LedgerIcon.CLOCK),
        RECENT("近期", LedgerIcon.CALENDAR), RECENTLY_COMPLETED("最近完成", LedgerIcon.CHECKED),
    }

    enum class BrowseMode(val title: String, val emptyText: String) {
        ALL("全部待办", "暂无待办"),
        COMPLETED("已完成", "暂无已完成待办"),
        SEARCH("搜索待办", "没有符合条件的待办"),
        TAG("标签", "暂无相关待办"),
    }

    private data class BrowseFilter(val mode: BrowseMode, val query: String = "", val tag: String? = null)
    private data class Detail(val id: String, val returnTo: BrowseFilter? = null)
    private data class TagSelection(val tags: List<String>, val created: List<String> = emptyList())

    fun enter(user: String, restoreReminders: Boolean = false) {
        if (user != owner) {
            reset()
            owner = user
        }
        if (items != null || loading) return
        load(user, restoreReminders)
    }

    fun refresh(user: String) {
        if (owner != user) return
        if (loading || saving) reloadPending = true else load(user)
    }

    private fun drainReload(user: String) {
        if (!reloadPending || loading || saving) return
        reloadPending = false
        load(user)
    }

    private fun load(user: String, restoreReminders: Boolean = false) {
        loading = true
        loadFailed = false
        worker.execute {
            val loaded = runCatching { store.readSnapshot(user) }
            if (restoreReminders && loaded.isSuccess) runCatching { TodoReminder.reload(activity, store) }
            activity.runOnUiThread {
                if (activity.isDestroyed || owner != user) return@runOnUiThread
                loaded.getOrNull()?.let { snapshot = it }
                loadFailed = loaded.isFailure
                loading = false
                redraw()
                drainReload(user)
            }
        }
    }

    fun reset() {
        owner = null
        snapshot = null
        loading = false
        loadFailed = false
        saving = false
        reloadPending = false
        shownDate = null
        collapsedGroups.clear()
        expanded.clear()
        expandedSteps.clear()
        clearDetails()
        clearUndo()
    }

    fun signedOut(user: String) {
        reset()
        worker.execute { runCatching { TodoReminder.clear(activity, store, user) } }
    }

    private fun change(updates: Map<String, TodoItem?>, newTags: List<String> = emptyList(),
        originals: Map<String, TodoItem> = emptyMap(), newGroups: List<String> = emptyList(),
        groupIcon: Pair<String, TodoGroupIcon>? = null,
        done: (String?) -> Unit,
    ) {
        val user = owner
        if (user == null || items == null || saving) {
            done(if (saving) "正在保存上一项" else "待办尚未加载")
            return
        }
        saving = true
        worker.execute {
            val saved = runCatching { store.change(user, updates, newTags, originals, newGroups, groupIcon) }
            if (saved.isSuccess) scheduleSync()
            activity.runOnUiThread {
                if (activity.isDestroyed || owner != user) return@runOnUiThread
                saving = false
                saved.getOrNull()?.let { snapshot = it.snapshot }
                val error = saved.exceptionOrNull()
                done(when (error) {
                    is TodoRemoved, is TodoDepthExceeded -> error.message
                    null -> null
                    else -> "保存待办失败，请重试"
                })
                if (saved.getOrNull()?.reminderFailed == true) notice("待办已保存，系统提醒设置失败")
                drainReload(user)
            }
        }
    }

    private fun save(original: TodoItem, item: TodoItem, done: (String?) -> Unit) =
        change(mapOf(item.id to item), originals = mapOf(original.id to original), done = done)

    private fun toggleComplete(item: TodoItem, afterChange: () -> Unit = {}) {
        val current = items.orEmpty()
        val updates = todoCompletionChanges(current, item, Instant.now())
        val previous = current.filter { it.id in updates }
        change(updates, originals = previous.associateBy(TodoItem::id)) { error ->
            if (error != null) notice(error) else {
                val message = when {
                    item.completed -> "已恢复"
                    updates.values.any { it.completedBy == item.id } -> "已完成此项及子项"
                    previous.size > 1 -> "已完成，上级待办也已完成"
                    else -> "已完成"
                }
                offerUndo(message, previous)
                redraw()
                afterChange()
            }
        }
    }

    fun nextHomeExpiry(now: Instant): Instant? = items.orEmpty().asSequence()
        .mapNotNull(TodoItem::homeExpiry).filter { it.isAfter(now) }.minOrNull()

    fun clearDetails() {
        details.clear()
        clearStepEditor()
    }

    private fun openDetails(item: TodoItem, returnTo: BrowseFilter? = null) {
        if (details.lastOrNull()?.id == item.id) return
        clearStepEditor()
        details.addLast(Detail(item.id, returnTo))
        navigateDetails(true)
    }

    fun backFromDetail() {
        clearStepEditor()
        val route = details.removeLastOrNull()
        navigateDetails(details.isNotEmpty())
        route?.returnTo?.let(::browse)
    }

    private fun currentDetail(): TodoItem? = details.lastOrNull()?.let { route -> items?.firstOrNull { it.id == route.id } }

    fun drawDetails(body: LinearLayout) = with(activity) {
        val item = currentDetail()
        if (item == null) {
            body.addView(emptyMessage("待办已移除"))
            return@with
        }
        val currentItems = items.orEmpty()
        val children = currentItems.filter { it.parentId == item.id }.sortedWith(todoOrder(byPriority))
        val parent = currentItems.firstOrNull { it.id == item.parentId }
        val canAddStep = canAddTodoChild(currentItems, item)
        if (parent != null) {
            body.addView(detailAction("上级待办", parent.title, LedgerIcon.LIST) {
                if (details.getOrNull(details.size - 2)?.id == parent.id) backFromDetail() else openDetails(parent)
            })
            body.space(6)
        }

        body.addView(column().apply {
            addView(row().apply {
                minimumHeight = dp(66)
                setPadding(dp(2), dp(4), dp(8), dp(4))
                addView(completionAction(item))
                addView(row().apply {
                    minimumHeight = dp(48)
                    addView(taskTitle(item, 23f, bold = true).asHeading().apply {
                        setPadding(0, dp(8), dp(8), dp(8))
                        if (item.completed) paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(IconView(context, LedgerIcon.PENCIL, Palette.muted), LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                        marginEnd = dp(8)
                    })
                    contentDescription = "编辑事项，${item.title}"
                    asButton { editText(item, "编辑事项", "事项", item.title, TodoItem.TITLE_LIMIT) { item.copy(title = it) } }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            })
            addView(row().apply {
                setPadding(dp(12), 0, dp(6), 0)
                addView(priorityAction(item.priority) { selected -> updateTodo(item, item.copy(priority = selected)) })
                item.group?.let { group ->
                    addView(label(group, 13f, Palette.muted))
                    addView(iconAction(LedgerIcon.CLOSE, "移出分组 $group", false) { moveTodoToGroup(item, null) })
                }
            })
            divider(this, 43)
            val schedule = listOfNotNull(item.date?.let { dayText(it, includeWeekday = true) },
                item.time?.format(CLOCK_FORMAT)).joinToString(" · ")
            addView(detailAction("日期与提醒", schedule.ifEmpty { "未安排" }, LedgerIcon.CALENDAR) {
                editSchedule(item)
            })
            divider(this, 43)
            addView(detailAction(if (item.notes.isEmpty()) "添加备注" else "备注", item.notes, LedgerIcon.NOTE, stacked = true) {
                editText(item, "备注", "添加备注", item.notes, 2000, multiline = true) { item.copy(notes = it) }
            })
            divider(this, 43)
            if (item.tags.isEmpty()) {
                addView(detailAction("添加标签", "", LedgerIcon.TAG) { editTags(item) })
            } else {
                addView(row().apply {
                    setPadding(dp(13), dp(3), dp(4), dp(3))
                    addView(IconView(context, LedgerIcon.TAG, Palette.accent), LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
                    addView(tagStrip(item.tags) { browse(BrowseFilter(BrowseMode.TAG, tag = it)) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(iconAction(LedgerIcon.PENCIL, "编辑标签", false) { editTags(item) })
                })
            }
        })

        if (children.isNotEmpty() || canAddStep) {
            body.space(14)
            body.addView(row().apply {
                setPadding(dp(8), 0, dp(3), 0)
                addView(label("子待办", 17f, Palette.ink, true).asHeading(), LinearLayout.LayoutParams(0, -2, 1f))
                if (children.isNotEmpty()) {
                    addView(label("${children.count(TodoItem::completed)}/${children.size}", 12f, Palette.muted).apply {
                        useFixedWidthNumbers()
                    })
                }
                if (canAddStep) addView(iconAction(LedgerIcon.ADD, "添加子待办", false) {
                    if (addingStepFor != item.id) {
                        clearStepEditor()
                        addingStepFor = item.id
                        focusStepEditor = true
                        redraw()
                    }
                })
            })
        }
        if (children.isNotEmpty()) body.addView(taskList(children, showDates = true))
        if (canAddStep && addingStepFor == item.id) body.addView(stepEditor(item))
    }

    private fun clearStepEditor() {
        addingStepFor = null
        stepDraft = ""
        focusStepEditor = false
    }

    private fun stepEditor(parent: TodoItem) = with(activity) {
        val field = textField("添加一步", TodoItem.TITLE_LIMIT).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(stepDraft)
            setSelection(length())
            onTextChanged { stepDraft = text.toString() }
        }
        val keyboard = getSystemService(InputMethodManager::class.java)
        fun close() {
            keyboard?.hideSoftInputFromWindow(field.windowToken, 0)
            clearStepEditor()
            redraw()
        }
        fun add() {
            val title = field.text.toString().trim()
            if (title.isEmpty()) { field.error = "请输入事项"; return }
            val current = items.orEmpty()
            val child = TodoItem(title = title, parentId = parent.id)
            val restored = reopenTodo(current, parent)
            val originals = current.filter { it.id in restored }.associateBy(TodoItem::id)
            change(restored + (child.id to child), originals = originals) { error ->
                if (error == null) { clearUndo(); close() } else notice(error)
            }
        }
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { add(); true } else false
        }
        row().apply {
            addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            addView(iconAction(LedgerIcon.CHECK, "保存子待办", false) { add() })
            addView(iconAction(LedgerIcon.CLOSE, "取消添加子待办", false) { close() })
            if (focusStepEditor) {
                focusStepEditor = false
                field.post {
                    if (field.isAttachedToWindow) {
                        field.requestFocus()
                        keyboard?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }
        }
    }

    fun deleteDetail() {
        val item = currentDetail() ?: return
        val previous = todoSubtree(items.orEmpty(), item)
        fun remove() {
            val deleted = previous.associate { it.id to null }
            change(deleted) { error ->
                if (error != null) notice(error) else {
                    offerUndo("已删除", previous)
                    while (details.lastOrNull()?.id in deleted) details.removeLast()
                    navigateDetails(details.isNotEmpty())
                }
            }
        }
        if (previous.size == 1) remove() else {
            show(AlertDialog.Builder(activity).setTitle("删除待办？")
                .setMessage("将同时删除 ${previous.size - 1} 项子待办。")
                .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> remove() }.create())
        }
    }

    private fun detailAction(title: String, value: String, icon: LedgerIcon, stacked: Boolean = false,
        action: () -> Unit,
    ) = with(activity) {
        if (!stacked) return@with settingRow(title, label(value, 13f, Palette.muted), icon, action)
        row().apply {
            minimumHeight = dp(52)
            gravity = Gravity.TOP
            setPadding(dp(13), dp(11), dp(13), dp(11))
            background = actionSurface(Color.TRANSPARENT, 0)
            addView(IconView(context, icon, Palette.accent), LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(column().apply {
                addView(label(title, 14f, Palette.ink, true))
                if (value.isNotEmpty()) addView(label(value, 13f, Palette.muted))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10); marginEnd = dp(6) })
            addView(IconView(context, LedgerIcon.RIGHT, Palette.muted), LinearLayout.LayoutParams(dp(14), dp(14)))
            asButton(action)
        }
    }

    private fun tagStrip(tags: List<String>, remove: Boolean = false, select: (String) -> Unit) = with(activity) {
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row().apply {
                tags.forEach { tag ->
                    addView(button(if (remove) "#$tag  ×" else "#$tag") { select(tag) }.apply {
                        setSingleLine()
                        maxWidth = dp(180)
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(Palette.accent)
                        background = actionSurface(Palette.soft, 4)
                        if (remove) contentDescription = "移除标签 $tag"
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                }
            })
        }
    }

    private fun editTags(item: TodoItem) = editTagSelection(TagSelection(item.tags)) { selection, done ->
        change(mapOf(item.id to item.copy(tags = selection.tags)), selection.created, mapOf(item.id to item)) { error ->
            done(error)
            if (error == null) { clearUndo(); redraw() }
        }
    }

    private fun tagOption(name: String, selected: Boolean, icon: LedgerIcon, action: () -> Unit) = with(activity) {
        row().apply {
            setPadding(dp(10), 0, dp(10), 0)
            minimumHeight = dp(48)
            background = actionSurface(Color.TRANSPARENT, 0)
            addView(IconView(context, icon, if (selected) Palette.accent else Palette.muted), LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(label(name, 14f, if (selected) Palette.accent else Palette.ink, selected),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(9) })
            isSelected = selected
            asButton(action)
        }
    }

    private fun editTagSelection(initial: TagSelection, nested: Boolean = false,
        apply: (TagSelection, (String?) -> Unit) -> Unit,
    ) = with(activity) {
        val dialog = Dialog(this)
        val catalog = distinctTodoTags(knownTags + initial.created + initial.tags).associateByTo(linkedMapOf(), ::todoTagKey)
        val selected = initial.tags.mapTo(linkedSetOf(), ::todoTagKey)
        val created = initial.created.toMutableList()
        val query = textField("查找或新建标签", 500).apply { imeOptions = EditorInfo.IME_ACTION_DONE }
        val choices = column()
        val selectedTags = column()
        val body = sheetBody(dialog, "选择标签") {
            addView(button("保存", primary = true) {
                apply(TagSelection(selected.mapNotNull(catalog::get), created.toList())) { error ->
                    if (error == null) dialog.dismiss() else notice(error)
                }
            })
        }
        body.addView(query)
        body.space(5)
        body.addView(selectedTags)
        body.addView(choices)

        fun addTypedTags() {
            todoTags(query.text.toString()).forEach { tag ->
                val key = todoTagKey(tag)
                if (key !in catalog) {
                    catalog[key] = tag
                    created.add(tag)
                }
                selected.add(key)
            }
            query.text.clear()
        }

        fun update() {
            val requested = todoTags(query.text.toString())
            val filter = requested.singleOrNull()?.let(::todoTagKey).orEmpty()
            selectedTags.removeAllViews()
            val active = selected.mapNotNull(catalog::get)
            if (active.isNotEmpty()) selectedTags.addView(tagStrip(active, remove = true) { tag -> selected.remove(todoTagKey(tag)); update() })
            choices.removeAllViews()
            catalog.entries.sortedBy { it.key }.filter { filter in it.key }.forEach { (key, tag) ->
                val checked = key in selected
                choices.addView(tagOption("#$tag", checked, if (checked) LedgerIcon.CHECKED else LedgerIcon.CHECKBOX) {
                    if (!selected.add(key)) selected.remove(key)
                    update()
                })
            }
            val unmatched = requested.filter { todoTagKey(it) !in catalog }
            if (unmatched.isNotEmpty()) {
                val action = if (requested.size == 1) "新建 #${requested.single()}" else "添加 ${requested.size} 个标签"
                choices.addView(tagOption(action, false, LedgerIcon.ADD, ::addTypedTags))
            }
        }
        query.onTextChanged(::update)
        query.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                addTypedTags()
                true
            }
        }
        update()
        val keyboard = catalog.isEmpty()
        if (keyboard) query.requestFocus() else body.requestFocus()
        openSheet(dialog, body, keyboard = keyboard, nested = nested)
    }

    private fun pickSearchTag(selected: String?, apply: (String?) -> Unit) = with(activity) {
        val dialog = Dialog(this)
        val body = sheetBody(dialog, "按标签筛选")
        val query = textField("搜索标签", 100)
        val choices = column()
        body.addView(query)
        body.space(5)
        body.addView(tagOption("全部标签", selected == null, LedgerIcon.LIST) { dialog.dismiss(); apply(null) })
        body.addView(choices)
        fun update() {
            val key = todoTagKey(query.text.toString().trimStart().trimStart('#', '＃'))
            val matches = knownTags.filter { key in todoTagKey(it) }.sortedBy(::todoTagKey)
            choices.removeAllViews()
            matches.forEach { tag ->
                val checked = selected?.let(::todoTagKey) == todoTagKey(tag)
                choices.addView(tagOption("#$tag", checked, if (checked) LedgerIcon.CHECKED else LedgerIcon.TAG) {
                    dialog.dismiss()
                    apply(tag)
                })
            }
            if (matches.isEmpty()) choices.addView(emptyMessage(if (key.isEmpty()) "暂无标签" else "没有符合条件的标签"))
        }
        query.onTextChanged(::update)
        update()
        body.requestFocus()
        openSheet(dialog, body, keyboard = false, nested = true)
    }

    private fun editText(original: TodoItem, title: String, hint: String, value: String, limit: Int, multiline: Boolean = false,
        update: (String) -> TodoItem,
    ) = with(activity) {
        val dialog = Dialog(this)
        val body = sheetBody(dialog, title)
        val input = textField(hint, limit).apply {
            if (multiline) {
                setSingleLine(false)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 3
                maxLines = 7
                gravity = Gravity.TOP or Gravity.START
            }
            setText(value)
            setSelection(length())
        }
        body.addView(input)
        body.space(10)
        body.addView(button("保存", primary = true) {
            val revised = update(input.text.toString().trim())
            if (revised.title.isBlank()) {
                input.error = "请输入事项"
                return@button
            }
            save(original, revised) { error ->
                if (error != null) notice(error) else {
                    clearUndo()
                    dialog.dismiss()
                    redraw()
                }
            }
        })
        input.requestFocus()
        openSheet(dialog, body, keyboard = true)
    }

    private fun sameGroup(left: String?, right: String?) = left?.let(::todoTagKey) == right?.let(::todoTagKey)

    private fun groupDrops(pane: ScrollView, headers: List<Pair<String, View>>) {
        if (headers.isEmpty()) return
        var hovered: Pair<String, View>? = null
        var point = 0f to 0f
        val origin = IntArray(2)
        val position = IntArray(2)
        var dragged: TodoItem? = null
        fun hover(next: Pair<String, View>?) {
            if (next == hovered) return
            hovered?.second?.background = sectionHeadingBackground()
            hovered = next
            next?.second?.background = sectionHeadingBackground(highlighted = true)
        }
        fun refreshTarget() {
            pane.getLocationOnScreen(origin)
            val x = point.first + origin[0]
            val y = point.second + origin[1]
            hover(headers.firstOrNull { (name, header) ->
                header.getLocationOnScreen(position)
                !sameGroup(name, dragged?.group) && x >= position[0] && x < position[0] + header.width &&
                    y >= position[1] && y < position[1] + header.height
            })
        }
        val autoScroll = object : Runnable {
            override fun run() {
                if (dragged == null || !pane.isAttachedToWindow) return
                val delta = when {
                    point.second < activity.dp(44) -> -activity.dp(10)
                    point.second > pane.height - activity.dp(44) -> activity.dp(10)
                    else -> 0
                }
                val before = pane.scrollY
                if (delta != 0) pane.scrollBy(0, delta)
                if (before != pane.scrollY) {
                    refreshTarget()
                    pane.postDelayed(this, 24)
                }
            }
        }
        pane.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    val id = event.localState as? String
                    dragged = items?.firstOrNull { it.id == id }
                    dragged != null
                }
                DragEvent.ACTION_DRAG_LOCATION -> {
                    point = event.x to event.y
                    refreshTarget()
                    pane.removeCallbacks(autoScroll)
                    pane.post(autoScroll)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    point = event.x to event.y
                    refreshTarget()
                    val item = dragged
                    val target = hovered
                    if (item != null && target != null) moveTodoToGroup(item, target.first)
                    item != null && target != null
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                    pane.removeCallbacks(autoScroll)
                    hover(null)
                    if (event.action == DragEvent.ACTION_DRAG_ENDED) dragged = null
                    true
                }
                else -> true
            }
        }
    }

    private fun moveTodoToGroup(item: TodoItem, group: String?) {
        if (sameGroup(item.group, group)) return
        save(item, item.copy(group = group)) { error ->
            if (error == null) {
                if (group != null) collapsedGroups.remove(todoTagKey(group))
                offerUndo(if (group == null) "已移出分组" else "已移到$group", listOf(item))
                redraw()
            } else notice(error)
        }
    }

    private fun addGroup() = with(activity) {
        val dialog = Dialog(this)
        val body = sheetBody(dialog, "新建分组")
        val input = textField("分组名称", TODO_GROUP_LIMIT)
        fun add() {
            val name = input.text.toString().trim()
            if (name.isEmpty() || knownGroups.any { sameGroup(name, it) }) {
                input.error = if (name.isEmpty()) "请输入分组名称" else "已有同名分组"
                return
            }
            change(emptyMap(), newGroups = listOf(name)) { error ->
                if (error == null) {
                    dialog.dismiss()
                    redraw()
                } else notice(error)
            }
        }
        input.imeOptions = EditorInfo.IME_ACTION_DONE
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { add(); true } else false
        }
        body.addView(input)
        body.addView(iconAction(LedgerIcon.CHECK, "保存分组", false) { add() })
        input.requestFocus()
        openSheet(dialog, body, keyboard = true)
    }

    private fun groupIconPicker(group: String, current: TodoGroupIcon) = with(activity) {
        val dialog = Dialog(this)
        val body = sheetBody(dialog, "分组图标")
        TodoGroupIcon.entries.chunked(5).forEach { icons ->
            body.addView(row().apply {
                icons.forEach { icon ->
                    addView(iconAction(LedgerIcon.valueOf(icon.name), icon.title, false, filled = icon == current) {
                        if (icon == current) dialog.dismiss() else {
                            change(emptyMap(), groupIcon = todoTagKey(group) to icon) { error ->
                                if (error == null) {
                                    dialog.dismiss()
                                    redraw()
                                } else notice(error)
                            }
                        }
                    }.apply {
                        isSelected = icon == current
                        tooltipText = icon.title
                    }, LinearLayout.LayoutParams(0, dp(48), 1f))
                }
            })
        }
        openSheet(dialog, body, keyboard = false)
    }

    private fun updateTodo(item: TodoItem, updated: TodoItem) {
        if (item == updated) return
        save(item, updated) { error ->
            if (error == null) {
                clearUndo()
                redraw()
            } else notice(error)
        }
    }

    private fun priorityColor(priority: TodoPriority?): Int = when (priority) {
        TodoPriority.HIGH -> if (Palette.night) 0xFFFF8189.toInt() else 0xFFB42737.toInt()
        TodoPriority.MEDIUM -> if (Palette.night) 0xFFF1C86F.toInt() else 0xFF916200.toInt()
        TodoPriority.LOW -> Palette.green
        null -> Palette.muted
    }

    private fun priorityAction(priority: TodoPriority?, select: (TodoPriority?) -> Unit) = with(activity) {
        row().apply {
            val anchor = this
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            background = actionSurface(Color.TRANSPARENT, 8)
            contentDescription = "优先级，${priority?.title ?: "无"}"
            tooltipText = contentDescription
            addView(IconView(context, LedgerIcon.FLAG, priorityColor(priority)), LinearLayout.LayoutParams(dp(20), dp(20)))
            asButton {
                PopupMenu(this@with, anchor).apply {
                    val levels = TodoPriority.entries + listOf(null)
                    levels.forEachIndexed { index, level ->
                        val title = level?.let { "${it.title}优先级" } ?: "无优先级"
                        val marked = SpannableString(title).apply {
                            setSpan(ForegroundColorSpan(priorityColor(level)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        menu.add(0, index + 1, index, marked)
                    }
                    menu.setGroupCheckable(0, true, true)
                    menu.findItem(levels.indexOf(priority) + 1).isChecked = true
                    setOnMenuItemClickListener { select(levels[it.itemId - 1]); true }
                    show()
                }
            }
        }
    }

    private fun taskTitle(item: TodoItem, size: Float, bold: Boolean = false, muted: Boolean = false) =
        activity.label(item.title, size, if (item.completed || muted) Palette.muted else Palette.ink, bold).apply {
            if (item.priority != null && item.title.isNotEmpty()) {
                val first = item.title.offsetByCodePoints(0, 1)
                text = SpannableString(item.title).apply {
                    setSpan(ForegroundColorSpan(priorityColor(item.priority)), 0, first, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (Build.VERSION.SDK_INT >= 30) stateDescription = "${item.priority.title}优先级"
            }
        }

    fun draw(body: LinearLayout, user: String, recognizing: Boolean) = with(activity) {
        body.setBackgroundColor(Palette.background)
        val current = items
        if (current == null || owner != user) {
            if (loadFailed && owner == user) {
                body.addView(label("暂时无法读取本机待办", 14f, Palette.amber))
                body.space(8)
                body.addView(button("重试") { enter(user); redraw() })
            } else {
                body.addView(label("正在读取待办…", 14f, Palette.muted))
                enter(user)
            }
            return@with
        }
        val today = LocalDate.now()
        if (today != shownDate) {
            expanded.clear()
            shownDate = today
        }
        val now = Instant.now()
        if (recognizing) {
            body.addView(row().apply {
                minimumHeight = dp(48)
                setPadding(dp(14), 0, dp(14), 0)
                addView(ProgressBar(context).apply {
                    indeterminateTintList = ColorStateList.valueOf(Palette.accent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                addView(label("识别中…", 14f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        }
        val grouped = groupTodos(current, today, now)
        val order = todoOrder(byPriority)
        val canDrag = knownGroups.isNotEmpty()
        val todayRows = if (grouped.today.isEmpty()) emptyMessage("今日无甚事。")
            else taskList(grouped.today.sortedWith(order), summary = true, canDrag = canDrag)
        section(body, Section.TODAY, grouped.today.size, true, todayRows, dayText(today, includeWeekday = true))
        val yesterday = today.minusDays(1)
        val (yesterdayTasks, olderTasks) = grouped.overdue.partition { it.date == yesterday }
        if (yesterdayTasks.isNotEmpty()) {
            section(body, Section.YESTERDAY, yesterdayTasks.size, true,
                taskList(yesterdayTasks.sortedWith(order), overdue = true, summary = true, canDrag = canDrag),
                dayText(yesterday, includeWeekday = true))
        }
        if (olderTasks.isNotEmpty()) {
            section(body, Section.OVERDUE, olderTasks.size, true,
                taskList(olderTasks.sortedWith(order), overdue = true, summary = true, canDrag = canDrag))
        }
        val upcoming = if (grouped.recentCount == 0) emptyMessage("暂无近期事项") else column().apply {
            if (byPriority) {
                val tasks = (grouped.upcoming.values.flatten() + grouped.undated).sortedWith(order)
                fillRows(this, tasks, compact = true, showDates = true, summary = true, canDrag = canDrag)
            } else {
                grouped.upcoming.forEach { (date, dayTasks) ->
                    val caption = dayText(date, includeWeekday = true)
                    bucket(this, if (date == today.plusDays(1)) "明天" else caption, caption.takeIf { date == today.plusDays(1) }, dayTasks)
                }
                if (grouped.undated.isNotEmpty()) {
                    if (grouped.upcoming.isNotEmpty()) {
                        space(6)
                        divider(this, 43)
                    }
                    fillRows(this, grouped.undated, compact = true, summary = true, canDrag = canDrag)
                }
            }
            space(3)
        }
        section(body, Section.RECENT, grouped.recentCount, grouped.recentOpenByDefault, upcoming)
        val visible = todosOutsideHistory(current, now)
        val byId = visible.associateBy(TodoItem::id)
        val groupHeaders = knownGroups.map { name ->
            val key = todoTagKey(name)
            val icon = snapshot?.groupIcons?.get(key) ?: TodoGroupIcon.CALENDAR
            val tasks = visible.filter { item ->
                val parent = byId[item.parentId]
                sameGroup(item.group, name) &&
                    (!item.completed || parent?.completed == false) &&
                    (item.date != null || parent == null || parent.completed || !sameGroup(parent.group, name))
            }.sortedWith(order)
            body.space(14)
            val content = if (tasks.isEmpty()) emptyMessage("暂无待办")
                else taskList(tasks, showDates = true, summary = true, canDrag = true)
            val header = sectionHeader(body, name, tasks.size, key !in collapsedGroups, content,
                icon = LedgerIcon.valueOf(icon.name), customizeIcon = { groupIconPicker(name, icon) }) { open ->
                if (open) collapsedGroups.remove(key) else collapsedGroups.add(key)
            }
            name to header
        }
        if (grouped.recentlyCompleted.isNotEmpty()) {
            section(body, Section.RECENTLY_COMPLETED, grouped.recentlyCompleted.size, true,
                taskList(grouped.recentlyCompleted, summary = true, completionDates = true))
        }
        (body.parent as? ScrollView)?.let { groupDrops(it, groupHeaders) }
    }

    private fun section(body: LinearLayout, section: Section, count: Int, defaultOpen: Boolean, content: View,
        caption: String? = null,
    ) {
        val today = section == Section.TODAY
        if (!today) body.space(14)
        sectionHeader(body, section.title, count, expanded[section] ?: defaultOpen, content, section.icon, caption,
            today, section == Section.OVERDUE || section == Section.YESTERDAY) { expanded[section] = it }
    }

    private fun sectionHeader(body: LinearLayout, title: String, count: Int, initialOpen: Boolean, content: View,
        icon: LedgerIcon, caption: String? = null, today: Boolean = false, overdue: Boolean = false,
        customizeIcon: (() -> Unit)? = null, toggle: (Boolean) -> Unit,
    ) = with(activity) {
        var open = initialOpen
        val caret = IconView(this, LedgerIcon.DOWN, Palette.muted)
        val header = row().apply {
            minimumHeight = dp(46)
            setPadding(dp(4), 0, dp(8), 0)
            background = sectionHeadingBackground()
            val lead = if (customizeIcon != null) {
                iconAction(icon, "更换 $title 的图标", false, action = customizeIcon).apply { tooltipText = contentDescription }
            } else FrameLayout(context).apply {
                addView(IconView(context, icon, if (today || overdue) Palette.accent else Palette.ink),
                    FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            }
            addView(lead, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(row().apply {
                addView(label(title, if (today) 18f else 16f, Palette.ink, true).asHeading().apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                })
                caption?.let {
                    addView(label(it, 12f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(7) })
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (!today || count > 0) {
                addView(label("$count 项", 12f, if (overdue) Palette.amber else Palette.muted)
                    .apply { useFixedWidthNumbers() })
            }
            addView(caret, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(6) })
        }
        fun showState() {
            content.visibility = if (open) View.VISIBLE else View.GONE
            caret.rotation = if (open) 180f else 0f
            header.contentDescription = listOfNotNull(title, caption, "$count 项", if (open) "折叠" else "展开").joinToString("，")
        }
        header.asButton { open = !open; toggle(open); showState() }
        showState()
        body.addView(header)
        body.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        header
    }

    private fun sectionHeadingBackground(highlighted: Boolean = false) =
        activity.actionSurface(if (highlighted) Palette.heroHighlight else Palette.soft, 6)

    private fun emptyMessage(text: String) = with(activity) {
        label(text, 14f, Palette.muted).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(62)
        }
    }

    private fun bucket(container: LinearLayout, title: String, subtitle: String?, values: List<TodoItem>) = with(activity) {
        if (container.childCount > 0) container.space(8)
        container.addView(row().apply {
            setPadding(dp(4), dp(6), dp(8), 0)
            addView(label(title, 13f, Palette.muted, true).asHeading())
            subtitle?.let {
                addView(label(it, 11f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(7) })
            }
        })
        fillRows(container, values, compact = true, summary = true, canDrag = knownGroups.isNotEmpty())
    }

    private fun taskList(values: List<TodoItem>, overdue: Boolean = false, showDates: Boolean = false,
        summary: Boolean = false, completionDates: Boolean = false, canDrag: Boolean = false,
    ) = activity.column().apply {
        fillRows(this, values, overdue, showDates = showDates, summary = summary, completionDates = completionDates, canDrag = canDrag)
    }

    private fun divider(container: LinearLayout, start: Int) = with(activity) {
        container.addView(View(this).apply { setBackgroundColor(Palette.line) }, LinearLayout.LayoutParams(-1, dp(1)).apply {
            marginStart = dp(start)
            marginEnd = dp(if (start == 0) 0 else 13)
        })
    }

    private fun fillRows(container: LinearLayout, values: List<TodoItem>, overdue: Boolean = false, compact: Boolean = false,
        browseMode: BrowseMode? = null, showDates: Boolean = false, summary: Boolean = false, completionDates: Boolean = false,
        canDrag: Boolean = false,
        openItem: (TodoItem) -> Unit = { openDetails(it) }, afterChange: () -> Unit = {},
    ): Unit = with(activity) {
        val current = items.orEmpty()
        val byId = current.associateBy(TodoItem::id)
        val childrenByParent = if (summary) current.groupBy(TodoItem::parentId) else emptyMap()
        val listedIds = values.mapTo(mutableSetOf(), TodoItem::id)
        val rows = if (browseMode == BrowseMode.COMPLETED) {
            todoListRows(current, values)
        } else values.map { TodoListRow(it) }
        rows.forEachIndexed { index, (item, depth, contextOnly) ->
            val children = childrenByParent[item.id].orEmpty()
            val steps = children.filter { child ->
                child.date == null && (child.group == null || sameGroup(child.group, item.group)) &&
                    child.id !in listedIds
            }
            val indent = depth.coerceAtMost(4) * 14
            if (index > 0) divider(container, 48 + indent)
            container.addView(row().apply {
                minimumHeight = dp(if (compact) 48 else 53)
                setPadding(dp(2 + indent), 0, dp(9), 0)
                if (contextOnly) {
                    addView(FrameLayout(context).apply {
                        addView(IconView(context, LedgerIcon.LIST, Palette.muted),
                            FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                    }, LinearLayout.LayoutParams(dp(46), dp(48)))
                } else {
                    addView(completionAction(item, afterChange), LinearLayout.LayoutParams(dp(46), dp(48)))
                }
                addView(row().apply {
                    minimumHeight = dp(48)
                    background = actionSurface(Color.TRANSPARENT, 0)
                    setPadding(0, dp(7), dp(3), dp(7))
                    addView(column().apply {
                        addView(taskTitle(item, 15f, muted = contextOnly).apply {
                            if (item.completed && !contextOnly) paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                        })
                        if (summary && item.date != null) byId[item.parentId]?.let { parent ->
                            addView(label(parent.title, 11f, Palette.muted).apply {
                                setSingleLine()
                                ellipsize = TextUtils.TruncateAt.END
                            })
                        }
                        if (item.tags.isNotEmpty() && !contextOnly) {
                            addView(label(item.tags.joinToString("  ") { "#$it" }, 11f, Palette.accent).apply {
                                setSingleLine()
                                ellipsize = TextUtils.TruncateAt.END
                            })
                        }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    if (!contextOnly && completionDates) {
                        item.completedAt?.atZone(ZoneId.systemDefault())?.toLocalDate()?.let { date ->
                            addView(label(dayText(date), 12f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                        }
                    } else if (!contextOnly && showDates) {
                        item.date?.let { date ->
                            val caption = listOfNotNull(dayText(date), item.time?.format(CLOCK_FORMAT)).joinToString(" ")
                            addView(label(caption, 12f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                        }
                    } else if (!contextOnly && browseMode != null) {
                        val caption = if (item.completed && browseMode != BrowseMode.COMPLETED) "已完成"
                            else item.date?.let { dayText(it) } ?: "子待办".takeIf { item.parentId != null }
                        caption?.let {
                            addView(label(it, 12f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                        }
                    } else if (!contextOnly && !overdue && !item.completed && item.time != null) {
                        addView(IconView(context, LedgerIcon.CLOCK, Palette.muted), LinearLayout.LayoutParams(dp(14), dp(14))
                            .apply { marginStart = dp(8); marginEnd = dp(4) })
                        addView(label(item.time.format(CLOCK_FORMAT), 12f, Palette.muted).apply { useFixedWidthNumbers() })
                    }
                    asButton { openItem(item) }
                    if (canDrag && !item.completed) setOnLongClickListener {
                        startDragAndDrop(ClipData.newPlainText("", item.id), View.DragShadowBuilder(this), item.id, 0)
                    }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (children.isNotEmpty()) {
                    val progress = "${children.count(TodoItem::completed)}/${children.size}"
                    addView(row().apply {
                        gravity = Gravity.CENTER
                        minimumHeight = dp(48)
                        minimumWidth = dp(48)
                        setPadding(dp(6), 0, dp(6), 0)
                        background = actionSurface(Color.TRANSPARENT, 8)
                        addView(IconView(context, LedgerIcon.LIST, Palette.muted), LinearLayout.LayoutParams(dp(14), dp(14)))
                        addView(label(progress, 12f, Palette.muted).apply { useFixedWidthNumbers() },
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
                        contentDescription = "${item.title}，子项 $progress，" +
                            if (steps.isEmpty()) "查看详情" else if (item.id in expandedSteps) "收起" else "展开"
                        asButton {
                            if (steps.isEmpty()) openItem(item) else {
                                if (!expandedSteps.add(item.id)) expandedSteps.remove(item.id)
                                if (browseMode == null) redraw() else afterChange()
                            }
                        }
                    })
                }
                if (!contextOnly && overdue && !item.completed && item.date != null && item.date < LocalDate.now()) {
                    val date = dayText(item.date)
                    addView(row().apply {
                        minimumHeight = dp(48)
                        setPadding(dp(7), 0, dp(3), 0)
                        background = actionSurface(Color.TRANSPARENT, 0)
                        addView(label(date, 12f, Palette.amber).apply { useFixedWidthNumbers() })
                        addView(IconView(context, LedgerIcon.PENCIL, Palette.amber), LinearLayout.LayoutParams(dp(14), dp(14))
                            .apply { marginStart = dp(4) })
                        contentDescription = "调整 ${item.title} 的日期，原日期 $date"
                        asButton { editSchedule(item) }
                    })
                }
            })
            if (item.id in expandedSteps && steps.isNotEmpty()) {
                container.addView(column().apply {
                    setPadding(dp(18), 0, 0, 0)
                    fillRows(this, steps.sortedWith(todoOrder(byPriority)), compact = true,
                        openItem = openItem, afterChange = afterChange, canDrag = canDrag)
                })
            }
        }
    }

    private fun completionAction(item: TodoItem, afterChange: () -> Unit = {}) = with(activity) {
        val icon = if (item.completed) LedgerIcon.CHECKED else LedgerIcon.CHECKBOX
        val title = if (item.completed) "恢复 ${item.title}" else "完成 ${item.title}"
        iconAction(icon, title, false) { toggleComplete(item, afterChange) }
    }

    fun undoBar(): View? = undo?.let { (text, action) ->
        with(activity) {
            row().apply {
                setPadding(dp(13), 0, dp(3), 0)
                background = rectangle(Palette.primary, 13)
                addView(label(text, 14f, Palette.onPrimary), LinearLayout.LayoutParams(0, -2, 1f))
                addView(button("撤销", primary = true, action = action).apply { setTextColor(Palette.onDark) })
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
        }
    }

    private fun clearUndo() {
        undo = null
        handler.removeCallbacks(expireUndo)
    }

    private fun offerUndo(text: String, previous: List<TodoItem>) {
        clearUndo()
        val changes = previous.associateBy(TodoItem::id)
        val originals = items.orEmpty().filter { it.id in changes }.associateBy(TodoItem::id)
        undo = text to {
            change(changes, originals = originals) { error ->
                if (error == null) { clearUndo(); redraw() } else notice(error)
            }
        }
        handler.postDelayed(expireUndo, 6000)
    }

    private fun pickSchedule(initial: TodoSchedule, nested: Boolean,
        commit: (TodoSchedule, (String?) -> Unit) -> Unit,
    ) = with(activity) {
        val dialog = Dialog(this)
        val picker = TodoSchedulePicker(this, initial)
        val errorView = label("", 13f, Palette.amber).apply { visibility = View.GONE }
        val body = sheetBody(dialog, "日期与提醒", leadingClose = true) {
            addView(iconAction(LedgerIcon.CHECK, "完成日期与提醒设置", false, filled = true) {
                if (saving) return@iconAction
                val selection = picker.selection() ?: return@iconAction
                dialog.setCancelable(false)
                commit(selection) { error ->
                    if (error == null) dialog.dismiss() else {
                        dialog.setCancelable(true)
                        errorView.text = error
                        errorView.visibility = View.VISIBLE
                    }
                }
            })
        }
        body.addView(picker.view)
        body.addView(errorView)
        body.requestFocus()
        openSheet(dialog, body, keyboard = false, nested = nested)
    }

    private fun editSchedule(item: TodoItem) {
        pickSchedule(TodoSchedule(item.date, item.time), nested = false) { selection, done ->
            if (selection.date == item.date && selection.time == item.time) {
                done(null)
            } else {
                val updated = item.copy(date = selection.date, time = selection.time)
                save(item, updated) { error ->
                    done(error)
                    if (error == null) {
                        val today = LocalDate.now()
                        offerUndo(when {
                            updated.date == item.date -> "已调整提醒"
                            updated.date == today -> "已安排到今天"
                            updated.date == today.plusDays(1) -> "已安排到明天"
                            updated.date == null && item.parentId == null && item.group == null -> "已移到近期"
                            updated.date == null -> "已取消日期"
                            else -> "已调整日期"
                        }, listOf(item))
                        redraw()
                        checkReminderPermission(updated)
                    }
                }
            }
        }
    }

    fun edit(draft: TodoItem? = null) = with(activity) {
        if (items == null) { notice("待办尚未加载"); return@with }
        val dialog = Dialog(this)
        val initial = draft ?: TodoItem(title = "")
        var schedule = TodoSchedule(initial.date, initial.time)
        var labels = TagSelection(initial.tags)
        var priority = initial.priority
        val input = textField("事项", TodoItem.TITLE_LIMIT).apply {
            setText(initial.title)
            setSelection(length())
        }
        val errorView = label("", 13f, Palette.amber).apply { visibility = View.GONE }
        val body = sheetBody(dialog, "新增待办")
        body.addView(input)
        body.space(10)
        val scheduleSummary = label("", 14f, Palette.muted)
        fun showSchedule() {
            scheduleSummary.text = listOfNotNull(
                schedule.date?.let { dayText(it) }, schedule.time?.format(CLOCK_FORMAT),
            ).joinToString(" · ")
        }
        showSchedule()
        body.addView(settingRow("日期与提醒", scheduleSummary, LedgerIcon.CALENDAR) {
            pickSchedule(schedule, nested = true) { selection, done ->
                schedule = selection
                done(null)
                showSchedule()
            }
        })
        val tagSummary = label("", 14f, Palette.muted)
        fun showTags() { tagSummary.text = labels.tags.joinToString("  ") { "#$it" }.ifEmpty { "选择标签" } }
        showTags()
        divider(body, 43)
        body.addView(settingRow("标签", tagSummary, LedgerIcon.TAG) {
            editTagSelection(labels, nested = true) { selection, done ->
                labels = selection
                done(null)
                showTags()
            }
        }.apply { contentDescription = "选择标签" })
        divider(body, 43)
        val priorityRow = row().apply { setPadding(dp(12), 0, 0, 0) }
        fun showPriority() {
            priorityRow.removeAllViews()
            priorityRow.addView(priorityAction(priority) { level -> priority = level; showPriority() })
            initial.group?.let { priorityRow.addView(label(it, 13f, Palette.muted)) }
        }
        showPriority()
        body.addView(priorityRow)
        body.space(10)
        body.addView(errorView)
        lateinit var save: TextView
        save = button("保存", primary = true) {
            val title = input.text.toString().trim()
            if (title.isBlank()) {
                input.error = "请输入事项"
                input.requestFocus()
                return@button
            }
            val revised = initial.copy(title = title, date = schedule.date,
                time = schedule.time.takeIf { schedule.date != null }, tags = labels.tags, priority = priority)
            save.isEnabled = false
            dialog.setCancelable(false)
            change(mapOf(revised.id to revised), labels.created) { error ->
                save.isEnabled = true
                dialog.setCancelable(true)
                if (error != null) {
                    errorView.text = error
                    errorView.visibility = View.VISIBLE
                } else {
                    clearUndo()
                    dialog.dismiss()
                    redraw()
                    notice("已新增待办")
                    checkReminderPermission(revised)
                }
            }
        }
        body.addView(save)
        if (draft == null) input.requestFocus() else body.requestFocus()
        openSheet(dialog, body, keyboard = draft == null)
    }

    private fun checkReminderPermission(item: TodoItem) = with(activity) {
        val reminder = item.time?.let { item.date?.atTime(it) }
        if (reminder != null && reminder.isAfter(LocalDateTime.now()) && !item.completed && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotificationPermission()
        }
    }

    fun browse(mode: BrowseMode) = browse(BrowseFilter(mode))

    private fun browse(filter: BrowseFilter) = with(activity) {
        if (items == null) { notice("待办尚未加载"); return@with }
        val mode = filter.mode
        val search = mode == BrowseMode.SEARCH
        val dialog = Dialog(this)
        val body = sheetBody(dialog, if (mode == BrowseMode.TAG) "#${filter.tag.orEmpty()}" else mode.title) {
            if (mode == BrowseMode.ALL) addView(iconAction(LedgerIcon.ADD, "新建分组", false) {
                dialog.dismiss()
                addGroup()
            }.apply { tooltipText = contentDescription })
        }
        val input = textField("搜索标题、备注或 #标签", TodoItem.TITLE_LIMIT).apply {
            if (search) setText(filter.query)
        }
        var selectedTag = filter.tag
        val filterRow = row()
        val activeTag = column()
        val sortChoices = row()
        if (mode == BrowseMode.ALL) body.addView(sortChoices)
        if (search) {
            filterRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            body.addView(filterRow)
            body.addView(activeTag)
        }
        body.space(7)
        val results = column()
        body.addView(results)
        fun update() {
            if (mode == BrowseMode.ALL) {
                sortChoices.removeAllViews()
                listOf(false to "按时间", true to "按优先级").forEach { (priority, title) ->
                    val selected = byPriority == priority
                    sortChoices.addView(button(title) {
                        byPriority = priority
                        getPreferences(Activity.MODE_PRIVATE).edit().putBoolean("todoSortByPriority", byPriority).apply()
                        update()
                        redraw()
                    }.apply {
                        isSelected = selected
                        setTextColor(if (selected) Palette.onPrimary else Palette.ink)
                        background = actionSurface(if (selected) Palette.primary else Color.TRANSPARENT, 8, lightInk = selected)
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
                }
            }
            val query = if (search) input.text.toString().trim() else ""
            val order = if (mode == BrowseMode.COMPLETED) compareByDescending(TodoItem::completedAt) else todoOrder(byPriority)
            val candidates = if (mode == BrowseMode.COMPLETED) items.orEmpty() else todosOutsideHistory(items.orEmpty(), Instant.now())
            val ids = candidates.mapTo(mutableSetOf(), TodoItem::id)
            val matching = candidates.filter { item ->
                when (mode) {
                    BrowseMode.ALL -> item.parentId !in ids || item.date != null || item.group != null
                    BrowseMode.COMPLETED -> item.completed
                    BrowseMode.SEARCH -> item.matchesTodoSearch(query, selectedTag)
                    BrowseMode.TAG -> item.matchesTodoSearch("", filter.tag)
                }
            }.sortedWith(order)
            if (search) {
                activeTag.removeAllViews()
                selectedTag?.let { tag ->
                    activeTag.space(5)
                    activeTag.addView(tagStrip(listOf(tag), remove = true) { selectedTag = null; update() })
                }
            }
            results.removeAllViews()
            if (matching.isEmpty()) {
                val emptyText = if (search && query.isEmpty() && selectedTag == null) BrowseMode.ALL.emptyText else mode.emptyText
                results.addView(emptyMessage(emptyText))
            } else {
                fillRows(results, matching, browseMode = mode, summary = mode == BrowseMode.ALL,
                    completionDates = mode == BrowseMode.COMPLETED,
                    openItem = {
                        dialog.dismiss()
                        openDetails(it, if (search) filter.copy(query = query, tag = selectedTag) else filter)
                    }, afterChange = ::update)
            }
        }
        if (search) {
            filterRow.addView(iconAction(LedgerIcon.TAG, "标签") {
                pickSearchTag(selectedTag) { tag -> selectedTag = tag; update() }
            }.apply {
                contentDescription = "按标签筛选"
                background = actionSurface(Color.TRANSPARENT, 0)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(7) })
            input.onTextChanged(::update)
            input.requestFocus()
            input.setSelection(input.length())
        }
        update()
        openSheet(dialog, body, keyboard = search)
    }

    private fun sheetBody(dialog: Dialog, title: String, leadingClose: Boolean = false,
        actions: LinearLayout.() -> Unit = {},
    ) = with(activity) {
        column().apply {
            setBackgroundColor(Palette.background)
            setPadding(dp(16), dp(5), dp(16), dp(14))
            isFocusableInTouchMode = true
            addView(row().apply {
                val close = iconAction(LedgerIcon.CLOSE, "关闭", false) { if (!saving) dialog.dismiss() }
                if (leadingClose) addView(close)
                addView(label(title, 20f, Palette.ink, true).asHeading(), LinearLayout.LayoutParams(0, -2, 1f))
                actions()
                if (!leadingClose) addView(close)
            })
            divider(this, 0)
            space(8)
        }
    }

    private fun openSheet(dialog: Dialog, body: LinearLayout, keyboard: Boolean, nested: Boolean = false) = with(activity) {
        dialog.setContentView(ScrollView(this).apply { addView(body); isVerticalScrollBarEnabled = false })
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(.35f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                if (keyboard) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        if (nested) dialog.show() else show(dialog)
        dialog.window?.setLayout(-1, -2)
    }

    private fun EditText.onTextChanged(action: () -> Unit) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = action()
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun textField(hintText: String, max: Int) = with(activity) {
        EditText(this).apply {
            hint = hintText
            isSingleLine = true
            applyAppTypography(16f)
            setTextColor(Palette.ink)
            setHintTextColor(Palette.muted)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            minHeight = dp(48)
            backgroundTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                intArrayOf(Palette.accent, Palette.line),
            )
            filters = arrayOf(InputFilter.LengthFilter(max))
        }
    }

    private fun settingRow(title: String, value: TextView, icon: LedgerIcon, click: () -> Unit) = with(activity) {
        row().apply {
            background = actionSurface(Color.TRANSPARENT, 0)
            minimumHeight = dp(52)
            setPadding(dp(13), dp(6), dp(10), dp(6))
            addView(IconView(context, icon, Palette.accent), LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(label(title, 14f, Palette.ink), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            addView(value.apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10); marginEnd = dp(7) })
            addView(IconView(context, LedgerIcon.RIGHT, Palette.muted), LinearLayout.LayoutParams(dp(14), dp(14)))
            asButton(click)
        }
    }

    private fun dayText(date: LocalDate, includeWeekday: Boolean = false): String {
        val pattern = (if (date.year == LocalDate.now().year) "M月d日" else "yyyy年M月d日") + if (includeWeekday) " EEE" else ""
        return date.format(DateTimeFormatter.ofPattern(pattern, Locale.SIMPLIFIED_CHINESE))
    }

    private companion object { val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm") }
}
