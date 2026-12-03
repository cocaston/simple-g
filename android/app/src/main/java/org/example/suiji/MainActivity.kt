package org.example.suiji

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

class MainActivity : Activity() {
    private lateinit var repository: LedgerRepository
    private val executor = Executors.newSingleThreadExecutor()
    private val speechWorker = Executors.newSingleThreadExecutor()
    private val draftWorker = Executors.newSingleThreadExecutor()
    private val modelWorker = Executors.newSingleThreadExecutor()
    private lateinit var ledgerModel: LedgerModel
    private val modelPreferences by lazy { getSharedPreferences("offline_model", MODE_PRIVATE) }
    private var attemptedModelNetwork: Network? = null
    private var modelDownloading = false
    private var modelDownloadProgress = 0
    private var modelDownloadMessage: String? = null
    private var updateModelDialog: ((String?) -> Unit)? = null
    private val connectivity by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread {
            if (started && account != null) repository.requestSync()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = runOnUiThread {
            if (!started) return@runOnUiThread
            maybeDownloadModel()
            updateModelDialog?.invoke(modelDownloadMessage)
        }

        override fun onLost(network: Network) = runOnUiThread {
            if (attemptedModelNetwork == network) attemptedModelNetwork = null
            if (started) updateModelDialog?.invoke(modelDownloadMessage)
        }
    }
    private var registered = false
    private var started = false
    private var busy = false
    private var refreshQueued = false
    private var account: Session? = null
    private var categories = emptyList<Category>()
    private var syncState = LedgerRepository.SyncState()
    private var awaitingFirstSync = false
    private val ledgerObserver: () -> Unit = { runOnUiThread { if (started && account != null) refresh() } }
    private val foregroundSync = object : Runnable {
        override fun run() {
            if (!started) return
            if (account != null) repository.requestSync()
            page.postDelayed(this, 45_000)
        }
    }
    private var query = LedgerQuery(YearMonth.now())
    private var tab = Tab.LEDGER
    private var period = "day"
    private var level = "parent"
    private var statsKind = "expense"
    private var categoryKind = "expense"
    private var report: JSONObject? = null
    private var trendReport: JSONObject? = null
    private var entries = emptyList<Entry>()
    private val expandedBillDays = mutableMapOf<LocalDate, Boolean>()
    private var entriesPage = 1
    private var hasMore = false
    private var ledgerLoaded = false
    private var calendarExpanded = false
    private var loadMessage = ""
    private var loginMessage = ""
    private var scroll: ScrollView? = null
    private var openedDialog: Dialog? = null
    private lateinit var holdVoice: HoldVoice
    private var voiceMode = false
    private var voiceWork: VoiceWork? = null
    private var voicePlaceholder: View? = null
    private var deferredVoiceRender = false
    private var centeredNotice: TextView? = null
    private lateinit var page: FrameLayout
    private lateinit var root: LinearLayout

    private enum class Tab(val title: String) {
        LEDGER("记录"), STATS("统计报表"), PROFILE("分类管理")
    }

    private class VoiceWork(val user: String, val query: LedgerQuery, val releasedAt: ZonedDateTime) {
        val id = UUID.randomUUID().toString()
        val date = query.day ?: releasedAt.toLocalDate()
        var entry: Entry? = null
        var category: CategorySnapshot? = null
    }

