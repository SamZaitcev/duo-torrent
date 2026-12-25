package cc.duo.torrent

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import android.text.Editable
import android.text.TextWatcher
import android.os.StatFs
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.*
import android.window.OnBackInvokedDispatcher
import java.text.DateFormat
import java.util.Date

internal class MainActivity : Actions() {
    private lateinit var top: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var search: EditText
    private lateinit var list: ListView
    private lateinit var header: LinearLayout
    private val alerts by lazy { TransferNotifications(this) }
    private val rows = Rows()
    private var section = 0
    private var detail: String? = null
    private var origin = 0
    private var filter = 0
    private var sort = 0
    private var version = -1L
    private var lastProgress: Progress? = null
    private var highlight: (() -> Unit)? = null
    private var scrollToTop = false
    private var available = -1L
    private var activeRow: Holder? = null
    private var chart: Traffic? = null
    private var chartId: String? = null
    private val tick = object : Runnable {
        override fun run() {
            Client.notice?.let {
                toast(it)
                Client.notice = null
            }
            if (version != Client.version) {
                render()
            } else if (Client.running || lastProgress !== Client.progress) {
                live()
            }
            Client.main.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Client.initialize(applicationContext)
        section = savedInstanceState?.getInt("section") ?: 0
        origin = savedInstanceState?.getInt("origin") ?: 0
        detail = savedInstanceState?.getString("detail")
        filter = savedInstanceState?.getInt("filter") ?: 0
        sort = savedInstanceState?.getInt("sort") ?: 0
        val root = column().apply {
            setBackgroundColor(page)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                val safe = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                } else insets.systemWindowInsets
                val edge = maxOf(0, (dp(resources.configuration.screenWidthDp) - dp(680)) / 2)
                view.setPadding(safe.left + edge, safe.top, safe.right + edge, safe.bottom)
                insets
            }
        }
        top = root.put(row().apply { pad(16, 8) })
        search = root.put(EditText(this).apply {
            hint = "Найти по имени"
            setTextColor(ink)
            setHintTextColor(muted)
            setSingleLine()
            textSize = 16f
            background = rounded(surface)
            pad(14, 11)
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (::list.isInitialized) {
                        scrollToTop = true
                        render()
                    }
                }
            })
        })
        (search.layoutParams as LinearLayout.LayoutParams).apply { setMargins(dp(16), 0, dp(16), dp(6)) }
        header = column().apply { pad(16, 4) }
        list = root.put(ListView(this).apply {
            divider = null
            dividerHeight = 0
            isVerticalScrollBarEnabled = false
            cacheColorHint = Color.TRANSPARENT
            selector = rounded(Color.TRANSPARENT)
            addHeaderView(header, null, false)
            addFooterView(View(this@MainActivity).apply { minimumHeight = dp(20) }, null, false)
            adapter = rows
        }, flex = true)
        root.put(divider(), h = dp(1))
        tabs = root.put(row().apply {
            setBackgroundColor(surface)
            pad(8, 5)
        })
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                goBack()
            }
        }
        if (savedInstanceState == null) incoming(intent) else {
            if (savedInstanceState.getBoolean("searching")) {
                search.visibility = View.VISIBLE
                search.setText(savedInstanceState.getString("query"))
            }
            render()
            list.setSelectionFromTop(savedInstanceState.getInt("first"), savedInstanceState.getInt("offset"))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("section", section)
        outState.putInt("origin", origin)
        outState.putString("detail", detail)
        outState.putInt("filter", filter)
        outState.putInt("sort", sort)
        outState.putBoolean("searching", search.visibility == View.VISIBLE)
        outState.putString("query", search.text.toString())
        outState.putInt("first", list.firstVisiblePosition)
        outState.putInt("offset", list.getChildAt(0)?.top ?: 0)
    }

    override fun onStart() {
        super.onStart()
        if (Client.ready && !Client.scanning) Client.refreshFiles()
        Thread {
            val bytes = runCatching { StatFs(filesDir.path).availableBytes }.getOrDefault(-1L)
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    available = bytes
                    if (section == 1) render()
                }
            }
        }.start()
        tick.run()
    }

    override fun onStop() {
        Client.main.removeCallbacks(tick)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incoming(intent)
    }

    private fun incoming(intent: Intent) {
        if (intent.action == TransferService.SHOW) {
            val id = intent.identifier?.takeIf { it.matches(Regex("[a-f0-9]{40}")) }
            navigate(0, id)
            return
        }
        if (intent.action == Intent.ACTION_VIEW && intent.data?.scheme == "magnet") {
            navigate(0)
            magnetDialog(intent.data.toString())
            return
        }
        if (intent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val file = intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            file?.takeIf { it.scheme == "content" }?.let { Client.add(listOf(it)) }
        }
        if (intent.action == Intent.ACTION_VIEW) {
            intent.data?.takeIf { it.scheme == "content" }?.let { Client.add(listOf(it)) }
        }
        navigate(0)
    }

    // Fallback through API 32. On API 33+ onCreate registers OnBackInvokedDispatcher.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        when {
            search.visibility == View.VISIBLE -> toggleSearch()
            detail != null -> navigate(origin)
            section != 0 -> navigate(0)
            else -> moveTaskToBack(true)
        }
    }

    override fun navigate(section: Int, detail: String?) {
        if (detail != null && this.detail == null) origin = this.section
        if (search.visibility == View.VISIBLE) toggleSearch()
        this.section = section
        this.detail = detail
        filter = 0
        scrollToTop = true
        render()
    }

    private fun toggleSearch() {
        val ime = getSystemService(InputMethodManager::class.java)
        if (search.visibility == View.VISIBLE) {
            search.visibility = View.GONE
            ime.hideSoftInputFromWindow(search.windowToken, 0)
            search.setText("")
        } else {
            search.visibility = View.VISIBLE
            search.requestFocus()
            search.post { if (search.isAttachedToWindow) ime.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT) }
        }
        scrollToTop = true
        render()
    }

    private fun render() {
        val oldPosition = list.firstVisiblePosition
        val offset = list.getChildAt(0)?.top ?: 0
        version = Client.version
        val current = Client.items.find { it.id == detail }
        if (Client.ready && detail != null && current == null) {
            detail = null
            section = origin
            scrollToTop = true
        }
        chrome()
        header.removeAllViews()
        activeRow = null
        highlight = null
        rows.data = emptyList()
        if (!Client.ready) {
            header.put(ProgressBar(this), 26)
        } else if (current != null) {
            details(current)
        } else {
            when (section) {
                0 -> downloads()
                1 -> library()
                2 -> network()
            }
        }
        rows.notifyDataSetChanged()
        if (scrollToTop) list.setSelection(0)
        else if (oldPosition > 0) list.setSelectionFromTop(oldPosition.coerceAtMost(rows.count), offset)
        scrollToTop = false
        live()
    }

    private fun chrome() {
        top.removeAllViews()
        val title = when {
            detail != null -> "Раздача"
            section == 1 -> "Файлы"
            section == 2 -> "Сеть"
            else -> "DUO Torrent"
        }
        if (detail != null) {
            top.put(iconAction(R.drawable.back, "Назад") { goBack() })
        } else if (section == 0) {
            top.put(ImageView(this).apply {
                background = rounded(0xfff05221.toInt(), 11)
                setImageDrawable(android.graphics.drawable.InsetDrawable(
                    getDrawable(R.drawable.swift_foreground), -dp(7)))
                clipToOutline = true
            }, w = dp(40), h = dp(40))
        }
        top.put(label(title, if (stacked) 19 else 22, ink, true).apply { letterSpacing = -0.035f }, left = if (section == 0) 9 else 0, flex = true)
        if (section != 2 || detail != null) {
            val looking = search.visibility == View.VISIBLE
            top.put(iconAction(if (looking) R.drawable.close else R.drawable.search,
                if (looking) "Закрыть поиск" else "Поиск") { toggleSearch() })
        }
        when {
            detail != null -> top.put(iconAction(R.drawable.more, "Управление задачей") {
                Client.items.find { it.id == detail }?.let(::itemMenu)
            })
            section == 0 -> top.put(iconAction(R.drawable.add, "Добавить торрент", white, primary) { addSource() }, left = 4)
            section == 1 -> top.put(iconAction(R.drawable.folder, "Открыть системные загрузки",
                accent, soft) { showDownloads() })
        }
        tabs.removeAllViews()
        val icons = listOf(R.drawable.download, R.drawable.folder, R.drawable.tune)
        listOf("Загрузки", "Файлы", "Сеть").forEachIndexed { i, name ->
            val selected = (if (detail == null) section else origin) == i
            val tint = if (selected) accent else muted
            val tab = tabs.put(column().apply {
                gravity = Gravity.CENTER
                pad(2, 5)
                contentDescription = name
                isSelected = selected
                tap(Color.TRANSPARENT, 10) { navigate(i) }
            }, left = if (i == 0) 0 else 4, flex = true)
            tab.put(icon(icons[i], tint).apply {
                if (selected) background = rounded(soft, 9)
                pad(10, 4)
            }, w = dp(54), h = dp(31))
            tab.put(label(name, 12, tint, true).apply { gravity = Gravity.CENTER }, 3)
        }
    }

    private fun live() {
        lastProgress = Client.progress
        highlight?.invoke()
        activeRow?.let { row ->
            if (row.id == Client.active) Client.items.find { it.id == row.id }?.let { row.update(it) }
        }
    }

    private fun hero() = header.put(column().apply {
        background = rounded(if (dark) 0xff252b2e.toInt() else 0xff202629.toInt(), 16)
        pad(18)
    })

    private fun speedCard(networkPage: Boolean = false) {
        val active = Client.items.find { it.id == Client.active }
        val stats = Client.progress
        val hero = hero()
        val head = hero.put(row())
        val left = head.put(column(), flex = true)
        val unfinished = Client.items.filterNot { it.complete }
        val size = unfinished.sumOf { it.size }
        val saved = unfinished.sumOf { it.verified }
        val summary = when {
            active != null -> "Скорость загрузки"
            networkPage -> "Пик последнего сеанса"
            unfinished.isNotEmpty() -> "Загружено"
            else -> "В библиотеке"
        }
        left.put(label(summary.uppercase(), 11, smoke, true).apply { letterSpacing = .12f })
        val value = left.put(label(sp = if (stacked) 25 else 32, tint = white, bold = true).apply {
            letterSpacing = -.035f
        }, 5)
        val sub = left.put(label(sp = 13, tint = smoke), 4)
        val center = (if (stacked) left else head).put(label(sp = 21, tint = sun, bold = true).apply {
            typeface = android.graphics.Typeface.MONOSPACE
        }, top = if (stacked) 8 else 0, left = if (stacked) 0 else 8)
        val meter = hero.put(Meter(true), 15, h = dp(10))
        if (active == null && (networkPage || size == 0L)) {
            center.visibility = View.GONE
            meter.visibility = View.GONE
        }
        if (active == null) {
            value.text = when {
                networkPage -> getString(R.string.rate, amount(stats.peak))
                size > 0 -> amount(saved)
                else -> amount(Client.files.sumOf { it.size })
            }
            sub.text = when {
                networkPage -> if (stats.elapsed > 0) "Запрошено ${amount(stats.requested)}" else "Загрузок в этом сеансе ещё нет"
                size > 0 -> "из ${amount(size)}  ·  ${countText(unfinished.size, "задача", "задачи", "задач")}"
                else -> fileCount(Client.files.size)
            }
            meter.show(if (size > 0) saved else 1, if (size > 0) size else 1)
            center.text = if (size > 0) percent(saved, size) else "100%"
        }
        val graph = if (active != null) {
            if (chartId != active.id || chart == null || Client.progress.elapsed == 0L) {
                chartId = active.id
                chart = Traffic(this)
            }
            val drawing = checkNotNull(chart)
            (drawing.parent as? ViewGroup)?.removeView(drawing)
            hero.put(drawing, 12, h = dp(58))
        } else null
        hero.put(View(this).apply { setBackgroundColor(0x2dffffff) }, 15, h = dp(1))
        val panes = hero.put(if (stacked) column() else row(), 12)
        val labels = listOf("Wi-Fi", if (Client.options.relayEnabled) "Моб. · HTTPS" else "Мобильная")
        val numbers = labels.mapIndexed { i, text ->
            val lane = panes.put(column(), top = if (stacked) 10 * i else 0, flex = !stacked)
            val color = if (i == 0) 0xff82ddf0.toInt() else sun
            val title = lane.put(row())
            title.put(icon(if (i == 0) R.drawable.wifi else R.drawable.cell, color), w = dp(17), h = dp(17))
            title.put(label(text, 13, color, true), left = 6)
            lane.put(label(sp = 14, tint = white, bold = true), 4)
        }
        if (!networkPage) {
            hero.isFocusable = true
            hero.setOnClickListener { navigate(2) }
        }
        highlight = {
            val p = Client.progress
            if (active != null && graph != null) {
                graph.sample(p, elapsedRealtime())
                val rate = p.wifiRate + p.cellRate
                value.text = getString(R.string.rate, amount(rate))
                sub.text = if (rate > 0 && p.verified < active.size) {
                    val seconds = (active.size - p.verified) / rate
                    remainingTime(seconds)
                } else p.message
                meter.show(p.verified, active.size)
                center.text = percent(p.verified, active.size)
            }
            for (i in 0..1) {
                val rate = if (i == 0) p.wifiRate else p.cellRate
                val bytes = if (i == 0) p.wifi else p.cell
                numbers[i].text = when {
                    Client.options.mask and (1 shl i) == 0 -> "Выключено"
                    active == null && networkPage -> amount(bytes)
                    active == null -> "Разрешено"
                    i == 1 && p.cellCapped -> "Лимит"
                    p.online and (1 shl i) == 0 -> "Нет сети"
                    else -> getString(R.string.rate, amount(rate))
                }
            }
        }
    }

    private fun percent(bytes: Long, length: Long): String {
        if (length <= 0) return "0%"
        if (bytes in 1 until length && bytes * 100.0 < length) return "<1%"
        return "${(bytes * 100.0 / length).toInt()}%"
    }

    private fun filters(names: List<String>) {
        val buttons = row()
        header.put(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(buttons)
        }, 12)
        names.forEachIndexed { i, name ->
            val selected = filter == i
            buttons.put(label(name, 13, if (selected) surface else muted, true).apply {
                pad(12, 11)
                minimumHeight = dp(44)
                gravity = Gravity.CENTER
                isSelected = selected
                tap(if (selected) ink else surface, 10) {
                    filter = i
                    render()
                }
            }, left = if (i == 0) 0 else 6)
        }
    }

    private fun empty(icon: Int, title: String, note: String, prompt: String? = null, click: () -> Unit = {}) {
        header.card().apply {
            gravity = Gravity.CENTER
            pad(22, 30)
            put(icon(icon, accent).apply {
                background = rounded(soft, 20)
                pad(15)
            }, w = dp(64), h = dp(64))
            put(label(title, 19, ink, true).apply { gravity = Gravity.CENTER }, 15)
            put(label(note, 14).apply { gravity = Gravity.CENTER }, 8)
            if (prompt != null) put(action(prompt, run = click), 20)
        }
    }

    private fun query() = search.text.toString().trim()

    private fun downloads() {
        val all = Client.items
        Client.magnet?.let { magnet ->
            header.put(action(if (magnet.cancelled) "Остановка…" else "Поиск метаданных · Отменить",
                R.drawable.close, false) {
                magnet.cancelled = true
                render()
            })
        }
        if (Client.importing > 0) header.put(label("Чтение торрентов…", 14, accent), 8)
        if (all.isEmpty()) {
            empty(R.drawable.download, "Первая загрузка", "Добавьте файлы .torrent или вставьте magnet-ссылку.",
                "Добавить торрент") { addSource() }
            header.card().apply {
                put(label("Подключение", 16, ink, true))
                put(label("Пиры видят IP выбранных сетей. Мобильный трафик может тарифицироваться."), 6)
                put(action("Выбрать сети", R.drawable.tune, false) { navigate(2) }, 14)
            }
            return
        }
        if (search.visibility != View.VISIBLE) speedCard()
        if (Client.running && (!alerts.enabled(TransferNotifications.TRANSFERS) ||
                !alerts.enabled(TransferNotifications.COMPLETED))) {
            header.put(action("Настроить уведомления Android", filled = false) {
                notificationSettings()
            }, 10)
        }
        val waiting = all.filter { !it.complete && it.id != Client.active }
        val controls = header.put(row(), 13)
        controls.put(label("Загрузки", 19, ink, true), flex = true)
        if (waiting.isNotEmpty()) {
            controls.put(action(if (Client.queue.isEmpty()) "В очередь" else "Очередь · ${Client.queue.size}",
                filled = false) { manageQueue(waiting) })
        }
        filters(listOf("Все", "В работе", "На паузе", "Готовые"))
        val order = Client.queue.withIndex().associate { it.value to it.index }
        val visible = all.filter { item ->
            val inQueue = item.id in order || item.id == Client.active
            val show = when (filter) {
                1 -> inQueue
                2 -> !item.complete && !inQueue
                3 -> item.complete
                else -> true
            }
            show && item.name.contains(query(), true)
        }.sortedBy {
            when {
                it.id == Client.active -> -1
                it.complete -> Int.MAX_VALUE
                else -> order[it.id] ?: Int.MAX_VALUE - 1
            }
        }
        rows.data = visible.map { Row(it) }
        if (visible.isEmpty()) empty(R.drawable.search, "Здесь пока пусто", "Измените фильтр или поисковый запрос.")
        if (Client.options.mask and 2 != 0 && !Client.running) {
            val hint = if (Client.options.relayEnabled) {
                "Мобильная сеть · один поток HTTPS через свой сервер. Трафик по тарифу оператора."
            } else "Прямое соединение вне VPN. Мобильный трафик может тарифицироваться."
            header.put(label(hint, 12).apply {
                pad(2, 5)
            }, 4)
        }
    }

    private fun manageQueue(waiting: List<Item>) {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (!Client.running && Client.queue.isNotEmpty()) {
            val head = waiting.firstOrNull { it.id == Client.queue.first() }
            if (head != null) entries.add("Запустить очередь" to { startItem(head) })
        }
        if (waiting.any { it.id !in Client.queue }) {
            entries.add("Добавить все незавершённые" to {
                Client.schedule(Client.queue + waiting.map { it.id })
            })
        }
        if (Client.queue.isNotEmpty()) entries.add("Очистить очередь без удаления" to { Client.schedule(emptyList()) })
        menu("Очередь загрузки", entries)
    }

    private fun library() {
        val files = Client.files
        val order = listOf("Сначала новые", "По имени", "Сначала большие")
        val summary = header.card(0)
        val head = summary.put(row())
        val copy = head.put(column(), flex = true)
        copy.put(label(fileCount(files.size), 14, muted, true))
        copy.put(label(amount(files.sumOf { it.size }), 26, ink, true), 4)
        head.put(iconAction(R.drawable.refresh, "Обновить список", accent, soft) { Client.refreshFiles() })
        if (available >= 0) summary.put(label("Свободно на устройстве · ${amount(available)}", 13), 7)
        val tools = header.put(row(), 10)
        tools.put(label(if (Client.fileBusy) "Обработка…" else if (Client.scanning) "Обновление…" else "Download/DUO",
            14, ink, true).apply { limit() }, flex = true)
        tools.put(action(order[sort], if (stacked) null else R.drawable.sort, false) {
            menu("Сортировка", order.mapIndexed { i, label -> label to {
                sort = i
                render()
            } })
        })
        val kinds = Kind.entries.filterNot { it == Kind.GROUP }
        filters(listOf("Все") + kinds.map { it.title })
        val visible = files.filter {
            (filter == 0 || Kind.from(it.name, it.mime) == kinds.getOrNull(filter - 1)) &&
                it.name.contains(query(), true)
        }
        val sorted = when (sort) {
            1 -> visible.sortedBy { it.name.lowercase() }
            2 -> visible.sortedByDescending { it.size }
            else -> visible.sortedByDescending { it.modified }
        }
        val items = Client.items.associateBy { it.id }
        rows.data = sorted.mapNotNull { file -> items[file.task]?.let { Row(it, file, file.index) } }
        if (files.isEmpty() && !Client.scanning) {
            empty(R.drawable.folder, "Нет готовых файлов",
                "После проверки сюда попадут все файлы завершённых раздач.", "К загрузкам") { navigate(0) }
        } else if (sorted.isEmpty() && !Client.scanning) {
            empty(R.drawable.search, "Ничего не найдено", "Попробуйте другой запрос или тип файла.")
        }
    }

    private fun details(item: Item) {
        val active = item.id == Client.active
        val files = Client.files.filter { it.task == item.id }.associateBy { it.index }
        if (search.visibility != View.VISIBLE) {
            val info = header.card(0)
            info.put(label(item.name, 18, ink, true))
            info.put(label("${amount(item.size)}  ·  ${fileCount(item.entries.size)}  ·  частей ${item.pieces}", 13), 7)
            if (item.privateTorrent) info.put(label("Приватная раздача", 13, green), 5)
            if (item.complete) {
                info.put(label("В библиотеке · ${files.size} из ${item.entries.size}", 14,
                    if (files.isEmpty()) muted else green, true), 12)
                if (Client.available(item) == 0) {
                    info.put(action("Подготовить повторную загрузку", R.drawable.refresh, false) {
                        Client.reset(item)
                    }, 14)
                } else {
                    info.put(action("Системные загрузки", R.drawable.folder, false) { showDownloads() }, 14)
                }
            } else {
                val bar = info.put(Meter(), 18, h = dp(7))
                val text = info.put(label(), 9)
                val desc = startLabel(item)
                info.put(action(desc, startIcon(item)) { startItem(item) }, 14)
                highlight = {
                    val bytes = if (active) Client.progress.verified else item.verified
                    bar.show(bytes, item.size)
                    text.text = getString(R.string.item_progress, state(item), amount(bytes), amount(item.size))
                }
            }
        }
        header.put(label("Содержимое", 18, ink, true), 19)
        rows.data = item.entries.mapIndexedNotNull { i, entry ->
            val file = files[i]
            if ((file?.name ?: entry.path).contains(query(), true)) Row(item, file, i) else null
        }
        if (rows.data.isEmpty()) empty(R.drawable.search, "Ничего не найдено", "Попробуйте другой запрос.")
    }

    private fun network() {
        speedCard(true)
        val speedUpdate = highlight
        val config = Client.options
        val lanes = header.card()
        lanes.put(label("Каналы", 18, ink, true))
        val stats = mutableListOf<android.widget.TextView>()
        listOf("Wi-Fi", "Мобильная сеть").forEachIndexed { i, name ->
            if (i > 0) lanes.put(divider(), 14, h = dp(1))
            val line = lanes.put(row(), 7)
            val color = if (i == 0) green else accent
            line.put(icon(if (i == 0) R.drawable.wifi else R.drawable.cell, color), w = dp(22), h = dp(22))
            line.put(label(name, 15, ink, true), left = 10, flex = true)
            val mask = 1 shl i
            line.put(Switch(this).apply {
                contentDescription = name
                isEnabled = !Client.running && Client.magnet == null
                isChecked = config.mask and mask != 0
                minHeight = dp(48)
                setOnClickListener {
                    val next = config.mask xor mask
                    if (next != 0) Client.configure(config.copy(mask = next)) else {
                        isChecked = true
                        toast("Оставьте хотя бы одну сеть")
                    }
                }
            })
            stats.add(lanes.put(label(sp = 13)))
        }
        val relayState = mobileRoute(header, config)
        val notifications = header.card()
        notifications.put(label("Уведомления", 18, ink, true))
        fun channel(name: String, key: String) {
            val entry = notifications.put(if (stacked) column() else row(), 8)
            entry.minimumHeight = dp(48)
            val enabled = alerts.enabled(key)
            entry.put(label(name, 14, ink), flex = !stacked)
            entry.put(label(if (enabled) "Включено" else "Выключено", 14,
                if (enabled) green else accent, true), top = if (stacked) 4 else 0)
            entry.tap {
                if (getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) {
                    notificationSettings(key)
                } else notificationSettings()
            }
        }
        channel("Ход загрузки", TransferNotifications.TRANSFERS)
        notifications.put(divider(), 2, h = dp(1))
        channel("Завершение", TransferNotifications.COMPLETED)
        notifications.put(label("Нажмите на строку, чтобы изменить звук и показ уведомлений в Android.", 12), 6)
        val settings = header.card()
        settings.put(label("Параметры сеанса", 18, ink, true))
        val limits = listOf(0, 1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 896, 1024, 2048, 4096, 8192)
        fun option(title: String, value: String, options: List<Int>, labelFor: (Int) -> String, onPick: (Int) -> Unit) {
            val field = settings.put(if (stacked) column() else row(), 9)
            field.minimumHeight = dp(48)
            field.put(label(title, 14, ink), flex = !stacked)
            field.put(label(value, 14, accent, true), top = if (stacked) 4 else 0)
            field.tap {
                if (Client.running || Client.magnet != null) toast("Для изменения сети остановите загрузку или поиск")
                else menu(title, options.map { n -> labelFor(n) to { onPick(n) } })
            }
            settings.put(divider(), 2, h = dp(1))
        }
        option("Общий лимит", limitText(config.budgetMiB), limits, ::limitText) {
            Client.configure(config.copy(budgetMiB = it))
        }
        option("Мобильный лимит", limitText(config.cellMiB), limits, ::limitText) {
            Client.configure(config.copy(cellMiB = it))
        }
        option("Соединений на канал", config.maxPeers.toString(), listOf(8, 16, 24, 32, 48, 64), Int::toString) {
            Client.configure(config.copy(maxPeers = it))
        }
        settings.put(Switch(this).apply {
            text = "Разрешить роуминг"
            textSize = 14f
            setTextColor(ink)
            minHeight = dp(52)
            isChecked = config.roaming
            isEnabled = !Client.running && Client.magnet == null
            setOnClickListener { Client.configure(config.copy(roaming = isChecked)) }
        })
        settings.put(label("Лимиты действуют на весь запуск очереди и учитывают повторные запросы блоков. Служебный трафик оплачивается отдельно по тарифу оператора.", 12), 4)
        if (Client.running) settings.put(label("Для изменения настроек приостановите загрузку.", 13, accent), 10)
        val details = header.card()
        details.put(label("Статистика задачи", 17, ink, true))
        val data = details.put(label(sp = 14), 9)
        highlight = {
            speedUpdate?.invoke()
            val p = Client.progress
            relayState.text = if (config.relayEnabled) p.relay.orEmpty() else ""
            relayState.visibility = if (relayState.text.isBlank()) View.GONE else View.VISIBLE
            for (i in 0..1) {
                val count = if (i == 0) p.wifiPeers else p.cellPeers
                val received = if (i == 0) p.wifi else p.cell
                stats[i].text = getString(R.string.lane_progress, amount(received),
                    countText(count, "пир", "пира", "пиров"))
            }
            val detail = getString(R.string.transfer_stats, p.sources, amount(p.requested), p.returned,
                p.rejected, p.parallel, amount(p.peak), p.wifiLinks.handshakes, p.wifiLinks.attempts,
                p.wifiLinks.timeouts, p.cellLinks.handshakes, p.cellLinks.attempts, p.cellLinks.timeouts)
            data.text = if (p.relay == null) detail else detail.substringBeforeLast("\n") +
                getString(R.string.web_stats, p.cellLinks.handshakes, p.cellLinks.attempts)
        }
    }

    private fun state(item: Item): String = when {
        Client.active == item.id -> if (Client.stopping) "Остановка…" else Client.progress.message
        item.complete -> when (val count = Client.available(item)) {
            0 -> "Файлов на устройстве нет"
            null, item.entries.size -> "Готово"
            else -> "Доступно · $count из ${item.entries.size}"
        }
        item.id in Client.queue -> "В очереди · ${Client.queue.indexOf(item.id) + 1}"
        item.id == Client.last -> Client.progress.message
        item.verified > 0 -> "На паузе"
        else -> "Ожидает запуска"
    }

    private fun startLabel(item: Item) = when {
        item.id == Client.active -> "Пауза"
        item.complete -> "Показать файлы"
        Client.running && item.id in Client.queue -> "Убрать из очереди"
        Client.running -> "В очередь"
        item.verified > 0 -> "Продолжить"
        else -> "Скачать"
    }

    private fun startIcon(item: Item) = when {
        item.id == Client.active -> R.drawable.pause
        item.complete -> R.drawable.folder
        Client.running && item.id in Client.queue -> R.drawable.close
        Client.running -> R.drawable.queued
        else -> R.drawable.play
    }

    private data class Row(val item: Item, val file: SavedFile? = null, val index: Int = -1)

    private inner class Holder {
        val root = column().apply { setPadding(dp(16), dp(7), dp(16), dp(3)) }
        val panel = root.put(column().apply { pad(13) })
        val title = panel.put(row())
        val glyph = title.put(badge(Kind.OTHER), w = dp(42), h = dp(42))
        val caption = title.put(column(), left = 10, flex = true)
        val name = caption.put(label(sp = 15, tint = ink, bold = true).apply { limit(2) })
        val summary = caption.put(label(sp = 12).apply { limit(2) }, 4)
        val more = title.put(iconAction(R.drawable.more, "Действия") {})
        val meter = panel.put(Meter(), 12, h = dp(6))
        val bottom = panel.put(row(), 9)
        val status = bottom.put(label(sp = 13, tint = accent, bold = true), flex = true)
        val control = bottom.put(iconAction(R.drawable.play, "Скачать", white, primary) {})
        var id = ""

        fun bind(entry: Row) {
            val item = entry.item
            val file = entry.file
            val job = entry.index == -1
            id = if (job) item.id else ""
            val path = if (job) item.name else item.entries[entry.index].path
            val title = file?.name ?: path.substringAfterLast('/')
            name.text = title
            val kind = when {
                file != null -> Kind.from(file.name, file.mime)
                job && item.entries.size > 1 -> Kind.GROUP
                else -> Kind.from(title)
            }
            glyph.decorate(kind)
            panel.tap(surface, 13) {
                when {
                    job -> navigate(0, item.id)
                    file != null -> open(file)
                    item.complete -> toast("Файл удалён или перемещён")
                    else -> toast("Файл будет доступен после завершения загрузки")
                }
            }
            more.visibility = if (job || file != null) View.VISIBLE else View.GONE
            more.contentDescription = "Действия с $title"
            more.setOnClickListener {
                if (job) itemMenu(item) else if (file != null) fileMenu(file)
            }
            bottom.visibility = if (job) View.VISIBLE else View.GONE
            meter.visibility = if (job && !item.complete) View.VISIBLE else View.GONE
            if (job) {
                val active = item.id == Client.active
                if (active) activeRow = this
                val highlight = active || item.complete || Client.running
                control.setImageResource(startIcon(item))
                control.setColorFilter(if (highlight) accent else white)
                control.contentDescription = startLabel(item)
                control.tap(if (highlight) soft else primary, 12) { startItem(item) }
                status.setTextColor(when {
                    item.complete && Client.available(item) == item.entries.size -> green
                    active -> accent
                    else -> muted
                })
                update(item)
            } else {
                val size = amount(file?.size ?: item.entries[entry.index].length)
                val note = when {
                    file != null && detail != null -> file.folder
                    file != null -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(file.modified))
                    item.complete && !Client.scanning -> "Недоступен"
                    else -> path.substringBeforeLast('/', "После загрузки")
                }
                summary.text = getString(R.string.file_info, size, note)
            }
        }

        fun update(item: Item) {
            val bytes = if (Client.active == item.id) Client.progress.verified else item.verified
            val progress = percent(bytes, item.size)
            summary.text = if (item.complete) "${amount(item.size)}  ·  ${fileCount(item.entries.size)}"
                else "${amount(bytes)} из ${amount(item.size)}"
            status.text = if (item.complete) state(item) else "${state(item)}  ·  $progress"
            meter.show(bytes, item.size)
        }
    }

    private inner class Rows : BaseAdapter() {
        var data: List<Row> = emptyList()
        override fun getCount() = data.size
        override fun getItem(position: Int) = data[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun isEnabled(position: Int) = false
        override fun areAllItemsEnabled() = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = convertView?.tag as? Holder ?: Holder()
            holder.root.tag = holder
            holder.bind(data[position])
            return holder.root
        }
    }
}
