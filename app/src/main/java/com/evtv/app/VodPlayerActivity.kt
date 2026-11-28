package com.evtv.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C as MC
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** Ana ekran ile film oynatıcısı arasındaki köprü. */
object PlayBridge {
    var vm: AppViewModel? = null
}

/**
 * Film ve dizi oynatıcısı. Android'in standart oynatıcı kontrollerini kullanır:
 * ilerleme çubuğu, duraklat, ileri/geri, altyazı (CC) ve ses dili menüsü.
 */
@OptIn(UnstableApi::class)
class VodPlayerActivity : ComponentActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var view: TvPlayerView
    private lateinit var titleBox: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var subText: TextView
    private lateinit var messageText: TextView
    private lateinit var seekBox: LinearLayout
    private lateinit var seekText: TextView
    private lateinit var seekBar: android.widget.ProgressBar
    private val hideSeek = Runnable {
        seekBox.visibility = View.GONE
        seekTarget = -1L
    }
    private lateinit var subPanel: LinearLayout
    private lateinit var subStatus: TextView
    private lateinit var subList: ListView
    private lateinit var subButton: TextView
    private lateinit var prefs: Prefs
    private lateinit var subs: OpenSubtitles
    private var subResults: List<SubResult> = emptyList()
    /** Otomatik altyazı kontrolü yapılmış öğeler */
    private val autoChecked = HashSet<String>()
    private var queue: List<VodPlay> = emptyList()
    private var hasError = false
    private var triedFailover = false
    private val handler = Handler(Looper.getMainLooper())

    private val saver = object : Runnable {
        override fun run() {
            saveCurrent()
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val vm = PlayBridge.vm
        queue = vm?.vodQueue.orEmpty()
        if (vm == null || queue.isEmpty()) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        subs = OpenSubtitles(this, prefs)

        // ---- Altyazı ve ses tercihleri ----
        val selector = DefaultTrackSelector(this)
        val params = selector.buildUponParameters()
        val langs = Prefs(this).subtitleLangs
        if (langs.isEmpty()) params.setPreferredTextLanguage(null)
        else params.setPreferredTextLanguages(*langs.toTypedArray())
        selector.setParameters(params)

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(30_000)
        val renderers = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            // TV'nin çözemediği Dolby/DTS seslerini yazılımla çöz
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        player = ExoPlayer.Builder(this, renderers)
            .setTrackSelector(selector)
            .setLoadControl(buildLoadControl(prefs.bufferLevel, live = false))
            // DefaultDataSource: hem internet hem de indirilen altyazı dosyası okunabilsin
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(MC.USAGE_MEDIA).setContentType(MC.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
            .build()

        val items = queue.map { q ->
            MediaItem.Builder()
                .setUri(q.url)
                .setMediaId(q.key)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(q.title).setSubtitle(q.subtitle).build())
                .build()
        }
        player.setMediaItems(items, 0, queue.first().startMs.coerceAtLeast(0L))
        player.playWhenReady = true
        player.prepare()

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val prevIndex = player.previousMediaItemIndex
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && prevIndex != MC.INDEX_UNSET) {
                    // Önceki bölüm sonuna kadar izlendi
                    queue.getOrNull(prevIndex)?.let { PlayBridge.vm?.markDone(it.key) }
                }
                mediaItem?.mediaId?.let { id ->
                    if (id.startsWith("e")) PlayBridge.vm?.onEpisodeStarted(id.removePrefix("e"))
                }
                updateTitle()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!tracks.isEmpty) maybeAutoSubtitle(tracks)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    hideMessage()
                    triedFailover = false
                }
                if (state == Player.STATE_ENDED) {
                    currentItem()?.let { PlayBridge.vm?.markDone(it.key) }
                    finish()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Ağ hatasında önce yedek sunucuyu dene, video kaldığı yerden devam etsin
                val vm2 = PlayBridge.vm
                if (error.errorCode in 2000..2999 && vm2 != null && vm2.servers().size > 1 && !triedFailover) {
                    triedFailover = true
                    val idx = player.currentMediaItemIndex
                    val pos = player.currentPosition
                    lifecycleScope.launch {
                        if (vm2.failover()) {
                            val items = (0 until player.mediaItemCount).map { i ->
                                val it0 = player.getMediaItemAt(i)
                                val u = it0.localConfiguration?.uri?.toString() ?: return@map it0
                                it0.buildUpon().setUri(vm2.rebase(u)).build()
                            }
                            queue = queue.map { it.copy(url = vm2.rebase(it.url)) }
                            player.setMediaItems(items, idx, pos)
                            player.prepare()
                            player.play()
                            toast("Yedek sunucuya geçildi")
                        } else {
                            onPlayerError(error)
                        }
                    }
                    return
                }
                showMessage(
                    when (error.errorCode) {
                        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                            "Sunucu bu videoyu vermedi (bağlantı sınırı veya kaldırılmış olabilir)."
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                            "Bağlantı koptu."
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
                            "Bu videonun biçimi TV'nde desteklenmiyor."
                        else -> "Video açılamadı (${error.errorCodeName})."
                    } + "\nOrta tuş: tekrar dene  •  Geri: çık"
                )
            }
        })

        // ---- Görünüm ----
        titleText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        }
        subText = TextView(this).apply {
            setTextColor(0xFFB8C0CC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleText)
            addView(subText)
        }
        subButton = TextView(this).apply {
            text = "🔍 İnternetten altyazı"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            isFocusable = true
            isClickable = true
            background = buttonBg(false)
            setOnFocusChangeListener { v, has ->
                v.background = buttonBg(has)
                // Düğme seçiliyken kontroller kapanmasın
                view.controllerShowTimeoutMs = if (has) 0 else 4_000
                view.showController()
            }
            setOnClickListener { openSubtitlePanel() }
        }
        titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(48), dp(32), dp(48), dp(48))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC000000.toInt(), 0x00000000),
            )
            addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
            addView(subButton, LinearLayout.LayoutParams(-2, -2))
            // Başta gizli; film başlarken kısa süre gösterilir, sonra kontrollerle birlikte açılır
            visibility = View.GONE
        }

        // ---- İnternetten altyazı paneli (sağda) ----
        subStatus = TextView(this).apply {
            setTextColor(0xFFB8C0CC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(6), 0, dp(10))
        }
        subList = ListView(this).apply {
            divider = null
            setSelector(GradientDrawable().apply { setColor(0xFF2B6BFF.toInt()); cornerRadius = dp(8).toFloat() })
        }
        subPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(0xF0101318.toInt())
            visibility = View.GONE
            addView(TextView(this@VodPlayerActivity).apply {
                text = "İnternetten altyazı"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(subStatus)
            addView(subList, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        messageText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(20), dp(28), dp(20))
            background = GradientDrawable().apply {
                setColor(0xDD000000.toInt())
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }

        view = TvPlayerView(this).apply {
            player = this@VodPlayerActivity.player
            useController = true
            controllerShowTimeoutMs = 4_000
            // Başlarken/yüklenirken kontroller kendiliğinden açılmasın
            controllerAutoShow = false
            setShowSubtitleButton(true)
            setShowNextButton(queue.size > 1)
            setShowPreviousButton(queue.size > 1)
            setShowFastForwardButton(true)
            setShowRewindButton(true)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
            keepScreenOn = true
            isFocusable = true
            isFocusableInTouchMode = true
            onCenterWhenError = { if (hasError) retry() else false }
            onMenu = { openSubtitlePanel() }
            onSeek = { forward, repeat -> quickSeek(forward, repeat) }
            subtitleView?.let { styleSubtitles(it, vm.subtitleSize) }
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
                titleBox.visibility = v
                if (v != View.VISIBLE) navigated = false
            })
        }

        // ---- Sağ/sol ile sarma göstergesi (kontrol paneli açılmadan) ----
        seekText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF4C8DFF.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x66FFFFFF)
        }
        seekBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(40), dp(48), dp(36))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xDD000000.toInt(), 0x00000000),
            )
            visibility = View.GONE
            addView(seekText)
            addView(seekBar, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(10) })
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(-1, -1))
            addView(titleBox, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(seekBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(messageText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(subPanel, FrameLayout.LayoutParams(dp(560), -1, Gravity.END))
        }
        setContentView(root)
        // Kumandayla seçili düğme net görünsün
        view.post { styleControls(view) }
        updateTitle()
        view.requestFocus()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    subPanel.visibility == View.VISIBLE -> closeSubtitlePanel()
                    view.isControllerFullyVisible && !hasError -> view.hideController()
                    else -> finish()
                }
            }
        })
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Basılı tutuldukça hızlanan sarma: 10 sn geri / 30 sn ileri, tuttukça 2-5 dakikaya kadar. */
    private var seekTarget = -1L

    private fun quickSeek(forward: Boolean, repeat: Int) {
        val dur = player.duration.takeIf { it != MC.TIME_UNSET && it > 0 }
        val base = if (forward) 30_000L else 10_000L
        val step = when {
            repeat < 5 -> base
            repeat < 15 -> base * 2
            repeat < 30 -> 120_000L
            else -> 300_000L
        }
        // Art arda basışlarda bir önceki hedeften devam et (oynatıcı henüz yetişmemiş olabilir)
        val from = if (seekBox.visibility == View.VISIBLE && seekTarget >= 0) seekTarget else player.currentPosition
        var target = if (forward) from + step else from - step
        target = target.coerceAtLeast(0L)
        if (dur != null) target = target.coerceAtMost(dur - 2_000)
        seekTarget = target
        player.seekTo(target)

        val sign = if (forward) "⏩" else "⏪"
        seekText.text = buildString {
            append(sign).append("  ")
            append(fmtTime(target))
            if (dur != null) append("  /  ").append(fmtTime(dur))
        }
        seekBar.progress = if (dur != null) ((target * 1000) / dur).toInt() else 0
        seekBox.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeek)
        handler.postDelayed(hideSeek, 2_000)
    }

    /**
     * Oynatıcı düğmelerine belirgin odak görünümü: seçili düğme mavi daire içinde ve büyür;
     * ilerleme çubuğu seçiliyken mavi çerçeve alır.
     */
    private fun styleControls(v: View) {
        if (v === view.subtitleView) return
        when (v) {
            is DefaultTimeBar -> {
                v.setPlayedColor(0xFF4C8DFF.toInt())
                v.setScrubberColor(Color.WHITE)
                v.setBufferedColor(0x88FFFFFF.toInt())
                v.setUnplayedColor(0x44FFFFFF)
                v.background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                        setColor(0x332B6BFF)
                        setStroke(dp(2), 0xFF4C8DFF.toInt())
                        cornerRadius = dp(8).toFloat()
                    })
                    addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
                }
                v.setOnFocusChangeListener { _, has ->
                    if (has) {
                        view.controllerShowTimeoutMs = 6_000
                        view.showController()
                    }
                }
            }
            is ImageButton, is ImageView -> if (v.isFocusable || v.isClickable) {
                v.background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0xFF2B6BFF.toInt())
                        setStroke(dp(2), Color.WHITE)
                    })
                    addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0xFF1E4FCC.toInt())
                    })
                    addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
                }
                v.setOnFocusChangeListener { b, has ->
                    val sc = if (has) 1.3f else 1f
                    b.animate().scaleX(sc).scaleY(sc).setDuration(120).start()
                    if (has) view.showController() // gezinirken kontroller kaybolmasın
                }
            }
            is ViewGroup -> for (i in 0 until v.childCount) styleControls(v.getChildAt(i))
        }
    }

    private fun buttonBg(focused: Boolean) = GradientDrawable().apply {
        setColor(if (focused) 0xFF2B6BFF.toInt() else 0x66000000)
        cornerRadius = dp(10).toFloat()
        if (!focused) setStroke(dp(1), 0x88FFFFFF.toInt())
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // ---------------- İnternetten altyazı ----------------

    /** Panelde aranacak diller: ayarlardaki diller, yoksa Türkçe + İngilizce */
    private fun panelLangs(): List<String> = prefs.subtitleLangs.ifEmpty { listOf("tr", "en") }

    private fun hasEmbedded(tracks: Tracks, lang: String) = tracks.groups.any { g ->
        g.type == MC.TRACK_TYPE_TEXT && (0 until g.length).any { i -> sameLang(g.getTrackFormat(i).language, lang) }
    }

    /**
     * Videonun içinde birinci dilde altyazı yoksa internetten bul.
     * Sıra: videodaki 1. dil → internetten 1. dil → videodaki yedek dil → internetten yedek dil.
     */
    private fun maybeAutoSubtitle(tracks: Tracks) {
        val q = currentItem() ?: return
        if (!autoChecked.add(q.key)) return
        val langs = prefs.subtitleLangs
        if (langs.isEmpty() || !prefs.osAuto) return
        if (hasEmbedded(tracks, langs[0])) return
        // Daha önce indirildiyse doğrudan ekle
        for (l in langs) {
            if (l != langs[0] && hasEmbedded(tracks, l)) break
            val cached = subs.cacheFile(q.key, l)
            if (cached.exists()) {
                attachSubtitle(cached, l, "${langName(l)} (internet)")
                return
            }
        }
        if (!prefs.osConfigured || q.meta == null) return
        lifecycleScope.launch {
            try {
                val results = subs.search(q.meta, langs)
                for (l in langs) {
                    if (l != langs[0] && hasEmbedded(tracks, l)) return@launch // yedek dil videoda zaten var
                    val best = results.firstOrNull { it.lang.equals(l, true) } ?: continue
                    val f = subs.download(best, subs.cacheFile(q.key, l))
                    if (currentItem()?.key == q.key) {
                        attachSubtitle(f, l, "${langName(l)} (internet)")
                        toast("${langName(l)} altyazı internetten eklendi")
                    }
                    return@launch
                }
            } catch (e: Exception) {
                // Otomatik denemede sessiz kal; kullanıcı panelden elle deneyebilir
            }
        }
    }

    private fun openSubtitlePanel() {
        subPanel.visibility = View.VISIBLE
        view.hideController()
        val q = currentItem()
        when {
            !prefs.osConfigured -> {
                subList.adapter = null
                subResults = emptyList()
                subStatus.text = "Kullanmak için ana ekranda Ayarlar → İnternetten altyazı bölümüne ücretsiz OpenSubtitles.com " +
                    "hesabını ve API anahtarını gir.\n\nGeri: kapat"
                subPanel.requestFocus()
                return
            }
            q?.meta == null -> {
                subStatus.text = "Bu video için altyazı aranamıyor."
                return
            }
        }
        runSubtitleSearch(q!!.meta!!, panelLangs())
    }

    /** langs boşsa tüm dillerde arar. */
    private fun runSubtitleSearch(meta: SubMeta, langs: List<String>) {
        subList.adapter = null
        subResults = emptyList()
        subStatus.text = if (langs.isEmpty()) "Tüm dillerde aranıyor…" else "Aranıyor: ${langs.joinToString(", ") { langName(it) }}…"
        lifecycleScope.launch {
            try {
                val found = subs.search(meta, langs).take(if (langs.isEmpty()) 120 else 60)
                // Listenin başında: "tüm dillerde ara" veya "seçili dillere dön"
                val switchRow = if (langs.isEmpty()) "← Sadece ${panelLangs().joinToString(", ") { langName(it) }}"
                else "🌐 Tüm dillerde ara (${SUB_LANGS.size}+ dil)"
                subResults = found
                subStatus.text = if (found.isEmpty()) "Altyazı bulunamadı." else "Seç ve orta tuşa bas (${found.size} sonuç)"
                val rows = listOf(switchRow) + found.map { r ->
                    val tags = listOfNotNull(
                        langName(r.lang),
                        if (r.machine) "otomatik çeviri" else null,
                        if (r.hearingImpaired) "işitme engelli" else null,
                        "${r.downloads} indirme",
                    ).joinToString(" • ")
                    "${r.release}\n$tags"
                }
                subList.adapter = object : ArrayAdapter<String>(
                    this@VodPlayerActivity, android.R.layout.simple_list_item_1, rows,
                ) {
                    override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                        val v = super.getView(position, convertView, parent) as TextView
                        v.setTextColor(if (position == 0) 0xFF8AB4FF.toInt() else Color.WHITE)
                        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        v.maxLines = 3
                        return v
                    }
                }
                subList.setOnItemClickListener { _, _, pos, _ ->
                    if (pos == 0) runSubtitleSearch(meta, if (langs.isEmpty()) panelLangs() else emptyList())
                    else subResults.getOrNull(pos - 1)?.let { pickSubtitle(it) }
                }
                subList.requestFocus()
                subList.setSelection(if (found.isEmpty()) 0 else 1)
            } catch (e: Exception) {
                subStatus.text = e.message ?: "Altyazı aranamadı."
            }
        }
    }

    private fun closeSubtitlePanel() {
        subPanel.visibility = View.GONE
        view.requestFocus()
    }

    private fun pickSubtitle(r: SubResult) {
        val q = currentItem() ?: return
        subStatus.text = "İndiriliyor…"
        lifecycleScope.launch {
            try {
                val f = subs.download(r, java.io.File(cacheDir, "subs/${q.key}_${r.lang}_${r.fileId}.srt"))
                // Bir dahaki sefere otomatik bu kullanılsın
                f.copyTo(subs.cacheFile(q.key, r.lang), overwrite = true)
                attachSubtitle(f, r.lang, "${langName(r.lang)} (internet)")
                closeSubtitlePanel()
                toast("Altyazı eklendi")
            } catch (e: Exception) {
                subStatus.text = e.message ?: "İndirilemedi."
            }
        }
    }

    /** Altyazıyı mevcut videoya ekler ve seçer; video kaldığı yerden devam eder. */
    private fun attachSubtitle(file: java.io.File, lang: String, label: String) {
        val idx = player.currentMediaItemIndex
        val cur = player.currentMediaItem ?: return
        val pos = player.currentPosition
        // Dosyanın gerçek biçimine göre (SRT / VTT / ASS)
        val head = runCatching { file.bufferedReader().use { r -> CharArray(512).let { b -> String(b, 0, r.read(b).coerceAtLeast(0)) } } }
            .getOrDefault("").trimStart('\uFEFF', ' ', '\n', '\r')
        val mime = when {
            head.startsWith("WEBVTT") -> MimeTypes.TEXT_VTT
            head.contains("[Script Info]", ignoreCase = true) -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
            .setMimeType(mime)
            .setLanguage(lang)
            .setLabel(label)
            .setId("web_$lang")
            .setSelectionFlags(MC.SELECTION_FLAG_DEFAULT)
            .build()
        val item = cur.buildUpon().setSubtitleConfigurations(listOf(sub)).build()
        // CC menüsünden yapılmış "Kapalı" / başka iz seçimi yeni altyazıyı gizlemesin
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(MC.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(MC.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage(lang)
            .build()
        // Listeyi yeniden kur: aynı adreste "güncelleme" yapılırsa oynatıcı altyazıyı yüklemiyor
        val items = (0 until player.mediaItemCount).map { if (it == idx) item else player.getMediaItemAt(it) }
        player.setMediaItems(items, idx, pos)
        player.prepare()
        player.play()
    }

    private fun currentItem(): VodPlay? = queue.getOrNull(player.currentMediaItemIndex)

    private val hideTitle = Runnable {
        if (!view.isControllerFullyVisible && !subButton.hasFocus()) titleBox.visibility = View.GONE
    }

    private fun updateTitle() {
        val q = currentItem() ?: return
        titleText.text = q.title
        subText.text = q.subtitle.orEmpty()
        subText.visibility = if (q.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        // Film/bölüm başlarken adını 4 sn göster
        titleBox.visibility = View.VISIBLE
        handler.removeCallbacks(hideTitle)
        handler.postDelayed(hideTitle, 4_000)
    }

    private fun showMessage(text: String) {
        hasError = true
        messageText.text = text
        messageText.visibility = View.VISIBLE
    }

    private fun hideMessage() {
        hasError = false
        messageText.visibility = View.GONE
    }

    private fun retry(): Boolean {
        hideMessage()
        player.prepare()
        player.play()
        return true
    }

    private fun saveCurrent() {
        if (!::player.isInitialized) return
        val q = currentItem() ?: return
        val dur = player.duration
        if (dur == MC.TIME_UNSET || dur <= 0) return
        PlayBridge.vm?.savePosition(q.key, player.currentPosition, dur)
    }

    override fun onStart() {
        super.onStart()
        if (::player.isInitialized) handler.postDelayed(saver, 10_000)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(saver)
        if (::player.isInitialized) {
            saveCurrent()
            player.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::player.isInitialized) player.release()
        PlayBridge.vm?.onVodPlayerClosed()
    }
}

/** Altyazılar: beyaz yazı, siyah kontur; boyut ayarlanabilir. */
@OptIn(UnstableApi::class)
private fun styleSubtitles(v: SubtitleView, size: Int) {
    v.setStyle(
        CaptionStyleCompat(
            Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null,
        )
    )
    val factor = when (size) {
        0 -> 0.85f
        2 -> 1.35f
        else -> 1.1f
    }
    v.setApplyEmbeddedFontSizes(false)
    v.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * factor)
}

/**
 * Kumanda kısayolları (kontroller gizliyken):
 * Sol = 10 sn geri, Sağ = 30 sn ileri, Orta = duraklat/oynat.
 * Kontroller açıkken tuşlar normal şekilde düğmeler arasında gezer.
 */
@SuppressLint("ViewConstructor")
@OptIn(UnstableApi::class)
class TvPlayerView(ctx: Context) : PlayerView(ctx) {
    var onCenterWhenError: (() -> Boolean)? = null
    var onMenu: (() -> Unit)? = null
    /** Sağ/sol: (ileri mi, tuş tekrar sayısı) */
    var onSeek: ((Boolean, Int) -> Unit)? = null
    /** Orta tuşa basma bizim tarafımızdan başlatıldı mı (bırakma da bizde kalsın) */
    private var centerDown = false
    /** Kontroller açıkken kullanıcı yön tuşlarıyla bir düğmeye gitti mi */
    var navigated = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val p = player ?: return super.dispatchKeyEvent(event)
        val code = event.keyCode
        val isCenter = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
            code == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (isCenter && onCenterWhenError?.invoke() == true) return true
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_CAPTIONS) {
            if (event.action == KeyEvent.ACTION_UP) onMenu?.invoke()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && !isControllerFullyVisible) {
            when {
                code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    onSeek?.invoke(false, event.repeatCount) ?: p.seekBack()
                    return true
                }
                code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    onSeek?.invoke(true, event.repeatCount) ?: p.seekForward()
                    return true
                }
            }
        }
        // Orta tuş = oynat/duraklat (kontroller kapalıyken ya da seçim oynat/duraklat düğmesindeyken).
        // Kullanıcı başka bir düğmeye (CC, ⚙, sonraki) gittiyse o düğmeye basılır.
        if (isCenter) {
            val pp: View? = findViewById(androidx.media3.ui.R.id.exo_play_pause)
            val focused = findFocus()
            // Kullanıcı bilerek başka düğmeye gitmediyse orta tuş her zaman oynat/duraklat
            val ours = !isControllerFullyVisible || !navigated || focused == null || focused === pp || centerDown
            if (ours) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        centerDown = true
                        if (p.playWhenReady) {
                            p.pause()
                            showController()
                            pp?.requestFocus()
                        } else {
                            p.play()
                            hideController()
                        }
                    }
                } else if (event.action == KeyEvent.ACTION_UP) {
                    centerDown = false
                }
                return true
            }
        }
        // Kontroller açıkken yön tuşu = kullanıcı düğmeler arasında geziyor
        if (event.action == KeyEvent.ACTION_DOWN && isControllerFullyVisible && (
                code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)
        ) navigated = true
        // Gizliyken sağ/sol bırakılması kontrol düğmesine gitmesin
        if (event.action == KeyEvent.ACTION_UP && !isControllerFullyVisible &&
            (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) return true
        return super.dispatchKeyEvent(event)
    }
}
