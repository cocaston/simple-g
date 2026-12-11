package org.example.suiji

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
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
    private val speechDownloadWorker = Executors.newSingleThreadExecutor()
    private val draftWorker = Executors.newSingleThreadExecutor()
    private val voicePronunciation: ((Char) -> String)? by lazy {
        if (Build.VERSION.SDK_INT < 29) null else runCatching {
            val transliterator = android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII")
            val cache = mutableMapOf<Char, String>()
            val read: (Char) -> String = { char -> cache.getOrPut(char) { transliterator.transliterate(char.toString()) } }
            read
        }.getOrNull()
    }
    private val modelWorker = Executors.newSingleThreadExecutor()
    private val updateWorker = Executors.newSingleThreadExecutor()
    private lateinit var ledgerModel: LedgerModel
    private lateinit var speechModel: SpeechModel
    private val modelPreferences by lazy { getSharedPreferences("offline_model", MODE_PRIVATE) }
    private val appPreferences by lazy { getSharedPreferences("ui_settings", MODE_PRIVATE) }
    private val ruiLongFont by lazy {
        runCatching { Typeface.createFromAsset(assets, "fonts/ruilongxingkai.ttf") }.getOrNull()
    }
    private var attemptedModelNetwork: Network? = null
    private var modelDownloading = false
    private var speechDownloading = false
    private var attemptedSpeechNetwork: Network? = null
    private var modelDownloadProgress = 0
    private var modelDownloadMessage: String? = null
    private var updateModelDialog: ((String?) -> Unit)? = null
    private var appUpdateBusy = false
    private var appUpdateStatus = ""
    private var appUpdateAvailable = false
    private var updateMenuBadge: ((Boolean) -> Unit)? = null
    private var autoCheckedUpdateFor: String? = null
    private val connectivity by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread {
            if (started && account != null) repository.requestSync()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = runOnUiThread {
            if (!started) return@runOnUiThread
            maybeDownloadModel()
            maybeDownloadSpeech()
            updateModelDialog?.invoke(modelDownloadMessage)
        }

        override fun onLost(network: Network) = runOnUiThread {
            if (attemptedModelNetwork == network) attemptedModelNetwork = null
            if (attemptedSpeechNetwork == network) attemptedSpeechNetwork = null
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
    private val todoObserver: (String) -> Unit = { user -> runOnUiThread {
        if (started && account?.userId == user) todoPage.refresh(user)
    } }
    private val foregroundSync = object : Runnable {
        override fun run() {
            if (!started) return
            if (account != null) repository.requestSync()
            page.postDelayed(this, 45_000)
        }
    }
    private var query = LedgerQuery(YearMonth.now())
    private var tab = Tab.LEDGER
    private var lastHome = Tab.LEDGER
    private val homeScroll = mutableMapOf<Tab, Int>()
    private val todoPage by lazy {
        TodoPage(this, executor, { showDialog(it) }, { if (tab.todos) render(keepScroll = true) },
            { inDetails -> openTab(if (inDetails) Tab.TODO_DETAIL else Tab.TODO) }, ::message, repository::scheduleSync) {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_TODO_NOTIFICATIONS)
        }
    }
    private val todoHomeRefresh = Runnable { if (started && tab == Tab.TODO) render(keepScroll = true) }
    private val subpageBack by lazy { OnBackInvokedCallback(::backFromTab) }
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
    private var todoVoiceMode = false
    private var todoVoice: Pair<String, LocalDate>? = null
    private var pendingTodoDraft: TodoItem? = null
    private var voiceWork: VoiceWork? = null
    private var voicePlaceholder: View? = null
    private var deferredVoiceRender = false
    private var centeredNotice: TextView? = null
    private lateinit var page: FrameLayout
    private lateinit var root: LinearLayout

    private enum class Tab(val title: String) {
        LEDGER("账单"), TODO("待办"), TODO_DETAIL("待办详情"), STATS("统计报表"), CATEGORY_STATS("分类分析"),
        CATEGORIES("分类管理"), ACCOUNT("个人资料"), SETTINGS("设置");

        val todos get() = this == TODO || this == TODO_DETAIL
        val nested get() = this == SETTINGS || this == CATEGORY_STATS || todos
        val home get() = this == LEDGER || this == TODO
    }

    private class VoiceWork(val user: String, val query: LedgerQuery, val releasedAt: ZonedDateTime) {
        val id = UUID.randomUUID().toString()
        val date = query.day ?: releasedAt.toLocalDate()
        var entry: Entry? = null
        var category: CategorySnapshot? = null
    }

    private companion object {
        const val REQUEST_MICROPHONE = 12
        const val REQUEST_TODO_NOTIFICATIONS = 13
        const val DARK_THEME = "dark_theme"
        const val SERIF_FONT = "serif_font"
        const val FONT_FAMILY = "font_family"
        const val LARGE_TEXT = "large_text"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        loadAppearance()
        setTheme(appearanceTheme())
        super.onCreate(savedInstanceState)
        repository = LedgerRepository.get(applicationContext)
        ledgerModel = LedgerModel(applicationContext)
        speechModel = SpeechModel(applicationContext)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        root = column().apply { setBackgroundColor(Palette.background) }
        if (Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        page = FrameLayout(this).apply { addView(root, FrameLayout.LayoutParams(-1, -1)) }
        holdVoice = HoldVoice(this, page, speechWorker, speechModel::openRecognizer, { speechModel.installed },
            ::startVoiceRecognition, ::finishVoiceRecognition)
        setContentView(page)
        updateWindowAppearance()
        restoreAccount()
    }

    private fun restoreAccount() {
        if (busy) return
        renderAccountRestore()
        perform({ repository.restore() }, success = { restored ->
            account = restored
            restored?.let { activateTodos(it.userId) }
            render()
            if (restored != null) {
                refresh()
                repository.scheduleSync()
                checkAppUpdateAtLaunch()
            }
        }, failure = { renderAccountRestore(failed = true) })
    }

    private fun activateTodos(user: String) {
        todoPage.enter(user, restoreReminders = true)
        if (intent.action == OPEN_TODOS) {
            intent.action = null
            setCurrentTab(Tab.TODO)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == OPEN_TODOS && account != null) {
            intent.action = null
            openedDialog?.dismiss()
            todoPage.clearDetails()
            openTab(Tab.TODO)
        }
    }

    private fun renderAccountRestore(failed: Boolean = false) {
        root.removeAllViews()
        val content = scrollContent(24, useWeight = false).apply { gravity = Gravity.CENTER }
        content.addView(label(if (failed) "暂时无法恢复本机登录状态" else "正在恢复登录状态…", 16f, Palette.muted))
        if (failed) {
            content.space(16)
            content.addView(button("重试", primary = true, action = ::restoreAccount))
            content.space(8)
            content.addView(button("重新登录", action = ::renderLogin))
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        repository.observe(ledgerObserver)
        repository.observeTodos(todoObserver)
        page.post(foregroundSync)
        if (account != null) refresh()
        account?.userId?.let(todoPage::refresh)
        if (tab.todos) {
            render(keepScroll = true)
            showRecognizedTodo()
        }
        checkAppUpdateAtLaunch()
        attemptedModelNetwork = null
        maybeDownloadModel()
        attemptedSpeechNetwork = null
        maybeDownloadSpeech()
        if (!registered) {
            registered = runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); true }.getOrDefault(false)
        }
    }

    override fun onStop() {
        started = false
        repository.stopObserving(ledgerObserver)
        repository.stopObservingTodos(todoObserver)
        page.removeCallbacks(foregroundSync)
        page.removeCallbacks(todoHomeRefresh)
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
        setCurrentTab(Tab.LEDGER)
        todoPage.reset()
        holdVoice.cancel()
        holdVoice.releaseModel()
        speechWorker.shutdown()
        speechDownloadWorker.shutdown()
        draftWorker.shutdown()
        modelWorker.shutdown()
        updateWorker.shutdown()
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
                    error is LoginRequired -> showSignedOut(error.message.orEmpty())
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
        val notice = label("", 14f, Palette.onPrimary).apply {
            background = rectangle(Palette.primary, 16)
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
        brand.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher_adaptive)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        brand.addView(label(getString(R.string.app_name), 21f, Palette.ink, true),
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        content.addView(brand)
        content.space(28)
        content.addView(label("登录", 32f, Palette.ink, true).asHeading())
        content.space(8)
        content.addView(label("在手机记录，电脑上也能查到。", 15f, Palette.muted))
        content.space(24)
        val form = card()
        val username = field("登录名", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 40).apply {
            id = View.generateViewId()
            setAutofillHints(View.AUTOFILL_HINT_USERNAME)
        }
        val password = field("密码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 128).apply {
            id = View.generateViewId()
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            isSaveEnabled = false
        }
        form.addView(label("登录名", 14f, Palette.ink, true).apply { labelFor = username.id })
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
            if (user.isBlank() || secret.isEmpty()) {
                status.text = "请输入登录名和密码"
                return@button
            }
            hideKeyboard(password)
            password.text.clear()
            signIn(user, secret, status)
        }
        form.space(8)
        form.addView(enter, LinearLayout.LayoutParams(-1, dp(52)))
        content.addView(form)
    }

    private fun signIn(user: String, secret: String, status: TextView) {
        status.text = "正在登录…"
        perform({ repository.login(user, secret) }, success = {
            clearPage()
            account = it
            loginMessage = ""
            activateTodos(it.userId)
            render()
            refresh()
            repository.scheduleSync()
            checkAppUpdateAtLaunch()
        }, failure = { status.text = explain(it) })
    }

    private fun clearPage() {
        holdVoice.cancel()
        holdVoice.releaseModel()
        voiceMode = false
        todoVoiceMode = false
        todoVoice = null
        pendingTodoDraft = null
        todoPage.reset()
        voiceWork = null
        voicePlaceholder = null
        deferredVoiceRender = false
        appUpdateStatus = ""
        appUpdateAvailable = false
        autoCheckedUpdateFor = null
        query = LedgerQuery(YearMonth.now())
        homeScroll.clear()
        setCurrentTab(Tab.LEDGER)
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
                if (!tab.todos) render(keepScroll = true)
            } else refreshQueued = true
        }, failure = {
            loadMessage = explain(it)
            if (!tab.todos) render(keepScroll = true)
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
        val home = tab.home
        val todos = tab == Tab.TODO
        val titleRow = row().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val lead = when (tab) {
            Tab.LEDGER, Tab.TODO -> iconAction(LedgerIcon.MENU, "打开菜单", false) { openMenu(current) }
            Tab.TODO_DETAIL -> iconAction(LedgerIcon.BACK, "返回待办", false, action = ::backFromTab)
            Tab.SETTINGS -> iconAction(LedgerIcon.BACK, "返回侧栏", false, action = ::backFromTab)
            Tab.CATEGORY_STATS -> iconAction(LedgerIcon.BACK, "返回统计报表", false, action = ::backFromTab)
            else -> iconAction(LedgerIcon.BACK, "返回账目", false, action = ::backFromTab)
        }
        titleRow.addView(lead, LinearLayout.LayoutParams(dp(48), dp(48)))
        if (home) {
            titleRow.addView(homeTabs(), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        } else {
            titleRow.addView(FrameLayout(this).apply {
                addView(label(tab.title, 25f, Palette.ink, true).asHeading(),
                    FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        }
        if (tab == Tab.LEDGER) {
            titleRow.addView(iconAction(LedgerIcon.TAG, "分类管理", visibleLabel = false) { openTab(Tab.CATEGORIES) })
            titleRow.addView(iconAction(LedgerIcon.CHART, "统计", visibleLabel = false) { openTab(Tab.STATS) })
        } else if (todos) {
            titleRow.addView(iconAction(LedgerIcon.CHECKED, "已完成", visibleLabel = false) {
                todoPage.browse(TodoPage.BrowseMode.COMPLETED)
            })
            titleRow.addView(iconAction(LedgerIcon.LIST, "全部待办", visibleLabel = false) {
                todoPage.browse(TodoPage.BrowseMode.ALL)
            })
        } else if (tab == Tab.TODO_DETAIL) {
            titleRow.addView(iconAction(LedgerIcon.TRASH, "删除待办", visibleLabel = false) { todoPage.deleteDetail() })
        } else if (tab == Tab.STATS || tab == Tab.CATEGORY_STATS || tab == Tab.CATEGORIES) {
            titleRow.addView(iconAction(LedgerIcon.SYNC, "刷新", false) { repository.scheduleSync(); refresh() })
        }
        root.addView(titleRow)
        val body = scrollContent(16)
        if (!tab.todos && tab != Tab.ACCOUNT && tab != Tab.SETTINGS && loadMessage.isNotBlank()) {
            body.addView(label(loadMessage, 13f, Palette.amber))
            body.space(8)
        }
        when (tab) {
            Tab.LEDGER -> renderLedger(body)
            Tab.TODO -> todoPage.draw(body, current.userId, todoVoice != null)
            Tab.TODO_DETAIL -> todoPage.drawDetails(body)
            Tab.STATS -> renderStats(body)
            Tab.CATEGORY_STATS -> renderCategoryStats(body)
            Tab.CATEGORIES -> renderProfile(body)
            Tab.ACCOUNT -> renderAccount(body, current)
            Tab.SETTINGS -> renderSettings(body)
        }
        if (offset > 0) scroll?.let { view -> view.post { view.scrollTo(0, offset) } }
        if (tab.todos) todoPage.undoBar()?.let { notice ->
            root.addView(notice, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(16), 0, dp(16), if (home) 0 else dp(12))
            })
        }
        if (home) {
            val footer = row().apply {
                setBackgroundColor(Palette.background)
                setPadding(dp(16), dp(8), dp(16), dp(12))
            }
            val filtered = !todos && (query.kind.isNotEmpty() || query.category.isNotEmpty() || query.search.isNotEmpty())
            val search = if (todos) "搜索待办" else if (filtered) "已筛选" else "搜索"
            footer.addView(iconAction(LedgerIcon.SEARCH, search, visibleLabel = false) {
                if (todos) todoPage.browse(TodoPage.BrowseMode.SEARCH) else filterDialog()
            }.apply {
                if (filtered) background = actionSurface(Palette.heroHighlight, 28)
            }, LinearLayout.LayoutParams(dp(52), dp(56)))
            footer.addView(recordActions(todos), LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginStart = dp(8) })
            root.addView(footer)
        }
        page.removeCallbacks(todoHomeRefresh)
        if (todos && started) {
            val now = ZonedDateTime.now()
            val currentTime = now.toInstant()
            val nextDay = now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant()
            val nextRefresh = minOf(nextDay, todoPage.nextHomeExpiry(currentTime) ?: nextDay)
            page.postDelayed(todoHomeRefresh, (nextRefresh.toEpochMilli() - currentTime.toEpochMilli()).coerceAtLeast(1L))
        }
    }

    private fun homeTabs() = row().apply {
        for (target in listOf(Tab.LEDGER, Tab.TODO)) {
            val active = target == tab
            addView(FrameLayout(context).apply {
                minimumHeight = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(2), 0, dp(4), 0)
                background = actionSurface(Color.TRANSPARENT, 10)
                addView(label(target.title, if (active) 25f else 18f, if (active) Palette.ink else Palette.muted, true).apply {
                    setSingleLine()
                    if (active) {
                        setPadding(dp(1), 0, dp(1), dp(3))
                        background = SketchUnderline(Palette.marker, dp(13).toFloat())
                    }
                }, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
                isSelected = active
                contentDescription = target.title
                asButton { if (!active) openTab(target) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
    }

    private fun recordActions(todos: Boolean) = row().apply {
        val voice = if (todos) todoVoiceMode else voiceMode
        val fill = if (voice) 0xFF53402E.toInt() else Palette.primary
        background = rectangle(fill, 24)
        setPadding(dp(3), 0, dp(4), 0)
        val record = row().apply {
            background = actionSurface(fill, 22, lightInk = true)
            setPadding(dp(6), 0, dp(4), 0)
            val icon = if (voice) LedgerIcon.VOICE else LedgerIcon.ADD
            val labelText = if (todos) {
                if (voice) "按住说待办" else "新增待办"
            } else if (voice) "按住记录语音" else "记一笔"
            addView(iconBadge(icon, Palette.onDark, if (voice) 0xFF725636.toInt() else 0xFF50433A.toInt(), 21, 18),
                LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(label(labelText, 17f, Palette.onPrimary, true).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, -2, 1f))
            contentDescription = labelText
            if (!voice) asButton { if (todos) todoPage.edit() else entryDialog() }
            else if (voiceWork == null && todoVoice == null) wireHoldToRecord(this)
            else {
                isEnabled = false
                alpha = .65f
            }
        }
        addView(record, LinearLayout.LayoutParams(0, -1, 1f))
        val icon = if (voice) LedgerIcon.KEYBOARD else LedgerIcon.VOICE
        val title = if (todos) {
            if (voice) "切换到手动待办" else "切换到语音待办"
        } else if (voice) "切换到手动记账" else "切换到语音记账"
        addView(iconAction(icon, title, visibleLabel = false) {
            if (todos) todoVoiceMode = !voice else voiceMode = !voice
            deferredVoiceRender = false
            if (!voice) {
                if (!todos || account?.userId?.let(::canUseOnlineSpeech) != true) ensureSpeechModel()
                if (!todos) prepareOfflineModel()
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
        val user = account?.userId ?: return false
        val enabled = if (tab == Tab.TODO) todoVoiceMode else tab == Tab.LEDGER && voiceMode
        if (!started || isFinishing || isDestroyed || !enabled ||
            holdVoice.active || voiceWork != null || todoVoice != null || openedDialog?.isShowing == true) return false
        if (tab == Tab.TODO && !todoPage.ready) {
            message("待办尚未加载")
            return false
        }
        val online = canUseOnlineSpeech(user)
        if (!online && !ensureSpeechModel()) return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
            return false
        }
        val transcribeOnline: ((ShortArray, () -> Boolean) -> String?)? = if (online) {
            { audio, notCancelled ->
                repository.transcribeVoice(audio, user) { notCancelled() && canUseOnlineSpeech(user) }
            }
        } else null
        return holdVoice.begin(anchor, transcribeOnline)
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
        if (requestCode == REQUEST_TODO_NOTIFICATIONS) {
            if (results.isNotEmpty() && results.first() != PackageManager.PERMISSION_GRANTED) message("允许通知后才能收到待办提醒")
            return
        }
        if (requestCode != REQUEST_MICROPHONE) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (tab == Tab.TODO && todoVoiceMode) message("按住「按住说待办」开始录音")
            else if (voiceMode) message("按住「按住记录语音」开始录音")
        } else if (results.isNotEmpty()) {
            message("允许麦克风权限后即可语音录入，也可以手动添加")
        }
    }

    private fun startVoiceRecognition() {
        val current = account ?: return
        if (tab == Tab.TODO) {
            todoVoice = current.userId to LocalDate.now()
            deferredVoiceRender = false
            render(keepScroll = true)
            return
        }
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
        todoVoice?.let { (user, today) ->
            todoVoice = null
            if (isFinishing || isDestroyed || account?.userId != user) return
            if (tab.home) render(keepScroll = true)
            if (result.exceptionOrNull() is OnlineSpeechUnavailable) {
                if (started) centeredMessage("在线语音识别暂不可用，请检查网络或下载离线语音模型")
                return
            }
            val draft = todoFromSpeech(result.getOrDefault(""), today)
            if (draft == null) {
                if (started) centeredMessage("啊哦，什么也没听到。")
                return
            }
            pendingTodoDraft = draft
            showRecognizedTodo()
            return
        }
        val work = voiceWork ?: return
        if (isFinishing || isDestroyed || account?.userId != work.user) return
        if (result.exceptionOrNull() is OnlineSpeechUnavailable) {
            discardVoice(work, "在线语音识别暂不可用，请检查网络或下载离线语音模型")
            return
        }
        val text = result.getOrDefault("")
        if (text.isBlank()) {
            discardVoice(work, "啊哦，什么也没听到。")
            return
        }
        val snapshot = categories.toList()
        val draft = VoiceDraftParser.parse(text, work.releasedAt.toLocalDate(), work.query.day, snapshot, voicePronunciation)
        if (!draft.readyToSave) {
            discardVoice(work, if (draft.hasSeveralEntries) "听到多个金额，请每次说一笔。" else "没有识别到可记账的信息。")
            return
        }
        val modelInstalled = ledgerModel.installed
        val choices = if (modelInstalled) VoiceDraftParser.parentChoices(draft, snapshot, voicePronunciation) else emptyList()
        if (!modelInstalled || (choices.isEmpty() && draft.activityFragments().isEmpty() && !draft.canInferParent(snapshot))) {
            acceptVoiceDraft(work, draft, snapshot)
        } else draftWorker.execute {
            val enhanced = runCatching { ledgerModel.supplement(draft, snapshot, choices) }.getOrDefault(draft)
            runOnUiThread { acceptVoiceDraft(work, enhanced, snapshot) }
        }
    }

    private fun showRecognizedTodo() {
        if (!started || isFinishing || isDestroyed || tab != Tab.TODO || openedDialog?.isShowing == true) return
        val draft = pendingTodoDraft ?: return
        pendingTodoDraft = null
        todoPage.edit(draft = draft)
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

    private fun ensureSpeechModel(): Boolean {
        if (!speechModel.supported) {
            centeredMessage("当前设备不支持离线语音引擎")
            return false
        }
        if (speechModel.installed) return true
        if (speechDownloading) {
            centeredMessage(if (speechModel.bytesComplete) "正在校验语音模型" else "语音模型正在下载")
            return false
        }
        val unmetered = speechModel.network(unmetered = true)
        val current = speechModel.network(unmetered = false)
        when {
            speechModel.bytesComplete -> startSpeechDownload(null, unmetered = true, requested = true)
            unmetered != null -> startSpeechDownload(unmetered, unmetered = true, requested = true)
            current != null -> confirmSpeechDownload(current)
            speechModel.downloadedBytes > 0 -> centeredMessage("连上 Wi-Fi 后会继续下载语音模型")
            else -> centeredMessage("语音模型还没下载，连上 Wi-Fi 后会自动下载")
        }
        return false
    }

    private fun confirmSpeechDownload(network: Network) {
        val remaining = speechModel.downloadSize - speechModel.downloadedBytes
        val size = Formatter.formatShortFileSize(this, remaining)
        val dialog = AlertDialog.Builder(this).setTitle("下载语音模型")
            .setMessage("当前网络可能消耗移动流量，还需下载约 $size。")
            .setNegativeButton("等 Wi-Fi", null)
            .setPositiveButton("使用流量下载") { _, _ ->
                if (speechModel.installed || speechDownloading) return@setPositiveButton
                val unmetered = speechModel.network(unmetered = true)
                when {
                    unmetered != null -> startSpeechDownload(unmetered, unmetered = true, requested = true)
                    speechModel.network(unmetered = false) == network -> startSpeechDownload(network, unmetered = false, requested = true)
                    else -> centeredMessage("网络已变化，请重新尝试语音记账")
                }
            }.create()
        showDialog(dialog)
    }

    private fun maybeDownloadSpeech() {
        if (!started || isFinishing || isDestroyed || speechDownloading || !speechModel.supported || speechModel.installed) return
        if (speechModel.bytesComplete) {
            startSpeechDownload(null, unmetered = true)
            return
        }
        val network = speechModel.network(unmetered = true)
        if (network == null) {
            attemptedSpeechNetwork = null
            return
        }
        if (attemptedSpeechNetwork == network) return
        startSpeechDownload(network, unmetered = true)
    }

    private fun startSpeechDownload(network: Network?, unmetered: Boolean, requested: Boolean = false) {
        attemptedSpeechNetwork = network
        speechDownloading = true
        updateModelDialog?.invoke(modelDownloadMessage)
        if (requested) centeredMessage(when {
            speechModel.bytesComplete -> "正在校验已下载的语音模型"
            speechModel.downloadedBytes > 0 -> "正在继续下载语音模型"
            else -> "正在下载语音模型"
        })
        speechDownloadWorker.execute {
            val result = runCatching { speechModel.download(network, unmetered) }
            runOnUiThread {
                speechDownloading = false
                if (!started || isFinishing || isDestroyed) return@runOnUiThread
                updateModelDialog?.invoke(modelDownloadMessage)
                if (requested && result.isFailure && !speechModel.installed) centeredMessage("语音模型下载未完成，请稍后重试")
                if (network != null) maybeDownloadSpeech()
            }
        }
    }

    private fun prepareOfflineModel() {
        if (!ledgerModel.supported || ledgerModel.installed) return
        modelPreferences.edit().putBoolean("prepare_on_unmetered", true).apply()
        if (!modelDownloading) attemptedModelNetwork = null
        maybeDownloadModel()
    }

    private fun maybeDownloadModel() {
        if (!started || isFinishing || isDestroyed || modelDownloading || !ledgerModel.supported || ledgerModel.installed) return
        if (ledgerModel.bytesComplete) {
            startModelDownload(verifyOnly = true)
            return
        }
        if (!modelPreferences.getBoolean("prepare_on_unmetered", false)) return
        val network = ledgerModel.automaticNetwork()
        if (network == null) {
            attemptedModelNetwork = null
            return
        }
        if (attemptedModelNetwork == network) return
        attemptedModelNetwork = network
        startModelDownload(network)
    }

    private fun startModelDownload(network: Network? = null, verifyOnly: Boolean = false) {
        if (modelDownloading || !ledgerModel.supported || ledgerModel.installed) return
        modelDownloading = true
        modelDownloadMessage = null
        modelDownloadProgress = ledgerModel.downloadProgress
        updateModelDialog?.invoke(null)
        modelWorker.execute {
            val result = runCatching {
                ledgerModel.download(network, verifyOnly) { percent ->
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

    private fun showOfflineModels() {
        val qwenStatus = label("", 14f, Palette.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val speechStatus = label("", 14f, Palette.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val form = formBody().apply {
            addView(label(LedgerModel.NAME, 16f, Palette.ink, true).asHeading())
            space(4)
            addView(qwenStatus)
            space(16)
            addView(label(SpeechModel.NAME, 16f, Palette.ink, true).asHeading())
            space(4)
            addView(speechStatus)
        }
        val dialog = AlertDialog.Builder(this).setTitle("离线模型").setView(formScroll(form))
            .setNegativeButton("关闭", null).setPositiveButton("下载 Qwen", null).create()
        showDialog(dialog)
        val download = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val size = Formatter.formatShortFileSize(this, ledgerModel.downloadSize)
        fun update(statusOverride: String? = null) {
            qwenStatus.text = "文字分析 · " + (statusOverride ?: when {
                !ledgerModel.supported -> "此设备使用本机规则提取账目。"
                ledgerModel.installed -> "已就绪，可离线推荐分类。"
                modelDownloading && modelDownloadProgress == 100 -> "正在校验模型…"
                modelDownloading -> "正在下载 · $modelDownloadProgress%"
                ledgerModel.downloadProgress > 0 -> "已保留 ${ledgerModel.downloadProgress}%，可以继续下载。"
                ledgerModel.automaticNetwork() == null -> "约 $size，将在可用的非计费网络上自动下载。"
                else -> "约 $size。下载后可离线推荐分类。"
            })
            speechStatus.text = "语音转写 · " + when {
                !speechModel.supported -> "当前设备不支持"
                speechModel.installed -> "已就绪"
                speechDownloading && speechModel.bytesComplete -> "正在校验"
                speechDownloading -> "正在下载"
                speechModel.downloadedBytes > 0 -> "等待续传"
                else -> "待下载"
            }
            download.visibility = if (ledgerModel.supported && !ledgerModel.installed && !modelDownloading) View.VISIBLE else View.GONE
            download.text = if (ledgerModel.downloadProgress > 0) "继续下载 Qwen" else "下载 Qwen"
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
        } else if (account != null && tab != Tab.LEDGER) backFromTab()
        else super.onBackPressed()
    }

    private fun backFromTab() {
        if (tab == Tab.TODO_DETAIL) {
            todoPage.backFromDetail()
            return
        }
        if (tab == Tab.CATEGORY_STATS) {
            openTab(Tab.STATS)
            return
        }
        val returnToMenu = tab == Tab.SETTINGS
        openTab(if (tab == Tab.TODO) Tab.LEDGER else lastHome)
        if (returnToMenu) account?.let(::openMenu)
    }

    private fun setCurrentTab(next: Tab) {
        if (Build.VERSION.SDK_INT >= 33 && next.nested != tab.nested) {
            if (next.nested) {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, subpageBack)
            } else {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(subpageBack)
            }
        }
        tab = next
        if (next.home) lastHome = next
    }

    private fun openTab(next: Tab) {
        if (holdVoice.isHolding) holdVoice.cancel()
        deferredVoiceRender = false
        if (tab.home) homeScroll[tab] = scroll?.scrollY ?: 0
        setCurrentTab(next)
        render()
        homeScroll[next]?.takeIf { it > 0 }?.let { offset ->
            scroll?.let { view -> view.post { view.scrollTo(0, offset) } }
        }
        if (next == Tab.TODO) page.post(::showRecognizedTodo)
        if ((next == Tab.STATS || next == Tab.CATEGORY_STATS) && report == null) refresh()
        if (next == Tab.ACCOUNT && account != null) {
            executor.execute {
                val updated = runCatching { repository.profile() }.getOrNull() ?: return@execute
                runOnUiThread {
                    if (isDestroyed || isFinishing || account?.userId != updated.userId) return@runOnUiThread
                    if (account?.displayName != updated.displayName || account?.accountNumber != updated.accountNumber) {
                        account = updated
                        if (tab == Tab.ACCOUNT) render(keepScroll = true)
                    }
                }
            }
        }
    }

    private fun openMenu(current: Session) {
        val dialog = Dialog(this)
        val menu = column().apply {
            setBackgroundColor(Palette.background)
            setPadding(dp(18), dp(24), dp(18), dp(16))
        }
        menu.addView(label(getString(R.string.app_name), 24f, Palette.ink, true).asHeading())
        menu.space(16)
        menu.addView(row().apply {
            minimumHeight = dp(48)
            setPadding(dp(8), 0, dp(7), 0)
            background = actionSurface(Color.TRANSPARENT, 12)
            addView(IconView(context, LedgerIcon.PERSON, Palette.muted), LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(label(current.profileName, 16f, Palette.ink, true).apply {
                maxWidth = dp(156)
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8); marginEnd = dp(5) })
            addView(IconView(context, LedgerIcon.RIGHT, Palette.muted), LinearLayout.LayoutParams(dp(16), dp(16)))
            contentDescription = "个人账户，${current.profileName}"
            asButton { dialog.dismiss(); openTab(Tab.ACCOUNT) }
        }, LinearLayout.LayoutParams(-2, -2))
        menu.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        lateinit var settingsIcon: IconView
        val settings = iconAction(LedgerIcon.SETTINGS, "设置", configureIcon = { settingsIcon = this }) {
            dialog.dismiss()
            openTab(Tab.SETTINGS)
        }
        val refreshBadge: (Boolean) -> Unit = { available ->
            settingsIcon.showUpdateDot = available
            settings.contentDescription = if (available) "设置，有可用更新" else "设置"
        }
        updateMenuBadge = refreshBadge
        refreshBadge(appUpdateAvailable)
        menu.addView(settings)
        dialog.setContentView(menu)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.35f)
            setGravity(Gravity.START or Gravity.TOP)
        }
        showDialog(dialog) { if (updateMenuBadge === refreshBadge) updateMenuBadge = null }
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * .82f).toInt().coerceAtMost(dp(360)), -1)
    }

    private fun renderAccount(body: LinearLayout, current: Session) {
        body.space(12)
        body.addView(iconBadge(LedgerIcon.PERSON, Palette.accent, Palette.heroHighlight, 34, 24),
            LinearLayout.LayoutParams(dp(64), dp(64)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        body.space(24)

        fun detail(title: String, value: String = "", icon: LedgerIcon? = null, action: (() -> Unit)? = null) = row().apply {
            minimumHeight = dp(54)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            addView(label(title, 15f, Palette.ink, true))
            addView(label(value, 14f, Palette.muted).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
            if (icon != null) addView(IconView(context, icon, Palette.muted),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) })
            if (action != null) {
                background = actionSurface(Color.TRANSPARENT, 12)
                asButton(action)
            }
        }

        body.addView(column().apply {
            background = rectangle(Palette.paper)
            if (current.displayName != null) {
                addView(detail("用户名", current.profileName, LedgerIcon.RIGHT) { showDisplayNameDialog(current.profileName) })
            } else addView(detail("用户名", current.profileName))
            if (current.username != current.profileName) addView(detail("登录名", current.username))
            val number = current.accountNumber
            if (number != null) {
                addView(detail("用户 ID", number, LedgerIcon.COPY) {
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("用户 ID", number))
                    if (Build.VERSION.SDK_INT < 33) message("已复制用户 ID")
                }.apply { contentDescription = "复制用户 ID，$number" })
            } else addView(detail("用户 ID", "暂未取得"))
        })
        body.space(12)
        body.addView(column().apply {
            background = rectangle(Palette.paper)
            addView(detail("修改密码", icon = LedgerIcon.RIGHT, action = ::showPasswordDialog))
        })
        body.space(20)
        body.addView(button("退出登录", action = ::logout))
    }

    private fun showDisplayNameDialog(name: String) {
        val form = formBody()
        val input = field("用户名").apply { setText(name); setSelection(text.length) }
        val status = label("", 13f, Palette.amber).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        form.addView(input)
        form.space(8)
        form.addView(status)
        val dialog = AlertDialog.Builder(this).setTitle("修改用户名").setView(formScroll(form))
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        showDialog(dialog)
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            if (busy) {
                status.text = "请稍候再试"
                return@setOnClickListener
            }
            val updated = input.text.toString().trim()
            if (updated.codePointCount(0, updated.length) !in 1..40) {
                status.text = "用户名须为 1–40 个字符"
                return@setOnClickListener
            }
            if (updated == name) {
                dialog.dismiss()
                return@setOnClickListener
            }
            hideKeyboard(input)
            save.isEnabled = false
            status.text = "正在保存…"
            perform({ repository.changeDisplayName(updated) }, success = {
                account = it
                dialog.dismiss()
                render(keepScroll = true)
            }, failure = {
                save.isEnabled = true
                status.text = explain(it)
            })
        }
    }

    private fun loadAppearance() {
        Palette.night = appPreferences.getBoolean(DARK_THEME, false)
        val previousFont = if (appPreferences.getBoolean(SERIF_FONT, false)) AppFont.SERIF else AppFont.SYSTEM
        val fontName = appPreferences.getString(FONT_FAMILY, previousFont.name)
        AppTypography.ruiLong = ruiLongFont
        AppTypography.font = availableFonts().firstOrNull { it.name == fontName } ?: AppFont.SYSTEM
        AppTypography.large = appPreferences.getBoolean(LARGE_TEXT, false)
    }

    private fun availableFonts() = AppFont.entries.filter { it != AppFont.RUI_LONG || ruiLongFont != null }

    private fun appearanceTheme() = when {
        Palette.night && AppTypography.font == AppFont.SERIF -> R.style.Theme_SuijiDarkSerif
        Palette.night -> R.style.Theme_SuijiDark
        AppTypography.font == AppFont.SERIF -> R.style.Theme_SuijiSerif
        else -> R.style.Theme_Suiji
    }

    @Suppress("DEPRECATION")
    private fun updateWindowAppearance() {
        window.setBackgroundDrawable(ColorDrawable(Palette.background))
        window.statusBarColor = Palette.background
        window.navigationBarColor = Palette.background
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (Palette.night) 0 else bars, bars)
        } else {
            val bars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = (window.decorView.systemUiVisibility and bars.inv()) or
                (if (Palette.night) 0 else bars)
        }
    }

    private fun onlineSpeechPreference(user: String) = "online_speech_$user"

    private fun canUseOnlineSpeech(user: String) =
        appPreferences.getBoolean(onlineSpeechPreference(user), false) && speechModel.network(unmetered = false) != null

    private fun renderSettings(body: LinearLayout) {
        body.addView(column().apply {
            background = rectangle(Palette.paper, 18)
            setPadding(dp(16), dp(8), dp(16), dp(16))
            addView(row().apply {
                addView(label("主题", 15f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
                val icon = if (Palette.night) LedgerIcon.MOON else LedgerIcon.SUN
                val title = if (Palette.night) "切换到浅色主题" else "切换到深色主题"
                addView(iconAction(icon, title, visibleLabel = false) {
                    setAppearance(DARK_THEME, !Palette.night)
                }.apply { background = actionSurface(Palette.soft, 24) })
            })
            space(14)
            addView(label("字体", 15f, Palette.ink, true))
            space(8)
            val fonts = availableFonts()
            addView(appearanceOptions(fonts.map(AppFont::title), fonts.indexOf(AppTypography.font)) { index ->
                appPreferences.edit().putString(FONT_FAMILY, fonts[index].name).apply()
                updateAppearance()
            })
            space(14)
            addView(label("字号", 15f, Palette.ink, true))
            space(8)
            addView(appearanceOptions(listOf("标准", "大号"), if (AppTypography.large) 1 else 0) { index ->
                setAppearance(LARGE_TEXT, index == 1)
            })
        })
        account?.let { current ->
            val key = onlineSpeechPreference(current.userId)
            body.space(12)
            body.addView(column().apply {
                background = rectangle(Palette.paper, 18)
                setPadding(dp(16), dp(8), dp(16), dp(12))
                addView(Switch(this@MainActivity).apply {
                    text = "在线语音识别"
                    setTextColor(Palette.ink)
                    minimumHeight = dp(48)
                    isChecked = appPreferences.getBoolean(key, false)
                    setOnCheckedChangeListener { _, checked -> appPreferences.edit().putBoolean(key, checked).apply() }
                })
                addView(label("开启后，联网时将你松手提交的录音经随记服务器发送给 DeepSeek 转写。请用离线模式记录涉及隐私的内容。", 13f, Palette.muted))
                addView(label("DeepSeek 开放平台隐私政策", 13f, Palette.green).apply {
                    minimumHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL
                    asButton {
                        val url = Uri.parse("https://cdn.deepseek.com/policies/zh-CN/deepseek-open-platform-privacy-policy.html")
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                            .onFailure { centeredMessage("无法打开隐私政策") }
                    }
                })
            })
        }
        body.space(12)
        body.addView(button("离线模型", action = ::showOfflineModels))
        body.space(20)
        body.addView(label("关于随记", 14f, Palette.ink, true).asHeading())
        body.space(4)
        body.addView(label("Personal Agent · ${BuildConfig.VERSION_NAME}", 13f, Palette.muted))
        if (BuildConfig.UPDATE_PUBLIC_KEY.isNotEmpty() && account != null) {
            body.space(12)
            body.addView(button("检查更新") { checkForAppUpdate() }.apply { isEnabled = !appUpdateBusy })
            if (appUpdateStatus.isNotBlank()) {
                body.space(8)
                body.addView(label(appUpdateStatus, 13f, Palette.muted).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
            }
        }
    }

    private fun appearanceOptions(names: List<String>, selected: Int, choose: (Int) -> Unit) = row().apply {
        names.forEachIndexed { index, name ->
            addView(button(name, primary = index == selected) {
                if (index != selected) choose(index)
            }.apply { isSelected = index == selected }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 0) marginStart = dp(8)
            })
        }
    }

    private fun updateStatus(text: String, busy: Boolean = false) {
        appUpdateBusy = busy
        appUpdateStatus = text
        if (tab == Tab.SETTINGS && !isDestroyed && !isFinishing) render(keepScroll = true)
    }

    private fun checkAppUpdateAtLaunch() {
        val user = account?.userId ?: return
        if (!started || BuildConfig.UPDATE_PUBLIC_KEY.isEmpty() || appUpdateBusy || autoCheckedUpdateFor == user) return
        autoCheckedUpdateFor = user
        checkForAppUpdate(interactive = false)
    }

    private fun checkForAppUpdate(interactive: Boolean = true) {
        val user = account?.userId ?: return
        if (appUpdateBusy) return
        updateStatus(if (interactive) "正在检查更新…" else "", busy = true)
        updateWorker.execute {
            val result = runCatching { repository.checkAppUpdate(user) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (account?.userId != user) { updateStatus(""); return@runOnUiThread }
                result.fold(onSuccess = { update ->
                    appUpdateAvailable = update != null
                    updateMenuBadge?.invoke(appUpdateAvailable)
                    updateStatus(if (interactive && update == null) "暂无可用更新" else "")
                    if (interactive && tab == Tab.SETTINGS && update != null) showAppUpdate(update, user)
                }, onFailure = { error ->
                    val status = error.message?.takeIf { error is ApiFailure || error is LoginRequired || error is IllegalArgumentException }
                        ?: "更新检查失败，请稍后重试"
                    updateStatus(if (interactive) status else "")
                })
            }
        }
    }

    private fun showAppUpdate(update: AppUpdate, user: String) {
        val form = formBody()
        form.addView(label("安装包 ${Formatter.formatShortFileSize(this, update.size)}", 14f, Palette.muted))
        if (update.notes.isNotBlank()) {
            form.space(8)
            form.addView(label(update.notes))
        }
        val dialog = AlertDialog.Builder(this).setTitle("更新到 ${update.versionName}").setView(formScroll(form))
            .setNegativeButton("稍后", null).setPositiveButton("下载并安装", null).create()
        showDialog(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (appUpdateBusy || account?.userId != user) return@setOnClickListener
            if (!packageManager.canRequestPackageInstalls()) {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                    .onSuccess { message("允许随记安装应用后，返回继续更新") }
                    .onFailure { message("请在系统设置中允许随记安装应用") }
                return@setOnClickListener
            }
            dialog.dismiss()
            installAppUpdate(update, user)
        }
    }

    private fun installAppUpdate(update: AppUpdate, user: String) {
        updateStatus("正在下载和验证安装包…", busy = true)
        updateWorker.execute {
            val prepared = runCatching { repository.prepareAppUpdate(update, user) }
            runOnUiThread {
                val id = prepared.getOrNull()
                if (isDestroyed || isFinishing || account?.userId != user || !started) {
                    id?.let { runCatching { packageManager.packageInstaller.abandonSession(it) } }
                    updateStatus("")
                    return@runOnUiThread
                }
                val result = prepared.mapCatching { UpdateInstallReceiver.commit(this, it) }
                if (result.isSuccess) updateStatus("请在系统界面确认安装")
                else {
                    id?.let { runCatching { packageManager.packageInstaller.abandonSession(it) } }
                    val error = result.exceptionOrNull()
                    val status = error?.message?.takeIf { error is ApiFailure || error is LoginRequired || error is IllegalArgumentException }
                        ?: "更新失败，请稍后重试"
                    updateStatus(status)
                    if (tab != Tab.SETTINGS) message(status)
                }
            }
        }
    }

    private fun setAppearance(key: String, enabled: Boolean) {
        appPreferences.edit().putBoolean(key, enabled).apply()
        updateAppearance()
    }

    private fun updateAppearance() {
        loadAppearance()
        theme.setTo(resources.newTheme().apply { applyStyle(appearanceTheme(), true) })
        root.setBackgroundColor(Palette.background)
        updateWindowAppearance()
        render(keepScroll = true)
    }

    private fun showDialog(dialog: Dialog, onDismiss: () -> Unit = {}) {
        openedDialog = dialog
        dialog.setOnDismissListener {
            if (openedDialog === dialog) openedDialog = null
            onDismiss()
            if (pendingTodoDraft != null) page.post(::showRecognizedTodo)
        }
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
        val textColor = if (onHero) Palette.heroMuted else Palette.ink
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

    private fun renderLedger(body: LinearLayout) {
        val hero = column().apply {
            background = rectangle(Palette.hero, 24)
            val vertical = dp(if (calendarExpanded) 10 else 16)
            setPadding(dp(16), vertical, dp(16), vertical)
        }
        val totals = report?.optJSONObject("totals")
        val top = row()
        top.addView(monthControl(true))
        hero.addView(top)
        fun totalAmount(key: String, size: Int) = label(totals?.let { "¥ " + money(it.exact(key)) } ?: "—",
            size.toFloat(), if (key == "income") Palette.green else Palette.ink, true).apply {
                if (size == 39) typeface = AppTypography.typeface(Typeface.BOLD)
                useFixedWidthNumbers()
                setSingleLine()
                autoSizeAppText(12, size)
            }
        if (calendarExpanded) {
            hero.space(8)
            val summary = row()
            listOf("expense" to "本月净支出", "income" to "本月收入").forEach { (key, name) ->
                summary.addView(column().apply {
                    addView(label(name, 12f, Palette.heroMuted, true))
                    addView(totalAmount(key, 19), LinearLayout.LayoutParams(-1, textDp(25)))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            hero.addView(summary)
        } else {
            hero.space(16)
            hero.addView(label("本月净支出", 13f, Palette.heroMuted, true))
            hero.addView(totalAmount("expense", 39), LinearLayout.LayoutParams(-1, textDp(54)))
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
        val syncLabel = when {
            syncState.needsLogin -> "同步需重新登录"
            syncState.conflicts.isNotEmpty() -> "${syncState.conflicts.size} 项同步冲突 · 查看"
            syncState.queued > 0 -> "${syncState.queued} 项待同步"
            else -> null
        }
        if (syncLabel != null) {
            body.addView(button(syncLabel) { pendingDialog() })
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
            val prefix = if (date == today) "今天 · " else ""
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
            autoSizeAppText(9, 12)
        }, LinearLayout.LayoutParams(textDp(43), -2))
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

    private fun entryRow(entry: Entry, time: String?, beforeOpen: () -> Unit = {}): View {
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
        line.asButton {
            beforeOpen()
            if (conflict == null) entryDialog(entry) else conflictDialog(conflict)
        }
        return line
    }

    private fun renderStats(body: LinearLayout) {
        monthPicker(body)
        body.space(12)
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
        body.space(20)
        body.addView(row().apply {
            minimumHeight = dp(56)
            setPadding(dp(16), dp(6), dp(14), dp(6))
            background = actionSurface(Palette.paper, 16)
            addView(label("分类分析", 16f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(IconView(this@MainActivity, LedgerIcon.RIGHT, Palette.muted), LinearLayout.LayoutParams(dp(19), dp(19)))
            asButton { openTab(Tab.CATEGORY_STATS) }
        })
    }

    private fun renderCategoryStats(body: LinearLayout) {
        monthPicker(body)
        body.space(12)
        kindTabs(body, statsKind) { next ->
            statsKind = next
            render()
        }
        body.space(12)
        val isExpense = statsKind == "expense"
        body.addView(row().apply {
            addView(label(if (isExpense) "支出去向" else "收入来源", 18f, Palette.ink, true).asHeading(),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(button(if (level == "parent") "查看细分类" else "汇总到大类") {
                if (!busy) {
                    level = if (level == "parent") "detail" else "parent"
                    report = null
                    render()
                    refresh()
                }
            })
        })
        body.space(8)
        body.addView(groupCard(report?.array(if (isExpense) "expenseGroups" else "incomeGroups")?.objects().orEmpty(),
            report?.optJSONObject("totals")?.exact(statsKind), isExpense))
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
            addView(label(if (isExpense) "所选月份还没有支出" else "所选月份还没有收入", 14f, Palette.muted))
            return@apply
        }
        val rows = groups.map { it.getString("name") to it.exact("amount") }
        val shareTotal = rows.fold(BigInteger.ZERO) { sum, (_, amount) -> sum + amount.max(BigInteger.ZERO) }
        val hues = listOf(Palette.green, Palette.amber, 0xFF5780A6.toInt(), 0xFF8874AA.toInt(),
            0xFFC47784.toInt(), 0xFF78934D.toInt(), 0xFFC3924D.toInt(), 0xFF5D999D.toInt())
        fun color(index: Int) = hues[index % hues.size]
        if (shareTotal.signum() > 0) {
            val slices = rows.mapIndexedNotNull { index, (_, amount) ->
                if (amount.signum() > 0) (amount.toDouble() / shareTotal.toDouble()).toFloat() to color(index) else null
            }
            addView(CategoryDonut(this@MainActivity, slices), LinearLayout.LayoutParams(-1, dp(164)))
        }
        if (isExpense && rows.any { (_, amount) -> amount.signum() < 0 }) {
            addView(label("占比按正净支出计算，净退款单列。", 12f, Palette.muted))
        }
        rows.forEachIndexed { index, (name, amount) ->
            addView(row().apply {
                minimumHeight = dp(52)
                setPadding(dp(4), dp(5), 0, dp(5))
                background = actionSurface(Palette.paper, 12)
                addView(View(context).apply { background = rectangle(if (amount.signum() > 0) color(index) else Palette.muted, 5) },
                    LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(9) })
                addView(label(name, 14f, Palette.ink, true), LinearLayout.LayoutParams(0, -2, 1f))
                val figures = column().apply {
                    gravity = Gravity.END
                    setPadding(dp(6), 0, dp(6), 0)
                    addView(label(money(amount) + " 元", 14f, Palette.ink, true).apply { useFixedWidthNumbers() })
                    addView(label(categoryPercentage(amount, shareTotal), 12f, Palette.muted).apply { useFixedWidthNumbers() })
                }
                addView(figures)
                addView(IconView(this@MainActivity, LedgerIcon.RIGHT, Palette.muted), LinearLayout.LayoutParams(dp(16), dp(16)))
                asButton { showCategoryHistory(name) }
            })
        }
    }

    private fun showCategoryHistory(name: String) {
        val user = account?.userId ?: return
        val year = query.month.year
        val kind = statsKind
        val selectedLevel = level
        val form = formBody()
        val dialog = AlertDialog.Builder(this).setTitle(name).setView(formScroll(form))
            .setPositiveButton("关闭", null).create()
        fun showHistory(history: CategoryHistory) {
            form.removeAllViews()
            form.addView(label("${year}年每月${if (kind == "income") "收入" else "净支出"}", 16f, Palette.ink, true).asHeading())
            val points = history.amounts.mapIndexed { index, amount ->
                val income = kind == "income"
                ChartPoint("${index + 1}", if (income) amount else BigInteger.ZERO, if (income) BigInteger.ZERO else amount)
            }
            form.addView(TrendChart(this, points, kind), LinearLayout.LayoutParams(-1, dp(166)))
            form.addView(label("${year}年账目", 16f, Palette.ink, true).asHeading())
            form.space(8)
            if (history.entries.isEmpty()) {
                form.addView(label("这一年还没有该分类的账目", 14f, Palette.muted))
                return
            }
            val dateFormat = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
            val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.SIMPLIFIED_CHINESE)
            val zone = ZoneId.systemDefault()
            val next = button("加载更多账目") {}
            var shown = 0
            fun appendEntries() {
                form.removeView(next)
                val end = minOf(shown + 40, history.entries.size)
                for (index in shown until end) {
                    val entry = history.entries[index]
                    if (entry.date != history.entries.getOrNull(index - 1)?.date) {
                        form.addView(label(entry.date.format(dateFormat), 13f, Palette.muted, true))
                    }
                    form.addView(entryRow(entry, entry.timeOnDate(zone)?.format(timeFormat), dialog::dismiss))
                }
                shown = end
                if (shown < history.entries.size) form.addView(next)
            }
            next.asButton(::appendEntries)
            appendEntries()
        }
        fun loadHistory() {
            form.removeAllViews()
            form.addView(label("正在加载分类账目", 14f, Palette.muted))
            executor.execute {
                val result = runCatching { repository.categoryHistory(year, kind, name, selectedLevel) }
                runOnUiThread {
                    if (isDestroyed || isFinishing || !dialog.isShowing || account?.userId != user) return@runOnUiThread
                    result.onSuccess(::showHistory).onFailure {
                        form.removeAllViews()
                        form.addView(label("分类账目暂时不可用", 14f, Palette.muted))
                        form.addView(button("重试", action = ::loadHistory))
                    }
                }
            }
        }
        showDialog(dialog)
        loadHistory()
    }

    private fun kindTabs(body: LinearLayout, selected: String, onSelect: (String) -> Unit) {
        body.addView(row().apply {
            background = rectangle(Palette.soft, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            listOf("expense" to "支出", "income" to "收入").forEach { (kind, title) ->
                val active = kind == selected
                addView(button(title, active) { if (!active) onSelect(kind) }.apply {
                    background = actionSurface(if (active) Palette.primary else Palette.soft, 11, lightInk = active)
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
        confirm("退出登录", "待同步账目会留在本机，重新登录同一账号后可继续同步。") {
            if (holdVoice.active) {
                holdVoice.cancel()
                voiceWork = null
            }
            perform({ repository.logout() }, success = { revoked ->
                showSignedOut(if (revoked) "已退出登录" else "已退出本机。服务器会话暂未撤销。")
            })
        }
    }

    private fun showSignedOut(status: String) {
        openedDialog?.dismiss()
        account?.userId?.let(todoPage::signedOut)
        account = null
        clearPage()
        loginMessage = status
        renderLogin()
    }

    private fun showPasswordDialog() {
        if (account == null) return
        val form = formBody()
        form.addView(label("改密后，所有设备都需要重新登录。待同步账目会保留在本机。", 13f, Palette.muted))
        fun passwordInput(title: String, autofillHint: String): EditText {
            val input = field("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
                id = View.generateViewId()
                isSaveEnabled = false
                setAutofillHints(autofillHint)
            }
            form.space(12)
            form.addView(label(title, 14f, Palette.ink, true).apply { labelFor = input.id })
            form.space(4)
            form.addView(input)
            return input
        }
        val old = passwordInput("当前密码", View.AUTOFILL_HINT_PASSWORD)
        val new = passwordInput("新密码（12–128 字符）", "newPassword")
        val repeat = passwordInput("再次输入新密码", "newPassword")
        val status = label("", 13f, Palette.amber).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.space(8)
        form.addView(status)
        val dialog = AlertDialog.Builder(this).setTitle("修改密码").setView(formScroll(form))
            .setNegativeButton("取消", null).setPositiveButton("修改密码", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        showDialog(dialog) { listOf(old, new, repeat).forEach { it.text.clear() } }
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        save.setOnClickListener {
            if (busy) {
                status.text = "请稍候再试"
                return@setOnClickListener
            }
            val current = old.text.toString()
            val replacement = new.text.toString()
            val error = when {
                current.isEmpty() -> "请输入当前密码"
                current.length > 128 -> "当前密码最多 128 个字符"
                replacement.length !in 12..128 -> "新密码须为 12–128 个字符"
                replacement != repeat.text.toString() -> "两次输入的新密码不一致"
                else -> null
            }
            if (error != null) {
                status.text = error
                return@setOnClickListener
            }
            hideKeyboard(repeat)
            save.isEnabled = false
            cancel.isEnabled = false
            dialog.setCancelable(false)
            status.text = "正在修改密码…"
            perform({ repository.changePassword(current, replacement) }, success = {
                showSignedOut("密码已修改，请用新密码登录。")
            }, failure = {
                save.isEnabled = true
                cancel.isEnabled = true
                dialog.setCancelable(true)
                status.text = explain(it)
            })
        }
    }

    private fun field(hintText: String, type: Int = InputType.TYPE_CLASS_TEXT, max: Int = 500) = EditText(this).apply {
        hint = hintText
        inputType = type
        isSingleLine = true
        applyAppTypography(16f)
        setTextColor(Palette.ink)
        setHintTextColor(Palette.muted)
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