    private companion object {
        const val REQUEST_MICROPHONE = 12
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = LedgerRepository.get(applicationContext)
        ledgerModel = LedgerModel(applicationContext)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        root = column().apply { setBackgroundColor(Palette.background) }
        if (Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        page = FrameLayout(this).apply { addView(root, FrameLayout.LayoutParams(-1, -1)) }
        holdVoice = HoldVoice(this, page, speechWorker, ::startVoiceRecognition, ::finishVoiceRecognition)
        setContentView(page)
        renderLogin()
        perform({ repository.restore() }, success = { restored ->
            account = restored
            if (restored != null) {
                render()
                refresh()
                repository.scheduleSync()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        started = true
        repository.observe(ledgerObserver)
        page.post(foregroundSync)
        if (account != null) refresh()
        attemptedModelNetwork = null
        maybeDownloadModel()
        if (!registered) {
            registered = runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); true }.getOrDefault(false)
        }
    }

    override fun onStop() {
        started = false
        repository.stopObserving(ledgerObserver)
        page.removeCallbacks(foregroundSync)
        centeredNotice?.let(page::removeView)
        centeredNotice = null
        if (holdVoice.isHolding) holdVoice.cancel()
        holdVoice.releaseModel()
        refreshAfterVoice()
        if (registered) {
            connectivity.unregisterNetworkCallback(networkCallback)
            registered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        holdVoice.cancel()
        holdVoice.releaseModel()
        speechWorker.shutdown()
        draftWorker.shutdown()
        modelWorker.shutdown()
        executor.shutdown()
        super.onDestroy()
    }

    private fun <T> perform(
        action: () -> T,
        success: (T) -> Unit,
        failure: (Exception) -> Unit = { message(explain(it)) },
    ) {
        if (busy || isDestroyed) return
        busy = true
        executor.execute {
            val result = try { Result.success(action()) } catch (error: Exception) { Result.failure(error) }
            val local = runCatching { repository.categories to repository.syncState }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                local?.let { (cats, sync) -> categories = cats; syncState = sync }
                val error = result.exceptionOrNull()
                when {
                    error is LoginRequired -> {
                        openedDialog?.dismiss()
                        account = null
                        clearPage()
                        loginMessage = error.message.orEmpty()
                        renderLogin()
                    }
                    error is Exception -> failure(error)
                    else -> success(result.getOrThrow())
                }
                saveRecognizedVoice()
                if (refreshQueued && !busy) {
                    refreshQueued = false
                    if (account != null) refresh()
                }
            }
        }
    }

    private fun explain(error: Exception): String = when (error) {
        is SSLException -> "无法验证服务器证书"
        is IOException -> "连接服务器失败，请检查网络"
        else -> error.message ?: "操作失败，请稍后重试"
    }

    private fun message(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun centeredMessage(text: String) {
        centeredNotice?.let(page::removeView)
        val notice = label("", 14f, Palette.paper).apply {
            background = rectangle(Palette.dark, 16)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(11), dp(20), dp(11))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        page.addView(notice, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply {
            marginStart = dp(24)
            marginEnd = dp(24)
        })
        centeredNotice = notice
        notice.text = text
        val timeout = if (Build.VERSION.SDK_INT >= 29) {
            getSystemService(AccessibilityManager::class.java)
                ?.getRecommendedTimeoutMillis(2000, AccessibilityManager.FLAG_CONTENT_TEXT) ?: 2000
        } else 2000
        page.postDelayed({
            if (centeredNotice === notice) {
                page.removeView(notice)
                centeredNotice = null
            }
        }, timeout.toLong())
    }

    private fun hideKeyboard(view: View) {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun renderLogin() {
        root.removeAllViews()
        val content = scrollContent(24)
        content.space(24)
        val brand = row()
        brand.addView(iconBadge(LedgerIcon.BOOK, Palette.paper, Palette.dark, 23),
            LinearLayout.LayoutParams(dp(44), dp(44)))
        brand.addView(label("随记", 21f, Palette.dark, true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        content.addView(brand)
        content.space(28)
        content.addView(label("登录你的账本", 32f, Palette.dark, true).asHeading())
        content.space(8)
        content.addView(label("在手机记录，电脑上也能查到。", 15f, Palette.muted))
        content.space(24)
        val form = card()
        val username = field("用户名", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 40).apply {
            id = View.generateViewId()
            setAutofillHints(View.AUTOFILL_HINT_USERNAME)
        }
        val password = field("密码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 128).apply {
            id = View.generateViewId()
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            isSaveEnabled = false
        }
        form.addView(label("用户名", 14f, Palette.ink, true).apply { labelFor = username.id })
        form.space(4)
        form.addView(username)
        form.space(16)
        form.addView(label("密码", 14f, Palette.ink, true).apply { labelFor = password.id })
        form.space(4)
        form.addView(password)
        val status = label(loginMessage, 13f, Palette.amber).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.space(8)
        form.addView(status)
        val enter = button("登录", primary = true) {
            if (busy) return@button
            val user = username.text.toString().trim()
            val secret = password.text.toString()
            if (user.isBlank() || secret.isBlank()) {
                status.text = "请输入用户名和密码"
                return@button
            }
            hideKeyboard(password)
            password.text.clear()
            signIn(user, secret, status)
        }
        form.space(8)
        form.addView(enter, LinearLayout.LayoutParams(-1, dp(52)))
        content.addView(form)
        content.space(16)
        content.addView(iconAction(LedgerIcon.BOOK, "使用测试账号体验") {
            if (busy) return@iconAction
            username.setText("test")
            password.text.clear()
            password.requestFocus()
            status.text = "请输入演示站提供的口令"
        })
        content.space(8)
        content.addView(label("演示站启用后可用，退出时清空测试账目。", 12f, Palette.muted).apply { gravity = Gravity.CENTER })
    }

    private fun signIn(user: String, secret: String, status: TextView) {
        status.text = "正在登录…"
        perform({ repository.login(user, secret) }, success = {
            clearPage()
            account = it
            loginMessage = ""
            tab = Tab.LEDGER
            render()
            refresh()
            repository.scheduleSync()
        }, failure = { status.text = explain(it) })
    }

    private fun clearPage() {
        holdVoice.cancel()
        holdVoice.releaseModel()
        voiceMode = false
        voiceWork = null
        voicePlaceholder = null
        deferredVoiceRender = false
        query = LedgerQuery(YearMonth.now())
        tab = Tab.LEDGER
        statsKind = "expense"
        categoryKind = "expense"
        period = "day"
        level = "parent"
        report = null
        trendReport = null
        entries = emptyList()
        expandedBillDays.clear()
        syncState = LedgerRepository.SyncState()
        awaitingFirstSync = false
        categories = emptyList()
        entriesPage = 1
        hasMore = false
        ledgerLoaded = false
        calendarExpanded = false
        loadMessage = ""
    }

    private fun refresh() {
        if (account == null) return
        if (busy) { refreshQueued = true; return }
        val selected = query
        val selectedPeriod = period
        val selectedLevel = level
        val pages = entriesPage
        perform({ repository.page(selected, selectedPeriod, selectedLevel, pages) }, success = {
            if (query == selected && period == selectedPeriod && level == selectedLevel) {
                entries = it.ledger.items
                hasMore = it.ledger.hasMore
                ledgerLoaded = true
                awaitingFirstSync = it.awaitingFirstSync
                report = it.statistics
                trendReport = it.trend
                loadMessage = ""
                render(keepScroll = true)
            } else refreshQueued = true
        }, failure = {
            loadMessage = explain(it)
            render(keepScroll = true)
        })
    }

    private fun loadMore() {
        val selected = query
        val next = entriesPage + 1
        perform({ repository.entries(selected, next) }, success = {
            if (query == selected) {
                entries = (entries + it.items).distinctBy(Entry::id)
                entriesPage = next
                hasMore = it.hasMore
                render(keepScroll = true)
            }
        })
    }

    private fun selectMonth(month: YearMonth) {
        showLedgerQuery(query.copy(month = month, day = null))
    }

    private fun showLedgerQuery(value: LedgerQuery, keepScroll: Boolean = false) {
        if (query.month != value.month) {
            report = null
            trendReport = null
        }
        if (value.day != query.day) value.day?.let(expandedBillDays::remove)
        query = value
        entries = emptyList()
        entriesPage = 1
        ledgerLoaded = false
        hasMore = false
        loadMessage = ""
        render(keepScroll)
        refresh()
    }

    private fun scrollContent(padding: Int, useWeight: Boolean = true): LinearLayout {
        val pane = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val content = column().apply {
            setPadding(dp(padding), dp(8), dp(padding), dp(24))
            clipToPadding = false
        }
        pane.addView(content, FrameLayout.LayoutParams(-1, -2))
        root.addView(pane, if (useWeight) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, -1))
        scroll = pane
        return content
    }

    private fun render(keepScroll: Boolean = false) {
        val current = account ?: return renderLogin()
        if (holdVoice.isHolding) {
            deferredVoiceRender = true
            return
        }
        val offset = if (keepScroll) scroll?.scrollY ?: 0 else 0
        voicePlaceholder = null
        root.removeAllViews()
        val home = tab == Tab.LEDGER
        val titleRow = row().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val lead = if (home) iconAction(LedgerIcon.MENU, "打开菜单", false) { openMenu(current) }
            else iconAction(LedgerIcon.BACK, "返回账目", false) { openTab(Tab.LEDGER) }
        titleRow.addView(lead, LinearLayout.LayoutParams(dp(48), dp(48)))
        val heading = label(tab.title, if (home) 27f else 25f, Palette.ink, true).asHeading()
        if (home) {
            heading.setPadding(dp(1), 0, dp(1), dp(3))
            heading.background = SketchUnderline(Palette.marker, dp(13).toFloat())
            heading.isSelected = true
        }
        titleRow.addView(FrameLayout(this).apply {
            addView(heading, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(12)
        })
        if (home) {
            titleRow.addView(iconAction(LedgerIcon.CHART, "统计") { openTab(Tab.STATS) }.apply {
                background = actionSurface(Color.TRANSPARENT, 14)
            })
        } else {
            titleRow.addView(iconAction(LedgerIcon.SYNC, "刷新", false) { repository.scheduleSync(); refresh() })
        }
        root.addView(titleRow)
        val body = scrollContent(16)
        if (loadMessage.isNotBlank()) {
            body.addView(label(loadMessage, 13f, Palette.amber))
            body.space(8)
        }
        when (tab) {
            Tab.LEDGER -> renderLedger(body, current.demo)
            Tab.STATS -> renderStats(body)
            Tab.PROFILE -> renderProfile(body)
        }
        if (offset > 0) scroll?.let { view -> view.post { view.scrollTo(0, offset) } }
        if (home) {
            val footer = row().apply {
                setBackgroundColor(Palette.background)
                setPadding(dp(16), dp(8), dp(16), dp(12))
            }
            val filtered = query.kind.isNotEmpty() || query.category.isNotEmpty() || query.search.isNotEmpty()
            val search = if (filtered) "已筛选" else "搜索"
            footer.addView(iconAction(LedgerIcon.SEARCH, search, visibleLabel = false) { filterDialog() }.apply {
                if (filtered) background = actionSurface(Palette.heroHighlight, 28)
            }, LinearLayout.LayoutParams(dp(52), dp(56)))
            footer.addView(recordActions(), LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginStart = dp(8) })
            root.addView(footer)
        }
    }

    private fun recordActions() = row().apply {
        val fill = if (voiceMode) 0xFF53402E.toInt() else Palette.dark
        background = rectangle(fill, 24)
        setPadding(dp(3), 0, dp(4), 0)
        val record = row().apply {
            background = actionSurface(fill, 22, lightInk = true)
            setPadding(dp(6), 0, dp(4), 0)
            val icon = if (voiceMode) LedgerIcon.VOICE else LedgerIcon.ADD
            val labelText = if (voiceMode) "按住记录语音" else "记一笔"
            addView(iconBadge(icon, Palette.onDark, if (voiceMode) 0xFF725636.toInt() else 0xFF50433A.toInt(), 21, 18),
                LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(label(labelText, 17f, Palette.paper, true).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, -2, 1f))
            contentDescription = labelText
            if (!voiceMode) asButton { entryDialog() }
            else if (voiceWork == null) wireHoldToRecord(this)
            else {
                isEnabled = false
                alpha = .65f
            }
        }
        addView(record, LinearLayout.LayoutParams(0, -1, 1f))
        val icon = if (voiceMode) LedgerIcon.KEYBOARD else LedgerIcon.VOICE
        val title = if (voiceMode) "切换到手动记账" else "切换到语音记账"
        addView(iconAction(icon, title, visibleLabel = false) {
            voiceMode = !voiceMode
            deferredVoiceRender = false
            if (voiceMode) {
                prepareOfflineModel()
            } else {
                if (holdVoice.isHolding) holdVoice.cancel()
                holdVoice.releaseModel()
            }
            render(keepScroll = true)
        }.apply {
            background = actionSurface(Palette.heroHighlight, 19)
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    private fun beginVoice(anchor: View): Boolean {
        if (!started || isFinishing || isDestroyed || account == null || !voiceMode ||
            holdVoice.active || voiceWork != null || openedDialog?.isShowing == true) return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
            return false
        }
        return holdVoice.begin(anchor)
    }

    @Suppress("ClickableViewAccessibility")
    private fun wireHoldToRecord(record: View) {
        // Keyboard and accessibility activation can start and stop without a held touch.
        record.asButton {
            if (holdVoice.isHolding) holdVoice.release(record) else beginVoice(record)
        }
        var pointer = MotionEvent.INVALID_POINTER_ID
        record.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (beginVoice(view)) {
                    pointer = event.getPointerId(0)
                    view.isPressed = true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == pointer) {
                        pointer = MotionEvent.INVALID_POINTER_ID
                        view.isPressed = false
                        holdVoice.release(view)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (pointer != MotionEvent.INVALID_POINTER_ID) {
                        pointer = MotionEvent.INVALID_POINTER_ID
                        view.isPressed = false
                        holdVoice.cancel()
                        refreshAfterVoice()
                    }
                }
            }
            true
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != REQUEST_MICROPHONE) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (voiceMode) message("按住「按住记录语音」开始录音")
        } else if (results.isNotEmpty()) {
            message("允许麦克风权限后即可语音记账，也可以用手动录入")
        }
    }

    private fun startVoiceRecognition() {
        val current = account ?: return
        val work = VoiceWork(current.userId, query, ZonedDateTime.now())
        voiceWork = work
        deferredVoiceRender = false
        expandedBillDays[work.date] = true
        render(keepScroll = true)
        voicePlaceholder?.let { row ->
            row.post { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), false) }
        }
    }

    private fun finishVoiceRecognition(result: Result<String>) {
        val work = voiceWork ?: return
        if (isFinishing || isDestroyed || account?.userId != work.user) return
        val text = result.getOrDefault("")
        if (text.isBlank()) {
            discardVoice(work, "啊哦，什么也没听到。")
            return
        }
        val snapshot = categories.toList()
        val draft = VoiceDraftParser.parse(text, work.releasedAt.toLocalDate(), work.query.day, snapshot)
        if (!draft.readyToSave) {
            discardVoice(work, if (draft.hasSeveralEntries) "听到多个金额，请每次说一笔。" else "没有识别到可记账的信息。")
            return
        }
        val choices = if (ledgerModel.installed) VoiceDraftParser.categoryChoices(draft, snapshot) else emptyList()
        if (choices.isEmpty()) {
            acceptVoiceDraft(work, draft, snapshot)
        } else draftWorker.execute {
            val enhanced = runCatching { ledgerModel.supplement(draft, snapshot, choices) }.getOrDefault(draft)
            runOnUiThread { acceptVoiceDraft(work, enhanced, snapshot) }
        }
    }

    private fun acceptVoiceDraft(work: VoiceWork, draft: VoiceDraft, snapshot: List<Category>) {
        if (isFinishing || isDestroyed || voiceWork !== work || account?.userId != work.user) return
        val resolved = if (draft.fallbackCategory == null) draft else draft.withCategoryFallback(categories)
        val entry = resolved.toEntry(work.id)
        if (entry == null) {
            discardVoice(work, "没有识别到可记账的信息。")
            return
        }
        work.entry = entry.copy(createdAt = work.releasedAt.toInstant())
        val category = resolved.fallbackCategory ?: categories.firstOrNull { it.id == entry.category }
            ?: snapshot.firstOrNull { it.id == entry.category }
        work.category = category?.let { CategorySnapshot(it.name, it.type) }
        saveRecognizedVoice()
    }

    private fun discardVoice(work: VoiceWork, notice: String) {
        if (voiceWork !== work) return
        voiceWork = null
        render(keepScroll = true)
        if (started) centeredMessage(notice)
    }

    private fun saveRecognizedVoice() {
        if (busy || isFinishing || isDestroyed) return
        val work = voiceWork ?: return
        val entry = work.entry ?: return
        if (account?.userId != work.user) return
        perform({ repository.saveNew(entry, work.category) }, success = { result ->
            showQueuedVoice(work, result)
            refresh()
        }, failure = { discardVoice(work, explain(it)) })
    }

    private fun showQueuedVoice(work: VoiceWork, item: Pending) {
        if (isFinishing || isDestroyed || voiceWork !== work || account?.userId != work.user) return
        voiceWork = null
        item.entry.takeIf(query::matches)?.let { entries = listOf(it.copy(version = 1)) + entries.filterNot { previous -> previous.id == it.id } }
        if (tab == Tab.LEDGER && query == work.query) {
            val date = item.entry.date
            val month = YearMonth.from(date)
            expandedBillDays[date] = true
            if (query.month != month || query.day != null && query.day != date) {
                showLedgerQuery(query.copy(month = month, day = query.day?.let { date }))
                return
            }
        }
        render(keepScroll = true)
    }

    private fun prepareOfflineModel() {
        if (!ledgerModel.supported || ledgerModel.installed) return
        modelPreferences.edit().putBoolean("prepare_on_unmetered", true).apply()
        if (!modelDownloading) attemptedModelNetwork = null
        maybeDownloadModel()
    }

    private fun maybeDownloadModel() {
        if (!started || isFinishing || isDestroyed || modelDownloading || !ledgerModel.supported ||
            ledgerModel.installed || !modelPreferences.getBoolean("prepare_on_unmetered", false)) return
        val network = ledgerModel.automaticNetwork()
        if (network == null) {
            attemptedModelNetwork = null
            return
        }
        if (attemptedModelNetwork == network) return
        attemptedModelNetwork = network
        startModelDownload(network)
    }

    private fun startModelDownload(network: Network? = null) {
        if (modelDownloading || !ledgerModel.supported || ledgerModel.installed) return
        modelDownloading = true
        modelDownloadMessage = null
        modelDownloadProgress = 0
        updateModelDialog?.invoke(null)
        modelWorker.execute {
            val result = runCatching {
                ledgerModel.download(network) { percent ->
                    runOnUiThread {
                        modelDownloadProgress = percent
                        updateModelDialog?.invoke(null)
                    }
                }
            }
            runOnUiThread {
                modelDownloading = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                modelDownloadMessage = if (result.isFailure && (network == null || ledgerModel.automaticNetwork() == network)) {
                    "模型下载未完成，可继续下载。"
                } else null
                updateModelDialog?.invoke(modelDownloadMessage)
                if (network == null && updateModelDialog == null) modelDownloadMessage?.let(::message)
                if (network != null) maybeDownloadModel()
            }
        }
    }

    private fun showLedgerModel() {
        val status = label("", 14f, Palette.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val form = formBody().apply { addView(status) }
        val dialog = AlertDialog.Builder(this).setTitle("离线记账模型").setView(form)
            .setNegativeButton("关闭", null).setPositiveButton("立即下载", null).create()
        showDialog(dialog)
        val download = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun update(statusOverride: String? = null) {
            status.text = statusOverride ?: when {
                !ledgerModel.supported -> "此设备使用本机规则提取账目。"
                ledgerModel.installed -> "Qwen2.5-0.5B 已就绪，可离线推荐分类。"
                modelDownloading && modelDownloadProgress == 100 -> "正在校验模型…"
                modelDownloading -> "正在下载 · $modelDownloadProgress%"
                ledgerModel.automaticNetwork() == null -> "约 429 MB，将在可用的非计费网络上自动下载。"
                else -> "Qwen2.5-0.5B-Instruct 约 429 MB。下载后可离线推荐分类。"
            }
            download.visibility = if (ledgerModel.supported && !ledgerModel.installed && !modelDownloading) View.VISIBLE else View.GONE
        }
        val updateDialog = ::update
        updateModelDialog = updateDialog
        dialog.setOnDismissListener {
            if (openedDialog === dialog) openedDialog = null
            if (updateModelDialog === updateDialog) updateModelDialog = null
        }
        update(modelDownloadMessage)
        download.setOnClickListener { startModelDownload() }
        prepareOfflineModel()
    }

    private fun refreshAfterVoice() {
        if (deferredVoiceRender) {
            deferredVoiceRender = false
            render(keepScroll = true)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (holdVoice.isHolding) {
            holdVoice.cancel()
            refreshAfterVoice()
        } else if (account != null && tab != Tab.LEDGER) openTab(Tab.LEDGER)
        else super.onBackPressed()
    }

    private fun openTab(next: Tab) {
        if (holdVoice.isHolding) holdVoice.cancel()
        deferredVoiceRender = false
        tab = next
        render()
        if (next == Tab.STATS && report == null) refresh()
    }

    private fun openMenu(current: Session) {
        val dialog = Dialog(this)
        val menu = column().apply {
            setBackgroundColor(Palette.background)
            setPadding(dp(18), dp(24), dp(18), dp(16))
        }
        val top = row()
        top.addView(label("随记账本", 22f, Palette.dark, true), LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(iconAction(LedgerIcon.CLOSE, "关闭菜单", false) { dialog.dismiss() })
        menu.addView(top)
        menu.space(18)
        menu.addView(card().apply {
            val accountRow = row()
            accountRow.addView(iconBadge(LedgerIcon.BOOK, Palette.accent, Palette.light, 23),
                LinearLayout.LayoutParams(dp(46), dp(46)))
            val identity = column().apply {
                addView(label(current.username, 17f, Palette.ink, true))
                addView(label(if (current.demo) "临时测试账本" else "个人账本", 12f, Palette.muted))
            }
            accountRow.addView(identity, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
            addView(accountRow)
        })
        menu.space(22)
        menu.addView(label("常用功能", 16f, Palette.dark, true).asHeading())
        fun shortcut(parent: LinearLayout, icon: LedgerIcon, title: String, action: () -> Unit) {
            val tile = column().apply {
                gravity = Gravity.CENTER
                background = actionSurface(Palette.paper, 16)
                addView(IconView(context, icon, Palette.accent), LinearLayout.LayoutParams(dp(23), dp(23)))
                space(6)
                addView(label(title, 13f, Palette.ink, true), LinearLayout.LayoutParams(-2, -2))
                contentDescription = title
                asButton { dialog.dismiss(); action() }
            }
            parent.addView(tile, LinearLayout.LayoutParams(0, dp(76), 1f).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) })
        }
        menu.space(8)
        menu.addView(row().apply {
            shortcut(this, LedgerIcon.CHART, "统计报表") { openTab(Tab.STATS) }
            shortcut(this, LedgerIcon.TAG, "分类管理") { openTab(Tab.PROFILE) }
        })
        menu.addView(row().apply {
            shortcut(this, LedgerIcon.SEARCH, "搜索账目") { filterDialog() }
            shortcut(this, LedgerIcon.SYNC, if (syncState.conflicts.isEmpty()) "同步" else "同步冲突 ${syncState.conflicts.size}") { pendingDialog() }
        })
        menu.space(20)
        menu.addView(button("刷新账目") { dialog.dismiss(); repository.scheduleSync(); refresh() })
        menu.space(8)
        menu.addView(button("离线记账模型") { dialog.dismiss(); showLedgerModel() })
        menu.space(8)
        menu.addView(button("退出登录") { dialog.dismiss(); logout() })
        menu.space(16)
        menu.addView(label(BuildConfig.SERVER_URL, 11f, Palette.muted))
        dialog.setContentView(ScrollView(this).apply { addView(menu); isFillViewport = true })
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.35f)
            setGravity(Gravity.START or Gravity.TOP)
        }
        showDialog(dialog)
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * .82f).toInt().coerceAtMost(dp(360)), -1)
    }

