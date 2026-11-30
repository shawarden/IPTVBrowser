package com.example.iptvbrowser

import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var search: EditText
    private lateinit var btnFav: Button
    private lateinit var btnRefresh: Button
    private lateinit var btnSettings: Button
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var channelList: RecyclerView
    private lateinit var detailLogo: ImageView
    private lateinit var detailName: TextView
    private lateinit var detailMeta: TextView
    private lateinit var epgEmpty: TextView
    private lateinit var epgList: RecyclerView
    private lateinit var progDesc: TextView
    private lateinit var overlay: View
    private lateinit var overlayText: TextView
    private lateinit var overlayProgress: View
    private lateinit var btnRetry: Button
    private lateinit var channelsColumn: View
    private lateinit var epgPanel: View

    private lateinit var epgSpinner: View
    private lateinit var paneRow: LinearLayout

    /**
     * Left to right: Country, Language, Tags (multi-select filters), Channels, then the guide.
     * Only the pane with focus is open; closed filter panes are just their C / L / T entry in one slim
     * column on the left (stacked, each with its count of ticked entries), and while the
     * guide has focus the channel list shrinks to a narrow name strip.
     */
    private enum class Pane { COUNTRY, LANGUAGE, TAGS, CHANNELS, EPG }
    private val DOUBLE_TAP_MS = 400L
    private var pane = Pane.COUNTRY
    private var collapseAnim: ValueAnimator? = null

    /** One filter panel: shown (with its list) only while it has focus; its C / L / T entry is in the rail column. */
    private inner class FacetPane(val kind: Pane, val letter: String, val title: String) {
        val root: View = layoutInflater.inflate(R.layout.view_facet_panel, paneRow, false)
        val body: View = root.findViewById(R.id.panelBody)
        lateinit var rail: TextView // its entry in the left-hand column
        val titleView: TextView = root.findViewById(R.id.panelTitle)
        val list: RecyclerView = root.findViewById(R.id.panelList)
        val adapter = FacetAdapter({ toggleFacet(this, it) }, { hideFacet(this, it) })

        init {
            list.layoutManager = LinearLayoutManager(this@MainActivity)
            (list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
            list.adapter = adapter
        }
    }

    private val facetPanes = ArrayList<FacetPane>()

    private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
        if (newFocus != null) {
            when {
                isWithin(epgPanel, newFocus) -> setPane(Pane.EPG)
                isWithin(channelsColumn, newFocus) -> setPane(Pane.CHANNELS)
                else -> facetPanes.firstOrNull { isWithin(it.body, newFocus) }?.let { setPane(it.kind) }
            }
        }
    }

    private var filter = Filter()
    private var result: BrowseResult? = null
    private var nowMap: Map<String, String> = emptyMap()
    private var guideState = GuideState.NONE
    private var firstResult = true

    private var loadJob: Job? = null
    private var epgJob: Job? = null
    private var recomputeJob: Job? = null
    private var detailJob: Job? = null

    private enum class GuideState { NONE, LOADING, READY }

    private val channelAdapter = ChannelAdapter(
        nowOf = { nowMap[it.epgKey] },
        isFav = { Repo.prefs.isFav(it.url) },
        metaOf = { metaLine(it, full = false) },
        onClick = { c, pos -> channelTap(c, pos) },
        onLong = { c, pos -> blockChannel(c, pos) },
        onFocus = { showDetail(it) },
    )

    private val progAdapter = ProgrammeAdapter { p ->
        progDesc.text = buildString {
            append(Fmt.range(this@MainActivity, p.start, p.stop))
            append('\n')
            append(p.title)
            append("\n\n")
            append(p.desc.ifEmpty { "No description." })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        search = findViewById(R.id.search)
        btnFav = findViewById(R.id.btnFav)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnSettings = findViewById(R.id.btnSettings)
        status = findViewById(R.id.status)
        summary = findViewById(R.id.summary)
        channelList = findViewById(R.id.channelList)
        detailLogo = findViewById(R.id.detailLogo)
        detailName = findViewById(R.id.detailName)
        detailMeta = findViewById(R.id.detailMeta)
        epgEmpty = findViewById(R.id.epgEmpty)
        epgList = findViewById(R.id.epgList)
        progDesc = findViewById(R.id.progDesc)
        overlay = findViewById(R.id.overlay)
        overlayText = findViewById(R.id.overlayText)
        overlayProgress = findViewById(R.id.overlayProgress)
        btnRetry = findViewById(R.id.btnRetry)
        channelsColumn = findViewById(R.id.channelsColumn)
        epgPanel = findViewById(R.id.epgPanel)

        // Restore the country / language / tag choices from last time.
        filter = Filter(
            countries = Repo.prefs.filterCountries,
            languages = Repo.prefs.filterLanguages,
            tags = Repo.prefs.filterTags,
            notCountries = Repo.prefs.hideCountries,
            notLanguages = Repo.prefs.hideLanguages,
            notTags = Repo.prefs.hideTags,
        )
        epgSpinner = findViewById(R.id.epgSpinner)
        paneRow = findViewById(R.id.paneRow)
        val specs = listOf(
            Triple(Pane.COUNTRY, "C", "COUNTRY"),
            Triple(Pane.LANGUAGE, "L", "LANGUAGE"),
            Triple(Pane.TAGS, "T", "TAGS"),
        )
        for ((i, spec) in specs.withIndex()) {
            val fp = FacetPane(spec.first, spec.second, spec.third)
            fp.rail = findViewById(listOf(R.id.railC, R.id.railL, R.id.railT)[i])
            // Open pane: 238dp (8dp gap + 230dp list). Closed panes take no room at all.
            val lp = LinearLayout.LayoutParams(if (i == 0) dp(238) else 0, ViewGroup.LayoutParams.MATCH_PARENT)
            paneRow.addView(fp.root, i + 1, lp) // index 0 is the rail column
            fp.rail.setOnClickListener { focusPane(fp.kind) }
            facetPanes.add(fp)
        }
        applyVisibility()
        updateRails()
        // Apply the pane widths when the row is first laid out or resized (rotation, ...).
        paneRow.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL && collapseAnim?.isRunning != true) {
                paneRow.post {
                    val avail = paneAvail()
                    if (avail > 0) {
                        setWidths(paneWidths(pane, avail))
                        applyVisibility()
                    }
                }
            }
        }
        // OK on the guide hint (re)runs the lookup, even if the automatic one already ran.
        epgEmpty.setOnClickListener {
            detailChannel?.let {
                if (Repo.canFindGuide(it) && !(searchingId == it.id && guideJob?.isActive == true)) {
                    searchGuide(it, force = true)
                }
            }
        }
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener)

        for (rv in listOf(channelList, epgList)) {
            rv.layoutManager = LinearLayoutManager(this)
            (rv.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        channelList.adapter = channelAdapter
        epgList.adapter = progAdapter

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                if (q != filter.query) {
                    filter = filter.copy(query = q)
                    recompute(250)
                }
            }
        })
        search.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(search.windowToken, 0)
                channelList.requestFocus()
                focusFirstChannel()
                true
            } else false
        }

        btnFav.setOnClickListener {
            filter = filter.copy(favOnly = !filter.favOnly)
            btnFav.isSelected = filter.favOnly
            recompute()
        }
        btnRefresh.setOnClickListener { reload(force = true) }
        btnSettings.setOnClickListener { showSettings() }
        btnRetry.setOnClickListener { reload(force = true) }

        reload(force = false)
    }

    override fun onStart() {
        super.onStart()
        // Keep the "now playing" lines current while the screen is visible.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    refreshNow()
                    delay(60_000)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        channelAdapter.refreshVisible() // favourites may have changed
    }

    // ------------------------------------------------------------------ loading

    private fun showOverlay(text: String, retry: Boolean) {
        overlay.visibility = View.VISIBLE
        overlayText.text = text
        overlayProgress.visibility = if (retry) View.GONE else View.VISIBLE
        btnRetry.visibility = if (retry) View.VISIBLE else View.GONE
        if (retry) btnRetry.requestFocus()
    }

    private fun reload(force: Boolean) {
        loadJob?.cancel()
        epgJob?.cancel()
        showOverlay("Loading…", false)
        loadJob = lifecycleScope.launch {
            val err = Repo.loadChannels(force) { msg -> overlayText.post { overlayText.text = msg } }
            if (err != null) {
                showOverlay(err, true)
                return@launch
            }
            overlay.visibility = View.GONE
            firstResult = true
            recompute()
            startEpg(force)
        }
    }

    private fun startEpg(force: Boolean) {
        epgJob?.cancel()
        guideState = if (Repo.hasGuideSource()) GuideState.LOADING else GuideState.NONE
        status.text = when {
            guideState == GuideState.LOADING -> "Guide: loading…"
            Repo.autoGuideEnabled() -> "Guide: found per channel on demand"
            else -> "No guide configured (Settings)"
        }
        baseStatus = status.text.toString()
        epgJob = lifecycleScope.launch {
            val text = Repo.updateEpg(force) { msg -> status.post { status.text = msg } }
            status.text = text
            baseStatus = text
            guideProblem = text.takeIf {
                it.startsWith("Guide download failed") || it.startsWith("Guide import failed") ||
                    it.startsWith("Guide has no data")
            }
            guideState = if (Repo.epg.count() > 0) GuideState.READY else GuideState.NONE
            refreshNow()
            detailChannelNow()?.let { showDetail(it) }
        }
    }

    private fun refreshNow() {
        lifecycleScope.launch {
            nowMap = withContext(Dispatchers.IO) { Repo.epg.nowMap(System.currentTimeMillis()) }
            channelAdapter.refreshVisible()
        }
    }

    // ------------------------------------------------------------------ browsing

    private fun selectionOf(k: Pane): Set<String> = when (k) {
        Pane.COUNTRY -> filter.countries
        Pane.LANGUAGE -> filter.languages
        else -> filter.tags
    }

    private fun withSelection(k: Pane, sel: Set<String>): Filter = when (k) {
        Pane.COUNTRY -> filter.copy(countries = sel)
        Pane.LANGUAGE -> filter.copy(languages = sel)
        else -> filter.copy(tags = sel)
    }

    private fun hiddenOf(k: Pane): Set<String> = when (k) {
        Pane.COUNTRY -> filter.notCountries
        Pane.LANGUAGE -> filter.notLanguages
        else -> filter.notTags
    }

    /** Sets both what is ticked and what is hidden in one pane. */
    private fun withChoices(k: Pane, sel: Set<String>, hidden: Set<String>): Filter = when (k) {
        Pane.COUNTRY -> filter.copy(countries = sel, notCountries = hidden)
        Pane.LANGUAGE -> filter.copy(languages = sel, notLanguages = hidden)
        else -> filter.copy(tags = sel, notTags = hidden)
    }

    // Double-tap detection for OK: the first tap acts at once (so the list responds immediately); a second
    // tap on the same entry within DOUBLE_TAP_MS undoes it and does "only this one, next panel" instead.
    private var lastTapKind: Pane? = null
    private var lastTapKey: String? = null
    private var lastTapAt = 0L
    private var filterBeforeTap: Filter? = null

    /**
     * OK: tick or untick this entry (an entry that was hidden becomes ticked); "All ..." clears the panel's
     * ticks and hidden entries. Double OK: pick only this entry and move to the next panel.
     */
    private fun toggleFacet(fp: FacetPane, row: FacetRow) {
        val key = row.facet.key
        val now = SystemClock.elapsedRealtime()
        val before = filterBeforeTap
        if (before != null && lastTapKind == fp.kind && lastTapKey == key && now - lastTapAt < DOUBLE_TAP_MS) {
            filter = before // undo the first tap's change
            lastTapKind = null
            pickOnly(fp, row)
            return
        }
        lastTapKind = fp.kind
        lastTapKey = key
        lastTapAt = now
        filterBeforeTap = filter

        val sel = selectionOf(fp.kind)
        val hidden = hiddenOf(fp.kind)
        when {
            key == null -> setFilter(withChoices(fp.kind, emptySet(), emptySet()))
            key in hidden -> setFilter(withChoices(fp.kind, sel + key, hidden - key))
            key in sel -> setFilter(withChoices(fp.kind, sel - key, hidden))
            else -> setFilter(withChoices(fp.kind, sel + key, hidden))
        }
        recompute()
    }

    /** Hold OK: hide this entry (channels matching it are filtered out, shown greyed); hold again to undo. */
    private fun hideFacet(fp: FacetPane, row: FacetRow) {
        lastTapKind = null
        val key = row.facet.key
        val sel = selectionOf(fp.kind)
        val hidden = hiddenOf(fp.kind)
        when {
            key == null -> setFilter(withChoices(fp.kind, emptySet(), emptySet()))
            key in hidden -> setFilter(withChoices(fp.kind, sel, hidden - key))
            else -> setFilter(withChoices(fp.kind, sel - key, hidden + key))
        }
        recompute()
    }

    /** Double OK: choose only this entry (clearing the panel's other ticks and hidden entries), then move on. */
    private fun pickOnly(fp: FacetPane, row: FacetRow) {
        val key = row.facet.key
        setFilter(withChoices(fp.kind, if (key == null) emptySet() else setOf(key), emptySet()))
        goNext(fp.kind)
    }

    /** Right from a panel: with nothing ticked, the entry under the cursor becomes the selection. */
    private fun advanceFrom(fp: FacetPane) {
        // (If entries have been hidden the user is in "filter out" mode, so the cursor position isn't a choice.)
        if (selectionOf(fp.kind).isEmpty() && hiddenOf(fp.kind).isEmpty()) {
            val v = fp.list.findContainingItemView(currentFocus ?: return)
            val pos = if (v != null) fp.list.getChildAdapterPosition(v) else RecyclerView.NO_POSITION
            val key = fp.adapter.currentList.getOrNull(pos)?.facet?.key
            if (key != null) setFilter(withSelection(fp.kind, setOf(key)))
        }
        goNext(fp.kind)
    }

    private fun goNext(k: Pane) {
        when (k) {
            Pane.COUNTRY -> { recompute(); focusPane(Pane.LANGUAGE) }
            Pane.LANGUAGE -> { recompute(); focusPane(Pane.TAGS) }
            else -> recompute(then = { focusChannel() }) // wait for the new channel list
        }
    }

    /** Updates the filter and remembers it for next time. */
    private fun setFilter(f: Filter) {
        filter = f
        Repo.prefs.filterCountries = f.countries
        Repo.prefs.filterLanguages = f.languages
        Repo.prefs.filterTags = f.tags
        Repo.prefs.hideCountries = f.notCountries
        Repo.prefs.hideLanguages = f.notLanguages
        Repo.prefs.hideTags = f.notTags
        if (facetPanes.isNotEmpty()) updateRails()
    }

    /** Panel titles and the C / L / T entries show how many entries are ticked and how many hidden. */
    private fun updateRails() {
        for (fp in facetPanes) {
            val n = selectionOf(fp.kind).size
            val x = hiddenOf(fp.kind).size
            fp.titleView.text = fp.title + buildString {
                if (n > 0) append("  ·  $n selected")
                if (x > 0) append("  ·  $x hidden")
            }
            fp.rail.text = fp.letter + (if (n > 0) "$n" else "") + (if (x > 0) "\n−$x" else "")
            fp.rail.isSelected = fp.kind == pane // the open panel's entry is highlighted
            fp.rail.setTextColor(
                ContextCompat.getColor(
                    this,
                    when {
                        fp.kind == pane -> R.color.text
                        n > 0 || x > 0 -> R.color.accent
                        else -> R.color.text_dim
                    }
                )
            )
        }
    }

    // ------------------------------------------------------------------ collapsible filter panel

    private fun isWithin(parent: View, v: View?): Boolean {
        var p: View? = v
        while (p != null) {
            if (p === parent) return true
            p = p.parent as? View
        }
        return false
    }

    private fun lerp(a: Int, b: Int, f: Float) = (a + (b - a) * f).toInt()

    /** Room for the open filter panel, channels and guide: the row minus the rail column and two 14dp gaps. */
    private fun paneAvail() = paneRow.width - dp(44) - dp(28)

    /**
     * Target widths in px: the three filter panes, then channels, then guide. Only the focused pane is
     * open; the channel strip is wide enough to read names but the guide gets the rest.
     */
    private fun paneWidths(p: Pane, avail: Int): IntArray {
        val f = IntArray(3) { if (p.ordinal == it) dp(238) else 0 }
        val fs = f.sum()
        val ch = when (p) {
            Pane.CHANNELS -> (avail - fs - dp(400)).coerceAtLeast(dp(220))
            Pane.EPG -> minOf(dp(200), maxOf(dp(150), avail - fs - dp(300)))
            else -> (avail - fs - dp(320)).coerceAtLeast(dp(200))
        }
        return intArrayOf(f[0], f[1], f[2], ch, avail - fs - ch)
    }

    private fun setWidths(w: IntArray) {
        for ((i, fp) in facetPanes.withIndex()) {
            fp.root.layoutParams = fp.root.layoutParams.apply { width = w[i] }
            fp.body.alpha = (w[i].toFloat() / dp(238)).coerceIn(0f, 1f)
        }
        channelsColumn.layoutParams = (channelsColumn.layoutParams as LinearLayout.LayoutParams).apply {
            width = w[3]
            weight = 0f
        }
        epgPanel.layoutParams = epgPanel.layoutParams.apply { width = w[4] }
    }

    /** Closed panels must not be focusable. */
    private fun applyVisibility() {
        for (fp in facetPanes) fp.body.visibility = if (fp.kind == pane) View.VISIBLE else View.INVISIBLE
    }

    private fun setPane(p: Pane) {
        if (pane == p) return
        pane = p
        updateRails()
        // While focus is in the guide, mark the current channel in the narrowed list.
        channelAdapter.setSelected(if (p == Pane.EPG) detailChannel?.id ?: -1 else -1)
        collapseAnim?.cancel()
        for (fp in facetPanes) fp.body.visibility = View.VISIBLE
        val avail = paneAvail()
        if (avail <= 0) return // not laid out yet; the layout listener applies the widths
        val to = paneWidths(p, avail)
        val from = IntArray(5) {
            when (it) {
                3 -> channelsColumn.width
                4 -> epgPanel.width
                else -> facetPanes[it].root.width
            }
        }
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = 180
        anim.addUpdateListener {
            val f = it.animatedValue as Float
            val w = IntArray(5) { i -> lerp(from[i], to[i], f) }
            w[3] = avail - w[0] - w[1] - w[2] - w[4] // channels take up whatever is left
            setWidths(w)
        }
        var cancelled = false
        anim.doOnCancel { cancelled = true }
        anim.doOnEnd {
            if (!cancelled) {
                setWidths(to)
                applyVisibility()
            }
        }
        collapseAnim = anim
        anim.start()
    }

    /** Opens a filter panel (or the channel list) and puts focus on its first ticked entry. */
    private fun focusPane(k: Pane) {
        if (k == Pane.CHANNELS) { focusChannel(); return }
        if (k == Pane.EPG) { enterGuide(); return }
        val fp = facetPanes[k.ordinal]
        setPane(k)
        val idx = fp.adapter.currentList.indexOfFirst { it.selected && it.facet.key != null }.coerceAtLeast(0)
        (fp.list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(idx, 80)
        fp.list.postDelayed({
            val v = fp.list.findViewHolderForAdapterPosition(idx)?.itemView
            if (v != null) v.requestFocus() else fp.list.requestFocus()
        }, 60)
    }

    /** Moves focus from the filter panel to the channel last looked at (or the first visible one). */
    private fun focusChannel(): Boolean {
        val r = result ?: return false
        if (r.channels.isEmpty()) return false
        val lm = channelList.layoutManager as LinearLayoutManager
        val current = detailChannel
        var idx = if (current != null) r.channels.indexOfFirst { it.id == current.id } else -1
        if (idx < 0) idx = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        val holder = channelList.findViewHolderForAdapterPosition(idx)
        if (holder != null) {
            holder.itemView.requestFocus()
        } else {
            lm.scrollToPositionWithOffset(idx, 80)
            channelList.postDelayed({
                channelList.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
            }, 60)
        }
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && overlay.visibility != View.VISIBLE) {
            val f = currentFocus
            if (f != null) {
                val first = event.repeatCount == 0 // a held key must not keep hopping between panes
                val fp = facetPanes.firstOrNull { isWithin(it.body, f) }
                val key = event.keyCode
                // These are always consumed: if they fell through, Android's focus search could pick the
                // top-bar buttons, which sit up and to the right of the first channel.
                when {
                    fp != null && key == KeyEvent.KEYCODE_DPAD_RIGHT -> { if (first) advanceFrom(fp); return true }
                    fp != null && key == KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (first && fp.kind.ordinal > 0) focusPane(Pane.values()[fp.kind.ordinal - 1])
                        return true
                    }
                    isWithin(channelList, f) && key == KeyEvent.KEYCODE_DPAD_LEFT -> { if (first) focusPane(Pane.TAGS); return true }
                    isWithin(channelList, f) && key == KeyEvent.KEYCODE_DPAD_RIGHT -> { if (first) enterGuide(); return true }
                    isWithin(epgPanel, f) && key == KeyEvent.KEYCODE_DPAD_LEFT -> { if (first) focusChannel(); return true }
                    isWithin(epgPanel, f) && key == KeyEvent.KEYCODE_DPAD_RIGHT -> return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        cancelPendingPlay()
    }

    override fun onDestroy() {
        super.onDestroy()
        collapseAnim?.cancel()
        val vto = window.decorView.viewTreeObserver
        if (vto.isAlive) vto.removeOnGlobalFocusChangeListener(focusListener)
    }

    private var afterRecompute: (() -> Unit)? = null

    private fun recompute(debounceMs: Long = 0, then: (() -> Unit)? = null) {
        val idx = Repo.index ?: return
        if (then != null) afterRecompute = then
        recomputeJob?.cancel()
        val f = filter
        recomputeJob = lifecycleScope.launch {
            if (debounceMs > 0) delay(debounceMs)
            val favs = Repo.prefs.favourites()
            val blocked = Repo.prefs.blockedUrls()
            val r = withContext(Dispatchers.Default) { idx.browse(f, favs, blocked) }
            if (firstResult && r.channels.isEmpty() && f.hasSelection) {
                // The saved selection no longer matches anything in this playlist.
                Toast.makeText(
                    this@MainActivity,
                    "No channels match the saved filters, showing all",
                    Toast.LENGTH_LONG
                ).show()
                setFilter(filter.clearedSelection())
                recompute()
                return@launch
            }
            result = r
            showFacets(r)
            channelAdapter.submit(r.channels)
            summary.text = summaryText()
            if (firstResult) {
                firstResult = false
                focusFirstChannel()
            }
            if (!channelList.hasFocus()) showDetail(r.channels.firstOrNull())
            afterRecompute?.let { afterRecompute = null; it() }
        }
    }

    private fun showFacets(r: BrowseResult) {
        for (fp in facetPanes) {
            val list = when (fp.kind) {
                Pane.COUNTRY -> r.countries
                Pane.LANGUAGE -> r.languages
                else -> r.tags
            }
            val sel = selectionOf(fp.kind)
            val hidden = hiddenOf(fp.kind)
            fp.adapter.submitList(
                list.map {
                    if (it.key == null) FacetRow(it, sel.isEmpty() && hidden.isEmpty())
                    else FacetRow(it, it.key in sel, it.key in hidden)
                }
            )
        }
    }

    private fun summaryText(): String {
        val r = result
        fun join(items: List<String>) =
            if (items.size <= 2) items.joinToString(" + ") else items.take(2).joinToString(" + ") + " +${items.size - 2}"
        val parts = ArrayList<String>(5)
        if (filter.countries.isNotEmpty()) parts.add(join(filter.countries.map { if (it.isEmpty()) "Unknown country" else Repo.countryName(it) }.sorted()))
        if (filter.languages.isNotEmpty()) parts.add(join(filter.languages.map { it.ifEmpty { "Unknown language" } }.sorted()))
        if (filter.tags.isNotEmpty()) parts.add(join(filter.tags.map { it.ifEmpty { "Untagged" } }.sorted()))
        val hide = ArrayList<String>()
        hide.addAll(filter.notCountries.map { if (it.isEmpty()) "Unknown country" else Repo.countryName(it) }.sorted())
        hide.addAll(filter.notLanguages.map { it.ifEmpty { "Unknown language" } }.sorted())
        hide.addAll(filter.notTags.map { it.ifEmpty { "Untagged" } }.sorted())
        if (hide.isNotEmpty()) parts.add("not " + join(hide))
        if (filter.query.isNotBlank()) parts.add("“${filter.query.trim()}”")
        if (filter.favOnly) parts.add("Favourites")
        val count = r?.channels?.size ?: 0
        val n = "$count channel" + if (count == 1) "" else "s"
        return if (parts.isEmpty()) n else n + "  —  " + parts.joinToString(" · ")
    }

    private fun focusFirstChannel() {
        channelList.postDelayed({
            channelList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
        }, 200)
    }

    private fun metaLine(c: Channel, full: Boolean): String {
        val parts = ArrayList<String>(3)
        if (c.country.isNotEmpty()) {
            val flag = TextUtil.flag(c.country)
            val label = if (full) Repo.countryName(c.country) else c.country
            parts.add(if (flag.isEmpty()) label else "$flag $label")
        }
        if (c.languages.isNotEmpty()) parts.add(c.languages.take(3).joinToString(", "))
        if (c.category.isNotEmpty()) parts.add(c.category.replace(";", ", "))
        return parts.joinToString("  ·  ")
    }

    private fun play(position: Int) {
        val r = result ?: return
        Repo.queue = r.channels
        Repo.queueIndex = position
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    // OK plays, but only after a short wait to see whether a second press follows (double OK = favourite).
    private var pendingPlay: Runnable? = null
    private var pendingTapId = -1

    private fun cancelPendingPlay() {
        pendingPlay?.let { channelList.removeCallbacks(it) }
        pendingPlay = null
        pendingTapId = -1
    }

    private fun channelTap(c: Channel, position: Int) {
        if (pendingPlay != null && pendingTapId == c.id) {
            cancelPendingPlay()
            toggleFav(c, position) // second press: favourite instead of playing
            return
        }
        cancelPendingPlay()
        val r = Runnable {
            pendingPlay = null
            pendingTapId = -1
            // the list may have changed during the wait, so look the channel up again
            val pos = result?.channels?.indexOfFirst { it.id == c.id } ?: -1
            if (pos >= 0) play(pos)
        }
        pendingPlay = r
        pendingTapId = c.id
        channelList.postDelayed(r, DOUBLE_TAP_MS)
    }

    /** Hold OK on a channel: add it to the blocked list, which hides it everywhere (Settings lists them). */
    private fun blockChannel(c: Channel, position: Int) {
        cancelPendingPlay()
        Repo.prefs.block(c.url, c.name)
        Toast.makeText(
            this,
            "Hidden: ${c.name}  (Settings > Blocked channels to bring it back)",
            Toast.LENGTH_LONG
        ).show()
        recompute(then = { focusChannelAt(position) })
    }

    /** After the list changes, puts focus on the channel now at [position] (or the last one). */
    private fun focusChannelAt(position: Int) {
        val n = result?.channels?.size ?: 0
        if (n == 0) return
        val idx = position.coerceIn(0, n - 1)
        val lm = channelList.layoutManager as LinearLayoutManager
        channelList.postDelayed({
            val h = channelList.findViewHolderForAdapterPosition(idx)
            if (h != null) {
                h.itemView.requestFocus()
            } else {
                lm.scrollToPositionWithOffset(idx, 80)
                channelList.postDelayed({
                    channelList.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                }, 60)
            }
        }, 50)
    }

    /** Lists blocked channels; tick the ones to bring back. */
    private fun showBlockedDialog(onChanged: () -> Unit) {
        val map = Repo.prefs.blocked()
        if (map.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Blocked channels")
                .setMessage("No channels are blocked.\n\nHold OK on a channel in the list to hide it.")
                .setPositiveButton("Close", null)
                .show()
            return
        }
        val urls = map.keys.sortedBy { (map[it] ?: "").lowercase() }
        val names = urls.map { u ->
            val host = try { java.net.URI(u).host } catch (e: Exception) { null }
            (map[u] ?: u) + (if (host != null) "   ($host)" else "")
        }
        val checked = BooleanArray(urls.size)
        AlertDialog.Builder(this)
            .setTitle("Blocked channels (${urls.size}): tick to unblock")
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Unblock ticked") { _, _ ->
                val sel = urls.filterIndexed { i, _ -> checked[i] }
                if (sel.isNotEmpty()) {
                    Repo.prefs.unblock(sel)
                    recompute()
                    onChanged()
                }
            }
            .setNeutralButton("Unblock all") { _, _ ->
                Repo.prefs.unblock(urls)
                recompute()
                onChanged()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun toggleFav(c: Channel, position: Int) {
        val nowFav = Repo.prefs.toggleFav(c.url)
        Toast.makeText(this, if (nowFav) "Added to favourites" else "Removed from favourites", Toast.LENGTH_SHORT).show()
        if (!nowFav && filter.favOnly) recompute() else channelAdapter.notifyItemChanged(position)
    }

    // ------------------------------------------------------------------ channel detail + guide

    private var detailChannel: Channel? = null
    private fun detailChannelNow() = detailChannel

    private var guideJob: Job? = null

    /** Outcome of the last guide lookup for a channel when it found nothing (or failed). */
    private class GuideNote(val channelId: Int, val text: String, val error: Boolean)
    private var guideNote: GuideNote? = null

    /** A global (Settings) guide that failed to download/import, shown when a channel has no data. */
    private var guideProblem: String? = null

    // State of the running per-channel lookup, rendered live in the guide panel.
    private var guideToken = 0
    private var searchingId = -1
    private var searchStarted = 0L
    private var searchStage = ""
    private var searchUrl = ""
    private var searchCountry = ""

    /** The status line without transient download progress, so it can be restored afterwards. */
    private var baseStatus = ""

    /** False while the guide panel is still catching up with the channel that has focus. */
    private var detailReady = true

    /** RIGHT was pressed before the panel was ready; enter the guide as soon as it is. */
    private var pendingEnter = false

    private fun showDetail(c: Channel?) {
        detailChannel = c
        detailJob?.cancel()
        detailReady = c == null
        if (c == null) {
            detailName.text = ""
            detailMeta.text = ""
            detailLogo.setImageResource(R.drawable.ic_tv)
            progAdapter.submit(emptyList(), System.currentTimeMillis())
            epgEmpty.visibility = View.GONE
            progDesc.text = ""
            return
        }
        detailName.text = c.name
        detailMeta.text = metaLine(c, full = true)
        detailLogo.load(c.logo.takeIf { it.isNotBlank() } ?: R.drawable.ic_tv) {
            placeholder(R.drawable.ic_tv)
            error(R.drawable.ic_tv)
        }
        detailJob = lifecycleScope.launch {
            delay(120) // don't query while the user is scrolling quickly
            val now = System.currentTimeMillis()
            val (list, stale) = withContext(Dispatchers.IO) {
                Repo.epg.forChannel(c.epgKey, now, now + 36 * 3_600_000L) to Repo.guideStale(c)
            }
            val hadFocus = epgEmpty.hasFocus()
            progAdapter.submit(list, now)
            if (list.isEmpty()) {
                epgEmpty.visibility = View.VISIBLE
                val canFind = Repo.canFindGuide(c)
                // Always focusable, so moving right lands here: it starts the lookup or explains why not.
                epgEmpty.isFocusable = true
                val note = guideNote?.takeIf { it.channelId == c.id }
                val problem = guideProblem
                if (searchingId == c.id) {
                    renderSearch() // a lookup is running: keep showing its live progress
                } else {
                    epgEmpty.text = when {
                        note != null -> note.text
                        canFind -> "No guide for this channel yet.\nMove here to search the ${Repo.countryName(c.country)} guide."
                        Repo.autoGuideEnabled() && c.country.isEmpty() ->
                            "No guide data. This channel's country isn't known, so its guide can't be looked up automatically."
                        problem != null -> problem + "\n\nOpen Settings to check the guide URL."
                        guideState == GuideState.NONE -> "No programme guide.\nOpen Settings and enter an XMLTV guide URL."
                        guideState == GuideState.LOADING -> "The guide is still loading…"
                        else -> "No guide data for this channel."
                    }
                    val isError = note?.error == true || (note == null && !canFind && problem != null)
                    epgEmpty.setTextColor(
                        ContextCompat.getColor(this@MainActivity, if (isError) R.color.error else R.color.text_dim)
                    )
                }
                epgSpinner.visibility = if (searchingId == c.id) View.VISIBLE else View.GONE
                progDesc.text = ""
            } else {
                hideEmptyHint(moveFocus = hadFocus)
                val p = list.first()
                progDesc.text = buildString {
                    append(Fmt.range(this@MainActivity, p.start, p.stop))
                    append('\n')
                    append(p.title)
                    append("\n\n")
                    append(p.desc.ifEmpty { "No description." })
                }
            }
            detailReady = true
            if (pendingEnter) {
                pendingEnter = false
                if (!epgPanel.hasFocus()) enterGuide()
            }
            // This channel's guide was fetched before and has aged out: refresh it quietly.
            if (stale && !pendingEnter) refreshGuideQuietly(c)
        }
    }

    /**
     * RIGHT from the channel list: moves into the guide panel. If the channel has programmes, focus goes to
     * the first one; otherwise focus goes to the status box and the guide lookup starts right away.
     * (Done here, from the key press, rather than from a focus callback, so it always fires.)
     */
    private fun enterGuide(): Boolean {
        val c = detailChannel ?: return false
        if (!detailReady) {
            pendingEnter = true // the panel is still loading this channel; enter when it's ready
            return true
        }
        setPane(Pane.EPG)
        if (progAdapter.itemCount > 0) {
            focusWhenReady(8) { epgList.findViewHolderForAdapterPosition(0)?.itemView }
            return true
        }
        epgEmpty.visibility = View.VISIBLE
        epgEmpty.isFocusable = true
        focusWhenReady(8) { epgEmpty }
        if (Repo.canFindGuide(c) && !(searchingId == c.id && guideJob?.isActive == true)) searchGuide(c)
        return true
    }

    /** Requests focus on the view [target] returns, retrying for a moment while layout catches up. */
    private fun focusWhenReady(tries: Int, target: () -> View?) {
        val v = target()
        if (v != null && v.isShown && v.requestFocus()) return
        if (tries > 0) window.decorView.postDelayed({ focusWhenReady(tries - 1, target) }, 50)
    }

    /** Hides the "no guide" hint; if it had focus, moves focus to the first programme first. */
    private fun hideEmptyHint(moveFocus: Boolean) {
        if (!moveFocus) {
            epgEmpty.visibility = View.GONE
            epgEmpty.isFocusable = false
            return
        }
        epgList.postDelayed({
            epgList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            epgEmpty.visibility = View.GONE
            epgEmpty.isFocusable = false
        }, 80)
    }

    private fun renderSearch() {
        val id = searchingId
        if (id < 0 || detailChannel?.id != id) return
        val secs = (SystemClock.elapsedRealtime() - searchStarted) / 1000
        epgEmpty.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        epgEmpty.text = "Searching the $searchCountry guide…\n$searchUrl\n\n$searchStage  (${secs}s)"
    }

    /**
     * Looks up this channel's guide from its country's guide file (runs when the guide panel gets
     * focus, or on OK). Shows a progress bar, the stage and elapsed time while it runs, and the full
     * error output in the panel if it fails.
     */
    private fun searchGuide(c: Channel, force: Boolean = false) {
        if (!force && searchingId == c.id && guideJob?.isActive == true) return // already running
        guideJob?.cancel()
        val token = ++guideToken
        searchingId = c.id
        searchCountry = Repo.countryName(c.country)
        searchUrl = Repo.guideUrlFor(c).orEmpty()
        searchStarted = SystemClock.elapsedRealtime()
        searchStage = "Contacting the server…"
        guideNote = null
        epgEmpty.visibility = View.VISIBLE
        epgSpinner.visibility = View.VISIBLE
        status.text = "Searching the $searchCountry guide…"
        renderSearch()

        guideJob = lifecycleScope.launch {
            val ticker = launch {
                while (true) {
                    delay(1000)
                    renderSearch() // keeps the elapsed time moving so it's clear something is happening
                }
            }
            try {
                val r = try {
                    Repo.findGuide(c, force) { msg ->
                        epgEmpty.post {
                            if (token == guideToken) {
                                searchStage = msg
                                renderSearch()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Repo.GuideResult(false, "The guide lookup failed unexpectedly.", "${e.javaClass.name}: ${e.message}")
                }
                if (token != guideToken) return@launch
                guideNote = if (r.ok) null else GuideNote(
                    c.id,
                    buildString {
                        append(r.message)
                        if (r.detail.isNotEmpty()) {
                            append("\n\n")
                            append(r.detail)
                        }
                        append("\n\nPress OK to try again.")
                    },
                    error = r.detail.isNotEmpty(),
                )
                searchingId = -1
                epgSpinner.visibility = View.GONE
                refreshNow()
                if (detailChannel?.id == c.id) showDetail(c)
            } finally {
                ticker.cancel()
                if (token == guideToken) {
                    searchingId = -1
                    epgSpinner.visibility = View.GONE
                    status.text = baseStatus
                }
            }
        }
    }

    /** Re-fetches an out-of-date country guide in the background while its channel is selected. */
    private fun refreshGuideQuietly(c: Channel) {
        if (guideJob?.isActive == true) return // a lookup is already running
        guideJob = lifecycleScope.launch {
            try {
                status.text = "Refreshing the ${Repo.countryName(c.country)} guide…"
                val r = try {
                    Repo.findGuide(c) { msg -> status.post { status.text = msg } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Repo.GuideResult(false, "")
                }
                refreshNow()
                if (r.ok && detailChannel?.id == c.id) showDetail(c)
            } finally {
                status.text = baseStatus
            }
        }
    }

    // ------------------------------------------------------------------ settings

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun showSettings() {
        val pad = dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }

        fun label(t: String) = TextView(this).apply {
            text = t
            setPadding(0, dp(10), 0, dp(2))
        }

        val etPlaylist = EditText(this).apply {
            setText(Repo.prefs.playlistUrl)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = DEFAULT_PLAYLIST
        }
        val etEpg = EditText(this).apply {
            setText(Repo.prefs.epgUrl)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://…/guide.xml or guide.xml.gz"
        }
        val etCountryGuide = EditText(this).apply {
            setText(Repo.prefs.countryGuideUrl)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = DEFAULT_COUNTRY_GUIDE
        }
        val cbMeta = CheckBox(this).apply {
            text = "Add country and language data from the iptv-org API"
            isChecked = Repo.prefs.useMeta
        }
        val cbNsfw = CheckBox(this).apply {
            text = "Hide adult channels"
            isChecked = Repo.prefs.hideNsfw
        }
        val etLimit = EditText(this).apply {
            val mb = Repo.prefs.guideMaxMb
            setText(if (mb > 0) mb.toString() else "")
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0 or empty = unlimited"
        }
        val etCacheMax = EditText(this).apply {
            val mb = Repo.prefs.guideCacheMaxMb
            setText(if (mb > 0) mb.toString() else "")
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0 or empty = unlimited"
        }
        val etCacheHours = EditText(this).apply {
            setText(Repo.prefs.guideCacheHours.toString())
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "hours, at least 1"
        }
        val storageText = TextView(this).apply {
            text = "Checking storage…"
            textSize = 12f
        }
        lifecycleScope.launch {
            storageText.text = withContext(Dispatchers.IO) { Repo.storageInfo() }
        }
        val btnClearCache = Button(this).apply {
            text = "Delete saved guide files"
            isAllCaps = false
            setOnClickListener {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { Repo.clearGuideCache() }
                    storageText.text = withContext(Dispatchers.IO) { Repo.storageInfo() }
                }
            }
        }
        val cbScope = CheckBox(this).apply {
            text = "Guide lookup loads only the selected channel (recommended; big countries have thousands)"
            isChecked = Repo.prefs.guideSelectedOnly
        }
        val cbGeo = CheckBox(this).apply {
            text = "Hide geo-blocked channels (as marked in the playlist)"
            isChecked = Repo.prefs.hideGeo
        }

        box.addView(label("Playlist URL (M3U)"))
        box.addView(etPlaylist)
        box.addView(label("Programme guide URL (XMLTV, optional; comma separated for several)"))
        box.addView(etEpg)
        box.addView(TextView(this).apply {
            text = "Leave the guide empty to use the guide address announced by the playlist (url-tvg), if it has one."
            textSize = 12f
        })
        box.addView(label("Automatic guide lookup by country (URL template, empty = off)"))
        box.addView(etCountryGuide)
        box.addView(TextView(this).apply {
            text = "{cc} becomes the channel's country code (uk becomes gb). The default is the third-party " +
                "IPTV-EPG.org service; other providers with one XMLTV file per country work too."
            textSize = 12f
        })
        box.addView(cbScope)
        box.addView(label("Guide download size limit in MB (empty or 0 = unlimited)"))
        box.addView(etLimit)
        box.addView(label("Saved guide files: total size limit in MB (empty or 0 = unlimited)"))
        box.addView(etCacheMax)
        box.addView(label("Saved guide files: keep for this many hours before downloading again"))
        box.addView(etCacheHours)
        box.addView(storageText)
        box.addView(btnClearCache)
        box.addView(cbMeta)
        box.addView(cbNsfw)
        box.addView(cbGeo)
        val btnBlocked = Button(this).apply {
            text = "Blocked channels (${Repo.prefs.blocked().size})…"
            isAllCaps = false
            setOnClickListener {
                showBlockedDialog { text = "Blocked channels (${Repo.prefs.blocked().size})…" }
            }
        }
        box.addView(btnBlocked)

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val p = Repo.prefs
                val newPlaylist = etPlaylist.text.toString().trim().ifEmpty { DEFAULT_PLAYLIST }
                val newEpg = etEpg.text.toString().trim()
                val playlistChanged = newPlaylist != p.playlistUrl
                val reloadPlaylist = playlistChanged || cbMeta.isChecked != p.useMeta ||
                    cbNsfw.isChecked != p.hideNsfw || cbGeo.isChecked != p.hideGeo
                val epgChanged = newEpg != p.epgUrl
                val newTemplate = etCountryGuide.text.toString().trim()
                val templateChanged = newTemplate != p.countryGuideUrl
                p.playlistUrl = newPlaylist
                p.epgUrl = newEpg
                p.countryGuideUrl = newTemplate
                val scopeChanged = cbScope.isChecked != p.guideSelectedOnly
                p.guideSelectedOnly = cbScope.isChecked
                val newLimit = etLimit.text.toString().trim().toIntOrNull() ?: 0
                val limitChanged = newLimit != p.guideMaxMb
                p.guideMaxMb = newLimit
                p.guideCacheMaxMb = etCacheMax.text.toString().trim().toIntOrNull() ?: 0
                p.guideCacheHours = etCacheHours.text.toString().trim().toIntOrNull() ?: 12
                p.useMeta = cbMeta.isChecked
                p.hideNsfw = cbNsfw.isChecked
                p.hideGeo = cbGeo.isChecked
                if (reloadPlaylist) {
                    // A different playlist may not have the saved country/language; other changes keep it.
                    if (playlistChanged) setFilter(Filter(query = filter.query, favOnly = filter.favOnly))
                    reload(force = false)
                } else if (epgChanged) {
                    startEpg(force = true)
                }
                if (templateChanged || scopeChanged || limitChanged) {
                    guideNote = null
                    lifecycleScope.launch(Dispatchers.IO) { Repo.epg.clearFailedSrc() }
                    detailChannel?.let { showDetail(it) }
                    if (Repo.hasGuideSource().not()) {
                        baseStatus = if (Repo.autoGuideEnabled()) "Guide: found per channel on demand" else "No guide configured (Settings)"
                        status.text = baseStatus
                    }
                }
            }
            .setNeutralButton("Defaults") { _, _ ->
                val p = Repo.prefs
                p.playlistUrl = DEFAULT_PLAYLIST
                p.epgUrl = ""
                p.countryGuideUrl = DEFAULT_COUNTRY_GUIDE
                p.useMeta = true
                p.hideNsfw = true
                p.hideGeo = false
                p.guideSelectedOnly = true
                p.guideMaxMb = 400
                p.guideCacheMaxMb = 500
                p.guideCacheHours = 12
                setFilter(Filter(query = filter.query, favOnly = filter.favOnly))
                reload(force = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