    private fun showDialog(dialog: Dialog) {
        openedDialog = dialog
        dialog.setOnDismissListener { if (openedDialog === dialog) openedDialog = null }
        dialog.show()
    }

    private fun chooseMonth() {
        val year = NumberPicker(this).apply {
            minValue = 1
            maxValue = 9999
            value = query.month.year
            wrapSelectorWheel = false
            setFormatter { "${it}年" }
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
        }
        val month = NumberPicker(this).apply {
            minValue = 1
            maxValue = 12
            displayedValues = Array(12) { "${it + 1}月" }
            value = query.month.monthValue
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
        }
        val picker = row().apply {
            addView(year, LinearLayout.LayoutParams(0, -2, 1f))
            addView(month, LinearLayout.LayoutParams(0, -2, 1f))
        }
        showDialog(AlertDialog.Builder(this).setTitle("选择月份").setView(picker)
            .setNeutralButton("回到本月") { _, _ -> selectMonth(YearMonth.now()) }
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> selectMonth(YearMonth.of(year.value, month.value)) }.create())
    }

    private fun monthPicker(body: LinearLayout) {
        val strip = row().apply { setPadding(0, 0, 0, dp(8)) }
        strip.addView(button("‹") { selectMonth(query.month.minusMonths(1)) }.apply { contentDescription = "上个月" })
        strip.addView(monthControl(false), LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        strip.addView(button("›") { selectMonth(query.month.plusMonths(1)) }.apply { contentDescription = "下个月" })
        body.addView(strip)
        body.space(4)
    }

    private fun monthControl(onHero: Boolean) = row().apply {
        val textColor = if (onHero) Palette.heroMuted else Palette.dark
        val monthText = "${query.month.year}年${query.month.monthValue}月"
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        setPadding(dp(12), 0, dp(12), 0)
        background = actionSurface(if (onHero) Palette.heroHighlight else Palette.light, 12)
        addView(IconView(context, LedgerIcon.CALENDAR, textColor), LinearLayout.LayoutParams(dp(17), dp(17)))
        addView(label(monthText, 15f, textColor, true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        addView(IconView(context, LedgerIcon.DOWN, textColor), LinearLayout.LayoutParams(dp(15), dp(15)).apply {
            marginStart = dp(5)
        })
        contentDescription = "$monthText，选择月份"
        asButton { chooseMonth() }
    }

    private fun renderLedger(body: LinearLayout, demo: Boolean) {
        val hero = column().apply {
            background = rectangle(Palette.hero, 24)
            val vertical = dp(if (calendarExpanded) 10 else 16)
            setPadding(dp(16), vertical, dp(16), vertical)
        }
        val totals = report?.optJSONObject("totals")
        val top = row()
        top.addView(monthControl(true))
        if (demo) {
            top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            top.addView(label("测试账本", 12f, Palette.heroMuted, true).apply {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = rectangle(Palette.heroHighlight, 12)
                contentDescription = "测试账本，退出后清空"
            })
        }
        hero.addView(top)
        fun totalAmount(key: String, size: Int) = label(totals?.let { "¥ " + money(it.exact(key)) } ?: "—",
            size.toFloat(), if (key == "income") Palette.green else Palette.ink, true).apply {
                if (size == 39) typeface = Typeface.create("sans-serif", Typeface.BOLD)
                useFixedWidthNumbers()
                setSingleLine()
                setAutoSizeTextTypeUniformWithConfiguration(12, size, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
        if (calendarExpanded) {
            hero.space(8)
            val summary = row()
            listOf("expense" to "本月净支出", "income" to "本月收入").forEach { (key, name) ->
                summary.addView(column().apply {
                    addView(label(name, 12f, Palette.heroMuted, true))
                    addView(totalAmount(key, 19), LinearLayout.LayoutParams(-1, dp(25)))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            hero.addView(summary)
        } else {
            hero.space(16)
            hero.addView(label("本月净支出", 13f, Palette.heroMuted, true))
            hero.addView(totalAmount("expense", 39), LinearLayout.LayoutParams(-1, dp(54)))
            hero.space(12)
            hero.addView(View(this).apply { setBackgroundColor(Palette.heroHighlight) }, LinearLayout.LayoutParams(-1, dp(1)))
            hero.space(12)
            val income = row()
            income.addView(label("本月收入", 13f, Palette.heroMuted), LinearLayout.LayoutParams(0, -2, 1f))
            income.addView(totalAmount("income", 16), LinearLayout.LayoutParams(-2, -2))
            hero.addView(income)
        }
        body.addView(hero)
        body.space(8)
        val calendarActions = row()
        calendarActions.addView(iconAction(LedgerIcon.CALENDAR, if (calendarExpanded) "收起日历" else "展开日历") {
            calendarExpanded = !calendarExpanded
            if (!calendarExpanded && query.day != null) showLedgerQuery(query.copy(day = null), keepScroll = true)
            else render(keepScroll = true)
        })
        if (query.day != null) {
            calendarActions.addView(button("看整月") { showLedgerQuery(query.copy(day = null), keepScroll = true) },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        body.addView(calendarActions)
        val dayTotals = report?.array("trend")?.objects()?.associateBy { it.getString("date") }.orEmpty()
        if (calendarExpanded) {
            body.space(8)
            body.addView(monthCalendar(query.month, dayTotals, query.day) { day ->
                showLedgerQuery(query.copy(day = day), keepScroll = true)
            })
        }
        body.space(16)
        if (syncState.conflicts.isNotEmpty()) {
            body.addView(button("${syncState.conflicts.size} 项同步冲突 · 查看") { pendingDialog() })
            body.space(8)
        }
        val selectedDay = query.day
        body.addView(label("帐单", 20f, Palette.ink, true).asHeading())
        body.space(12)
        val work = voiceWork?.takeIf { it.query == query }
        val visible = entries
        if (visible.isEmpty() && work == null) body.addView(card().apply {
            gravity = Gravity.CENTER
            space(8)
            val filtered = query.kind.isNotBlank() || query.category.isNotBlank() || query.search.isNotBlank()
            val empty = when {
                !ledgerLoaded -> if (loadMessage.isBlank()) "正在加载账目" else "账目暂时不可用"
                awaitingFirstSync -> "可先在本机记账，联网后载入云端账目"
                filtered -> "没有符合条件的账目"
                selectedDay != null -> "这一天还没有账目"
                else -> "这个月还没有账目"
            }
            if (!ledgerLoaded && loadMessage.isBlank()) {
                addView(ProgressBar(this@MainActivity), LinearLayout.LayoutParams(dp(24), dp(24)))
            } else {
                addView(iconBadge(LedgerIcon.BOOK, Palette.accent, Palette.soft, 24),
                    LinearLayout.LayoutParams(dp(44), dp(44)))
            }
            space(8)
            addView(label(empty, 14f, Palette.muted).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(-2, -2))
            space(8)
            if (loadMessage.isNotBlank() && !ledgerLoaded) {
                addView(button("重新加载") { refresh() }, LinearLayout.LayoutParams(-2, -2))
            }
        })
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        val dateFormat = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)
        val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.SIMPLIFIED_CHINESE)
        val narrowed = query.kind.isNotBlank() || query.category.isNotBlank() || query.search.isNotBlank()
        val groups = visible.inTimelineOrder(zone).groupBy(Entry::date).toMutableMap()
        val voiceDate = work?.date?.takeIf { YearMonth.from(it) == query.month }
        if (voiceDate != null) groups.putIfAbsent(voiceDate, emptyList())
        if (work != null && voiceDate == null) body.addView(recognitionRow(work.releasedAt.format(timeFormat), true))
        groups.toSortedMap(reverseOrder()).forEach { (date, group) ->
            val prefix = when (date) { today -> "今天 · "; today.minusDays(1) -> "昨天 · "; else -> "" }
            val title = prefix + date.format(dateFormat)
            val details = column().apply {
                space(6)
                val recognizing = work != null && voiceDate == date
                if (recognizing) {
                    val time = work.releasedAt.takeIf { it.toLocalDate() == date }?.format(timeFormat)
                    addView(recognitionRow(time, group.isEmpty()))
                }
                group.forEachIndexed { index, entry ->
                    val time = entry.timeOnDate(zone)?.format(timeFormat)
                    addView(timelineRow(entryRow(entry, time), time, !recognizing && index == 0, index == group.lastIndex))
                }
            }
            val arrow = IconView(this, LedgerIcon.DOWN, Palette.muted)
            val header = row().apply {
                minimumHeight = dp(48)
                setPadding(dp(4), 0, dp(8), 0)
                background = actionSurface(Palette.background, 12)
                if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
                addView(label(title, 14f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
                addView(arrow, LinearLayout.LayoutParams(dp(20), dp(20)))
            }
            var expanded = expandedBillDays[date] ?: (date == today || date == selectedDay)
            fun updateDay() {
                details.visibility = if (expanded) View.VISIBLE else View.GONE
                arrow.rotation = if (expanded) 180f else 0f
                header.contentDescription = "$title，${if (expanded) "折叠帐单" else "展开帐单"}"
            }
            header.asButton {
                expanded = !expanded
                expandedBillDays[date] = expanded
                updateDay()
            }
            updateDay()
            body.addView(header)
            if (!narrowed) dayTotals[date.toString()]?.let { day ->
                val figures = row()
                listOf("支" to "expense", "收" to "income").forEach { (prefix, key) ->
                    val value = day.exact(key)
                    if (value.signum() != 0) figures.addView(label("$prefix ¥${money(value)}", 12f,
                        if (key == "income") Palette.green else Palette.muted, true).apply {
                        useFixedWidthNumbers()
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
                }
                if (figures.childCount > 0) body.addView(figures)
            }
            body.addView(details)
            body.space(8)
        }
        if (hasMore) body.addView(button("加载更多账目") { loadMore() })
    }

    private fun recognitionRow(time: String?, last: Boolean): View {
        val status = row().apply {
            minimumHeight = dp(60)
            setPadding(dp(12), 0, dp(12), 0)
            background = rectangle(Palette.paper, 12)
            addView(ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(Palette.accent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(label("识别中…", 14f, Palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        return timelineRow(status, time, first = true, last = last).also { voicePlaceholder = it }
    }

    private fun timelineRow(content: View, time: String?, first: Boolean, last: Boolean) = row().apply {
        addView(label(time ?: "—", 12f, Palette.muted, true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setSingleLine()
            useFixedWidthNumbers()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(dp(43), -2))
        addView(object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(2).toFloat() }

            override fun onDraw(canvas: Canvas) {
                val x = width / 2f
                val y = height / 2f
                paint.color = Palette.heroHighlight
                canvas.drawLine(x, if (first) y else 0f, x, if (last) y else height.toFloat(), paint)
                paint.color = if (time == null) Palette.heroHighlight else Palette.accent
                canvas.drawCircle(x, y, dp(4).toFloat(), paint)
            }
        }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(21), -1))
        addView(content, LinearLayout.LayoutParams(0, -2, 1f).apply {
            topMargin = dp(3)
            bottomMargin = dp(3)
        })
    }

    private fun entryRow(entry: Entry, time: String?): View {
        val line = row().apply {
            minimumHeight = dp(60)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = actionSurface(Palette.paper, 12)
        }
        val category = categories.find { it.id == entry.category }
        val name = category?.shortName() ?: kinds[entry.kind].orEmpty()
        val icon = categoryIcon(category, entry.kind)
        val (tint, fill) = categoryColors(icon)
        val bubble = iconBadge(icon, tint, fill, 22)
        line.addView(bubble, LinearLayout.LayoutParams(dp(40), dp(40)))
        val description = column().apply { setPadding(dp(11), 0, dp(8), 0) }
        val title = if (entry.kind == "refund" && category != null) "$name · 退款" else name
        description.addView(label(title, 15f, Palette.ink, true))
        val parent = category?.takeIf { it.childName.isNotBlank() }?.parentName.orEmpty()
        val conflict = syncState.conflicts.find { it.local.entity == "transaction" && it.local.id == entry.id }
        val conflictLabel = if (conflict == null) "" else "待核对"
        val detail = listOf(conflictLabel, parent, entry.note).filter(String::isNotBlank).joinToString(" · ")
        if (detail.isNotBlank()) description.addView(label(detail, 12f, Palette.muted).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        line.addView(description, LinearLayout.LayoutParams(0, -2, 1f))
        val prefix = when (entry.kind) { "income", "refund" -> "+"; "expense" -> "−"; else -> "" }
        val amount = prefix + "¥" + money(entry.cents)
        line.addView(label(amount, 16f, if (prefix == "+") Palette.green else Palette.ink, true).apply {
            useFixedWidthNumbers()
        })
        line.contentDescription = listOf(time ?: "时间未记录", title, parent, entry.note, amount, conflictLabel)
            .filter(String::isNotBlank).joinToString("，")
        line.asButton { if (conflict == null) entryDialog(entry) else conflictDialog(conflict) }
        return line
    }

    private fun renderStats(body: LinearLayout) {
        monthPicker(body)
        kindTabs(body, statsKind) { next ->
            statsKind = next
            render()
        }
        body.space(12)
        val isExpense = statsKind == "expense"
        val detailHeading = row()
        detailHeading.addView(label(if (isExpense) "本月支出去向" else "本月收入来源", 18f, Palette.ink, true).asHeading(),
            LinearLayout.LayoutParams(0, -2, 1f))
        detailHeading.addView(button(if (level == "parent") "查看细分类" else "汇总到大类") {
            if (!busy) {
                level = if (level == "parent") "detail" else "parent"
                refresh()
            }
        })
        body.addView(detailHeading)
        body.space(8)
        body.addView(groupCard(report?.array(if (isExpense) "expenseGroups" else "incomeGroups")?.objects().orEmpty(),
            report?.optJSONObject("totals")?.exact(statsKind), isExpense))
        body.space(20)
        val chart = card()
        chart.addView(label("收支趋势", 18f, Palette.ink, true).asHeading())
        chart.space(8)
        val controls = row()
        listOf("day" to "按日", "month" to "近 12 个月").forEach { (value, text) ->
            controls.addView(button(text, value == period) {
                if (period != value) { period = value; trendReport = null; render(); refresh() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        chart.addView(controls)
        chart.space(8)
        val legend = row()
        legend.addView(label("● 收入", 12f, Palette.green, true))
        legend.addView(label("● 净支出", 12f, Palette.amber, true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        legend.addView(label("单位：元", 12f, Palette.muted).apply { gravity = Gravity.END },
            LinearLayout.LayoutParams(0, -2, 1f))
        chart.addView(legend)
        val rows = trendReport?.array("trend")?.objects()?.associateBy { it.optString("date") }.orEmpty()
        val dates = if (period == "month") (11 downTo 0).map { query.month.minusMonths(it.toLong()).toString() }
            else (1..query.month.lengthOfMonth()).map { query.month.atDay(it).toString() }
        val points = dates.map { key ->
            val value = rows[key]
            ChartPoint(key.takeLast(2).toInt().toString(), value?.exact("income") ?: BigInteger.ZERO, value?.exact("expense") ?: BigInteger.ZERO)
        }
        if (trendReport != null) {
            chart.addView(TrendChart(this, points), LinearLayout.LayoutParams(-1, dp(148)))
        } else {
            chart.space(8)
            chart.addView(label(if (loadMessage.isEmpty()) "正在加载趋势" else "趋势暂时不可用", 14f, Palette.muted))
        }
        body.addView(chart)
        body.space(12)
        body.addView(label("净支出已扣除退款。内部转账单独记录。", 12f, Palette.muted))
    }

    private fun groupCard(groups: List<JSONObject>, total: BigInteger?, isExpense: Boolean) = card().apply {
        if (total == null) {
            addView(label(if (loadMessage.isEmpty()) "正在加载分类统计" else "分类统计暂时不可用", 14f, Palette.muted))
            return@apply
        }
        val sum = row()
        sum.addView(label(if (isExpense) "净支出合计" else "收入合计", 14f, Palette.muted),
            LinearLayout.LayoutParams(0, -2, 1f))
        sum.addView(label("¥ " + money(total), 23f, Palette.ink, true).apply { useFixedWidthNumbers() })
        addView(sum)
        if (groups.isEmpty()) {
            space(8)
            addView(label(if (isExpense) "这个月还没有支出" else "这个月还没有收入", 14f, Palette.muted))
            return@apply
        }
        val amounts = groups.map { it.getString("name") to it.exact("amount") }
        val rows = if (!isExpense && level == "parent") {
            amounts.groupBy { (name, _) -> name.substringBefore('/').trim() }
                .map { (name, items) -> name to items.fold(BigInteger.ZERO) { sum, item -> sum + item.second } }
                .sortedByDescending { (_, amount) -> amount }
        } else amounts.sortedByDescending { (_, amount) -> amount }
        val max = rows.maxOf { (_, amount) -> amount.abs() }.toDouble()
        rows.forEach { (name, amount) ->
            space(12)
            addView(row().apply {
                addView(label(name, 14f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
                addView(label("¥ " + money(amount), 14f, Palette.ink, true).apply { useFixedWidthNumbers() })
            })
            if (max > 0 && amount.signum() != 0) {
                space(4)
                val fraction = (amount.abs().toDouble() / max).toFloat()
                val track = row().apply {
                    background = rectangle(Palette.soft, 3)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    addView(View(context).apply {
                        background = rectangle(if (amount.signum() < 0) Palette.amber else Palette.accent, 3)
                    }, LinearLayout.LayoutParams(0, dp(5), fraction))
                    addView(View(context), LinearLayout.LayoutParams(0, dp(5), 1f - fraction))
                }
                addView(track)
            }
        }
    }

    private fun kindTabs(body: LinearLayout, selected: String, onSelect: (String) -> Unit) {
        body.addView(row().apply {
            background = rectangle(Palette.soft, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            listOf("expense" to "支出", "income" to "收入").forEach { (kind, title) ->
                val active = kind == selected
                addView(button(title, active) { if (!active) onSelect(kind) }.apply {
                    background = actionSurface(if (active) Palette.dark else Palette.soft, 11, lightInk = active)
                    isSelected = active
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
        })
    }

    private fun renderProfile(body: LinearLayout) {
        kindTabs(body, categoryKind) { next ->
            categoryKind = next
            render()
        }
        body.space(12)
        val groups = categories.groupsOf(categoryKind)
        val title = row()
        title.addView(label("${groups.size} 个大类", 16f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        title.addView(button("新增大类") { categoryEditor() })
        body.addView(title)
        body.space(8)
        if (groups.isEmpty()) body.addView(card().apply { addView(label("暂无分类", 14f, Palette.muted)) })
        groups.forEach { group ->
            val card = card().apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }
            card.addView(categoryRow(group.name, group.icon, "编辑大类", "编辑大类 ${group.name}") {
                categoryEditor(group = group)
            })
            group.children.forEach { child ->
                card.addView(categoryRow(child.shortName(), categoryIcon(child, child.type), "编辑",
                    "编辑子类 ${child.name}", inset = true) { categoryEditor(child = child, under = group.name) })
            }
            card.addView(row().apply {
                setPadding(dp(44), 0, dp(8), dp(4))
                addView(iconAction(LedgerIcon.ADD, "新增子类") { categoryEditor(under = group.name) }.apply {
                    contentDescription = "给 ${group.name} 新增子类"
                })
            })
            body.addView(card)
            body.space(8)
        }
    }

    private fun categoryRow(name: String, icon: LedgerIcon, actionLabel: String, description: String,
        inset: Boolean = false, action: () -> Unit,
    ) = row().apply {
        minimumHeight = dp(52)
        setPadding(dp(if (inset) 40 else 8), dp(4), dp(8), dp(4))
        background = actionSurface(Palette.paper, 12)
        val (tint, fill) = categoryColors(icon)
        addView(iconBadge(icon, tint, fill, 19),
            LinearLayout.LayoutParams(dp(34), dp(34)))
        addView(label(name, 14f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        addView(label(actionLabel, 13f, Palette.green, true))
        contentDescription = description
        asButton(action)
    }

    private fun logout() {
        confirm("退出登录", if (account?.demo == true) "退出会清空本次测试账目。" else "待同步账目会留在本机，重新登录同一账号后可继续同步。") {
            perform({ repository.logout() }, success = { revoked ->
                account = null
                clearPage()
                loginMessage = if (revoked) "已退出登录" else "已退出本机。服务器会话暂未撤销。"
                renderLogin()
            })
        }
    }

    private fun field(hintText: String, type: Int = InputType.TYPE_CLASS_TEXT, max: Int = 500) = EditText(this).apply {
        hint = hintText
        inputType = type
        isSingleLine = true
        setTextColor(Palette.ink)
        setHintTextColor(Palette.muted)
        textSize = 16f
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minHeight = dp(48)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rectangle(Palette.paper, 12, Palette.accent))
            addState(intArrayOf(), rectangle(Palette.soft, 12, Palette.line))
        }
        filters = arrayOf(InputFilter.LengthFilter(max))
    }

    private fun formBody() = column().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
    private fun formScroll(form: LinearLayout) = ScrollView(this).apply { addView(form) }

    private fun confirm(title: String, text: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setNegativeButton("取消", null)
            .setPositiveButton("确认") { _, _ -> yes() }.show()
    }

    private fun choice(title: String, names: List<String>, onSelected: (Int) -> Unit) {
        if (names.isEmpty()) { message("暂无可选项"); return }
        AlertDialog.Builder(this).setTitle(title).setItems(names.toTypedArray()) { _, index -> onSelected(index) }
            .setNegativeButton("取消", null).show()
    }

    private fun entryDialog(existing: Entry? = null) {
        if (busy && categories.isEmpty()) {
            message("分类正在加载，请稍候")
            return
        }
        lateinit var sheet: EntrySheet
        val delete: (() -> Unit)? = existing?.let { item ->
            {
                if (!busy) confirm("删除账目", "这笔记录会从各设备的账本中移除。") {
                    if (!busy) perform({ repository.remove(item) }, success = {
                        sheet.dialog.dismiss()
                        refresh()
                        message("账目已删除")
                    }, failure = { sheet.showError(explain(it)) })
                }
            }
        }
        sheet = EntrySheet(this, existing, categories, query.day ?: LocalDate.now(), commit = { value, done ->
            if (busy) {
                done("本机正在处理上一项操作")
            } else {
                perform({
                    if (existing == null) {
                        repository.saveNew(value)
                        "已记一笔"
                    } else {
                        repository.change(value)
                        "账目已更新"
                    }
                }, success = { result ->
                    done(null)
                    message(result)
                    val month = YearMonth.from(value.date)
                    if (query.day != null && query.day != value.date) {
                        showLedgerQuery(query.copy(month = month, day = value.date), keepScroll = query.month == month)
                    } else if (query.month != month) selectMonth(month) else {
                        render(keepScroll = true)
                        refresh()
                    }
                }, failure = { done(explain(it)) })
            }
        }, delete = delete)
        showDialog(sheet.dialog)
        sheet.sizeWindow()
    }

    private fun filterDialog() {
        val form = formBody()
        val search = field("搜索备注", max = 200).apply { setText(query.search) }
        var kind = query.kind
        var category = query.category
        val kindButton = button(kinds[kind] ?: "全部类型") {}
        val categoriesButton = button(categories.find { it.id == category }?.name ?: "全部分类") {}
        kindButton.setOnClickListener {
            val options = listOf("" to "全部类型") + kinds.toList()
            choice("按类型筛选", options.map { it.second }) { index ->
                kind = options[index].first
                kindButton.text = options[index].second
            }
        }
        categoriesButton.setOnClickListener {
            val options = listOf("" to "全部分类") + categories.map { it.id to it.name }
            choice("按分类筛选", options.map { it.second }) { index ->
                category = options[index].first
                categoriesButton.text = options[index].second
            }
        }
        form.addView(search)
        form.space(8)
        form.addView(kindButton)
        form.space(8)
        form.addView(categoriesButton)
        AlertDialog.Builder(this).setTitle("筛选账目").setView(formScroll(form)).setNegativeButton("取消", null)
            .setNeutralButton("重置") { _, _ -> showLedgerQuery(LedgerQuery(query.month, day = query.day)) }
            .setPositiveButton("应用") { _, _ ->
                showLedgerQuery(query.copy(kind = kind, category = category, search = search.text.toString().trim()))
            }.show()
    }

    private fun categoryEditor(group: CategoryGroup? = null, child: Category? = null, under: String? = null) {
        val isChild = under != null
        val existing = child ?: group?.direct
        val kind = child?.type ?: group?.type ?: categoryKind
        var parent = under.orEmpty()
        var icon = group?.iconChoice ?: child?.icon.orEmpty()
        val form = formBody()
        val name = field(if (isChild) "子类名称" else "大类名称", max = 80).apply {
            setText(child?.childName ?: group?.name.orEmpty())
        }
        if (isChild) {
            form.addView(label("所属大类", 13f, Palette.muted))
            val parentButton = button(parent) {}
            parentButton.setOnClickListener {
                val options = categories.groupsOf(kind).map(CategoryGroup::name)
                choice("选择所属大类", options) { index ->
                    parent = options[index]
                    parentButton.text = parent
                }
            }
            form.addView(parentButton)
            form.space(12)
        }
        form.addView(name)
        form.space(12)
        val defaultIcon = group?.defaultIcon
            ?: categoryIcon(child?.copy(icon = ""), kind)
        val iconButton = row()
        fun renderIconButton() {
            iconButton.removeAllViews()
            val selected = categoryIconLibrary.keys.find { it.name == icon } ?: defaultIcon
            val (tint, fill) = categoryColors(selected)
            iconButton.addView(iconBadge(selected, tint, fill, 20),
                LinearLayout.LayoutParams(dp(36), dp(36)))
            val title = if (icon.isEmpty()) "选择图标" else "图标 · ${categoryIconLibrary[selected]}"
            iconButton.addView(label(title, 14f, Palette.ink, true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            iconButton.contentDescription = title
        }
        iconButton.minimumHeight = dp(48)
        iconButton.background = actionSurface(Palette.soft, 12)
        iconButton.setPadding(dp(8), 0, dp(8), 0)
        iconButton.asButton { showCategoryIcons(icon, defaultIcon) { icon = it; renderIconButton() } }
        renderIconButton()
        val deleteAction = if (existing != null && group?.children.isNullOrEmpty()) {
            iconAction(LedgerIcon.TRASH, "删除分类", visibleLabel = false) {}
        } else null
        form.addView(row().apply {
            addView(iconButton, LinearLayout.LayoutParams(0, -2, 1f))
            if (deleteAction != null) addView(deleteAction, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        })
        if (group?.children?.isNotEmpty() == true) {
            form.space(8)
            form.addView(label("修改大类名称会同时更新其下 ${group.children.size} 个子类。", 13f, Palette.muted))
        }
        val errorText = label("", 13f, Palette.amber).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        }
        form.space(8)
        form.addView(errorText)
        val title = when {
            child != null -> "编辑子类"
            group != null -> "编辑大类"
            isChild -> "新增子类"
            else -> "新增大类"
        }
        val builder = AlertDialog.Builder(this).setTitle(title)
            .setView(formScroll(form)).setNegativeButton("取消", null).setPositiveButton("保存", null)
        val dialog = builder.create()
        showDialog(dialog)
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            if (busy) return@setOnClickListener
            val value = name.text.toString().trim()
            val unchangedChild = child != null && child.parentName == parent && child.childName == value
            val fullName = when {
                unchangedChild -> requireNotNull(child).name
                isChild -> "$parent / $value"
                else -> value
            }
            val invalid = when {
                value.isBlank() -> "请输入分类名称"
                (value.contains('/') || value.contains('／')) && value != child?.childName -> "名称中请去掉斜线"
                fullName.length > 80 || group?.children?.any { value.length + 3 + it.childName.length > 80 } == true ->
                    "大类和子类名称合计不能超过 80 个字符"
                !isChild && value != group?.name && categories.groupsOf(kind).any { it.name == value } -> "已存在同名大类"
                isChild && !unchangedChild && categories.any { it.type == kind && it.id != child?.id && it.parentName == parent && it.childName == value } ->
                    "这个大类下已有同名子类"
                else -> ""
            }
            if (invalid.isNotEmpty()) {
                errorText.text = invalid
                return@setOnClickListener
            }
            hideKeyboard(name)
            save.isEnabled = false
            perform({
                when {
                    group != null -> repository.updateCategoryGroup(group, value, icon)
                    child != null -> repository.renameCategory(child, fullName, icon)
                    else -> repository.createCategory(fullName, kind, icon)
                }
            }, success = { dialog.dismiss(); refresh(); message("分类已保存") }, failure = {
                save.isEnabled = true
                errorText.text = explain(it)
            })
        }
        deleteAction?.setOnClickListener {
            if (existing == null || busy) return@setOnClickListener
            fun remove(replacement: String? = null) {
                if (busy) return
                perform({ repository.deleteCategory(existing, replacement) },
                    success = { dialog.dismiss(); refresh(); message("分类已删除") },
                    failure = { error ->
                        val options = categories.filter { it.type == existing.type && it.id != existing.id }
                        if (error is ApiFailure && error.code == "CATEGORY_IN_USE" && replacement == null && options.isNotEmpty()) {
                            choice("将该分类的账目迁移到", options.map(Category::name)) { remove(options[it].id) }
                        } else {
                            errorText.text = explain(error)
                        }
                    })
            }
            confirm("删除分类", "如果分类已被使用，下一步可选择合并到其他分类。") { remove() }
        }
    }

    private fun showCategoryIcons(current: String, defaultIcon: LedgerIcon, onSelect: (String) -> Unit) {
        val grid = formBody()
        val dialog = AlertDialog.Builder(this).setTitle("图标库").setView(formScroll(grid))
            .setNegativeButton("取消", null).create()
        val choices = listOf(Triple("", defaultIcon, "默认图标")) +
            categoryIconLibrary.map { (icon, name) -> Triple(icon.name, icon, name) }
        choices.chunked(4).forEach { items ->
            val line = row()
            items.forEach { (value, icon, name) ->
                val selected = value == current
                val (tint, fill) = categoryColors(icon)
                val tile = column().apply {
                    gravity = Gravity.CENTER
                    background = actionSurface(if (selected) Palette.light else Color.TRANSPARENT, 12,
                        if (selected) Palette.accent else null)
                    addView(iconBadge(icon, tint, fill, 21, 16), LinearLayout.LayoutParams(dp(34), dp(34)))
                    space(4)
                    addView(label(name, 12f, Palette.ink, selected).apply { gravity = Gravity.CENTER })
                    contentDescription = name
                    isSelected = selected
                    asButton { onSelect(value); dialog.dismiss() }
                }
                line.addView(tile, LinearLayout.LayoutParams(0, dp(62), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            repeat(4 - items.size) { line.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            grid.addView(line)
        }
        dialog.show()
    }

    private fun pendingDialog() {
        val form = formBody()
        val status = when {
            syncState.needsLogin -> "重新登录同一账号后继续同步。"
            syncState.queued == 0 -> "没有待同步的修改。"
            else -> "${syncState.queued} 项修改已保存到本机。联网后会自动同步。"
        }
        form.addView(label(status, 14f, Palette.muted))
        val dialog = AlertDialog.Builder(this).setTitle("同步").setView(formScroll(form))
            .setNegativeButton("关闭", null).setPositiveButton(if (syncState.needsLogin) "重新登录" else "立即同步") { _, _ ->
                if (syncState.needsLogin) logout() else repository.scheduleSync()
            }.create()
        syncState.conflicts.forEach { conflict ->
            form.space(8)
            val title = when (conflict.local.entity) {
                "category" -> conflict.local.data?.optString("name").orEmpty().ifBlank { "分类修改" }
                else -> conflict.local.data?.let { "${it.optString("date")} ¥${money(it.optLong("cents"))}" } ?: "删除账目"
            }
            form.addView(button("$title · 待核对") { dialog.dismiss(); conflictDialog(conflict) })
        }
        showDialog(dialog)
    }

    private fun conflictDialog(conflict: LedgerConflict) {
        val form = formBody()
        form.addView(label(conflict.message, 14f, Palette.muted))

        fun describe(data: JSONObject): String {
            if (conflict.local.entity == "category") return data.optString("name")
            val category = categories.find { it.id == data.optString("category") }?.name.orEmpty()
            return listOf(data.optString("date"), kinds[data.optString("kind")].orEmpty(),
                "¥${money(data.optLong("cents"))}", category, data.optString("note"))
                .filter(String::isNotBlank).joinToString(" · ")
        }

        val local = if (conflict.local.action == "delete") "删除" else conflict.local.data?.let(::describe).orEmpty()
        val remote = conflict.remote?.data?.let(::describe) ?: "云端没有这条记录"
        for ((title, value) in listOf("本机修改" to local, "云端记录" to remote)) {
            form.space(12)
            form.addView(label(title, 14f, Palette.ink, true).asHeading())
            form.space(4)
            form.addView(label(value, 15f, Palette.ink))
        }
        if (!conflict.canKeepLocal) {
            form.space(12)
            form.addView(label("可采用云端版本，再重新编辑。", 13f, Palette.muted))
        }
        val dialog = AlertDialog.Builder(this).setTitle("核对同步冲突").setView(formScroll(form))
            .setNegativeButton("稍后", null).setNeutralButton("采用云端", null).apply {
                if (conflict.canKeepLocal) setPositiveButton(if (conflict.localCopy != null) "另存为新账目" else "采用本机", null)
            }.create()
        showDialog(dialog)
        fun resolve(useLocal: Boolean) {
            confirm("确认处理", if (useLocal) "按本机修改重新同步这条记录。" else "撤回这条记录及相关的本机更改。") {
                perform({ repository.resolveConflict(conflict, useLocal) }, success = { dialog.dismiss(); refresh() })
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { resolve(false) }
        if (conflict.canKeepLocal) dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { resolve(true) }
    }
}
