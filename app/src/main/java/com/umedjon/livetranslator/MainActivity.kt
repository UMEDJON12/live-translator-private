package com.umedjon.livetranslator

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.*
import android.view.*
import android.widget.*
import java.io.File
import java.util.Locale
import org.json.JSONArray
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private lateinit var primary: Button
    private lateinit var stop: Button
    private lateinit var targetButton: Button
    private lateinit var voiceButton: Button
    private lateinit var modelButton: Button
    private var page = "home"
    private var updateRender: (() -> Unit)? = null
    private var pendingOverlay = ""
    private var checking = false
    private var voiceDialog: VoiceDialog? = null
    private var catalog: List<Voice>? = null
    private val updateUi by lazy { UpdateDialogs(this) }
    private val back by lazy {
        if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { navigateBack() } else null
    }

    override fun attachBaseContext(base: Context) {
        val tag = base.value("ui")
        super.attachBaseContext(if (tag.isEmpty()) base else base.createConfigurationContext(
            Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }))
    }
    override fun onCreate(state: Bundle?) {
        setTheme(if (darkMode) R.style.Theme_Live_Dark else R.style.Theme_Live)
        super.onCreate(state)
        val existing = prefs.contains("target")
        if (!existing) save("target",target)
        pendingOverlay = state?.getString("overlay").orEmpty()
        settingsY = state?.getInt("settingsY") ?: 0
        navigate(state?.getString("page") ?: "home")
        if (state != null) scroll.post {
            scroll.scrollTo(0,state.getInt("scroll"))
            if (page == "settings" && state.getBoolean("themeFocus")) {
                themeButton.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,null)
            }
        }
        Updates.schedule(this,existing)
        if (state == null) handle(intent)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("scroll",scroll.scrollY)
        outState.putInt("settingsY",settingsY)
        outState.putBoolean("themeFocus",restoreThemeFocus)
        outState.putString("page",page)
        outState.putString("overlay",pendingOverlay)
        super.onSaveInstanceState(outState)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    private fun handle(i: Intent) {
        when (i.action) {
            OPEN_SETTINGS -> navigate("settings")
            UPDATES -> {
                navigate("updates")
                Updates.fromNotice(this)
            }
            "home" -> navigate("home")
        }
    }
    override fun onResume() {
        super.onResume()
        logHandler.removeCallbacks(logTick)
        if (page == "diagnostics") logTick.run()
        Updates.foreground = true
        Control.render = { if (page == "home") render() }
        Updates.render = { updateRender?.invoke(); updateUi.refresh() }
        if (page == "home") render()
        updateUi.resume()
        Updates.render?.invoke()
        Control.idle(this)
        Control.live?.refresh()
    }
    override fun onPause() {
        logHandler.removeCallbacks(logTick)
        Updates.foreground = false
        Control.render = null
        Control.live?.refresh()
        Updates.render = null
        updateUi.pause()
        super.onPause()
    }
    override fun onStop() {
        voiceDialog?.stop()
        Updates.visit.leave(isChangingConfigurations)
        super.onStop()
    }
    override fun onDestroy() {
        voiceDialog?.dismiss()
        updateUi.destroy()
        super.onDestroy()
    }
    override fun onBackPressed() = navigateBack()
    private fun navigateBack() {
        when (page) {
            "diagnostics","updates" -> navigate("settings")
            "settings" -> navigate("home")
            else -> finish()
        }
    }
    private lateinit var scroll: ScrollView
    private lateinit var column: LinearLayout
    private lateinit var resetButton: Button
    private lateinit var indicator: GradientDrawable
    private lateinit var themeButton: Button
    private val colors by lazy { Palette(darkMode) }
    private var restoreThemeFocus = false
    private var settingsY = 0

    private fun navigate(where: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            if (page != "home") onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back!!)
            if (where != "home") onBackInvokedDispatcher.registerOnBackInvokedCallback(0,back!!)
        }
        if (::scroll.isInitialized && page == "settings") settingsY = scroll.scrollY
        logHandler.removeCallbacks(logTick)
        refreshLog = null
        reportStatus = null
        page = where
        updateRender = null
        val gutter = maxOf(dp(16),(resources.displayMetrics.widthPixels-dp(620))/2)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gutter,dp(10),gutter,dp(28))
        }
        column = body
        scroll = ScrollView(this).apply {
            setBackgroundColor(colors.canvas)
            addView(body)
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { view, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(i.left,i.top,i.right,i.bottom)
                insets
            }
        }
        setContentView(scroll)
        if (where != "home") button(tr("Назад","Back")) { navigateBack() }.apply {
            skin(colors.accent,Color.TRANSPARENT)
            symbol(R.drawable.ic_back,colors.accent)
        }
        val label = when(where) {
            "home" -> titleLive
            "settings" -> tr("Настройки","Settings")
            "diagnostics" -> tr("Диагностика","Diagnostics")
            else -> tr("Обновления приложения","App updates")
        }
        title = label
        body.accessibilityPaneTitle = label
        line(label,29,true)
        when(where) {
            "home" -> home()
            "settings" -> {
                settings()
                scroll.post { if (page == "settings") scroll.scrollTo(0,settingsY) }
            }
            "diagnostics" -> diagnostics()
            "updates" -> { card(); updateScreen() }
        }
    }

    private fun card(hero: Boolean = false) {
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (hero) GradientDrawable(GradientDrawable.Orientation.TL_BR,colors.hero).apply {
                cornerRadius = dp(26).toFloat()
            } else surface(colors.card,20,colors.edge)
            val pad = dp(if (hero) 18 else 6)
            setPadding(pad,pad,pad,pad)
            elevation = dp(if (hero) 3 else 1).toFloat()
        }
        body.addView(column,LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(8) })
    }

    private fun add(v: View, gap: Int = 0) {
        column.addView(v, LinearLayout.LayoutParams(-1,if (v is SeekBar) dp(56) else -2).apply { topMargin = dp(gap) })
    }

    private fun line(textLabel: String, size: Int = 15, heading: Boolean = false): TextView {
        if (heading) column = body
        val label = TextView(this).apply {
            text = textLabel
            textSize = size.toFloat()
            setTextColor(if (heading) colors.ink else colors.muted)
            setLineSpacing(0f,1.12f)
            if (heading) {
                isAccessibilityHeading = true
                setTypeface(typeface,1)
                letterSpacing = -0.02f
                setPadding(dp(4),dp(if (size < 25) 18 else 6),dp(4),dp(4))
            } else setPadding(dp(14),dp(8),dp(14),dp(8))
            add(this)
        }
        if (heading && size < 25) card()
        return label
    }

    private fun button(label: String, filled: Boolean = false, clicked: ()->Unit) = Button(this).apply {
        text = label
        skin(if (filled) colors.onAccent else colors.accent,if (filled) colors.accent else Color.TRANSPARENT,filled)
        setOnClickListener { clicked() }
        add(this)
    }

    private fun toggle(label: String, name: String, default: Boolean = false, changed: ()->Unit = {}) {
        add(Switch(this).apply {
            text = label
            contentDescription = label
            textSize = 16f
            minHeight = dp(56)
            setPadding(dp(14),dp(10),dp(14),dp(10))
            setTextColor(colors.ink)
            switchPadding = dp(12)
            isChecked = prefs.getBoolean(name,default)
            fun announceState(on: Boolean) {
                if (Build.VERSION.SDK_INT >= 30) stateDescription = if (on) tr("Включено","On") else tr("Выключено","Off")
            }
            announceState(isChecked)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(name,on).apply()
                announceState(on)
                changed()
            }
        })
    }
    private fun TextView.update(s: String) { if (text.toString() != s) text = s }
    private fun message(s: String) { Toast.makeText(this,s,Toast.LENGTH_LONG).show() }

    private fun home() {
        card(true)
        add(TextView(this).apply {
            text = "Gemini Live"
            textSize = 15f
            letterSpacing = 0.04f
            setTextColor(colors.mint)
            val wave = getDrawable(R.drawable.wave)!!.mutate().apply { setTint(colors.mint) }
            setCompoundDrawablesRelativeWithIntrinsicBounds(null,null,wave,null)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        indicator = surface(State.STOPPED.indicator(),6).apply { setSize(dp(12),dp(12)) }
        status = TextView(this).apply {
            textSize = 21f
            setTypeface(typeface,1)
            setTextColor(Color.WHITE)
            compoundDrawablePadding = dp(10)
            setCompoundDrawablesRelativeWithIntrinsicBounds(indicator,null,null,null)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0,dp(14),0,dp(20))
            add(this)
        }
        primary = button(startLabel,true) { Control.live?.toggle() ?: start() }.apply {
            skin(colors.deep,colors.mint,true,18)
            textSize = 18f
            minHeight = dp(56)
        }
        resetButton = button(resetLabel) { Control.live?.reset() }.apply {
            skin(Color.WHITE,0x18ffffff)
            symbol(R.drawable.ic_reset,colors.mint)
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
        }
        stop = button(stopLabel) { Control.live?.stop() }.apply {
            skin(0xffffcfce.toInt(),Color.TRANSPARENT)
            symbol(R.drawable.ic_stop,currentTextColor)
        }
        line(tr("Параметры перевода","Translation"),20,true)
        choices()
        card()
        button(tr("Настройки","Settings")) { navigate("settings") }.apply {
            symbol(R.drawable.ic_sliders,colors.accent)
        }
        column = body
        line(tr("При переводе в Gemini отправляется только медиазвук. Микрофон и изображение экрана не используются.",
            "During translation, only media audio goes to Gemini. The microphone and screen image are never used."),14)
        render()
    }
    private fun render() {
        val missing = !Control.running && Control.state == State.STOPPED && value("secret").isEmpty()
        indicator.setColor(if (missing) State.PAUSED.indicator() else Control.state.indicator())
        status.update(if (missing) tr("Добавьте API-ключ в настройках","Add an API key in Settings") else describe(Control.state))
        primary.update(when { !Control.running -> startLabel; Control.state == State.PAUSED -> resumeLabel; else -> pauseLabel })
        resetButton.visibility = if (Control.live?.canReset == true) View.VISIBLE else View.GONE
        stop.visibility = if (Control.running) View.VISIBLE else View.GONE
        updateChoices()
    }

    private fun start(retry: Boolean = false) {
        if (!retry) Diagnostics.log(Event.START)
        if (Vault.read(this).isBlank()) { message(describe(State.KEY)); navigate("settings"); return }
        val permissions = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && !notifications.areNotificationsEnabled() && !prefs.getBoolean("asked",false)) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)

        }
        if (permissions.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle(tr("Доступ к медиазвуку","Media audio access"))
                .setMessage(tr("Android называет разрешение «Микрофон». Оно нужно для системного звука. Приложение не слушает микрофон. Для управления из панели разрешите уведомления.",
                    "Android calls the permission Microphone. It is required for playback capture. The app never listens to the microphone. Allow notifications for panel controls."))
                .setPositiveButton(android.R.string.ok) { _,_ ->
                    prefs.edit().putBoolean("asked",true).apply()
                    Diagnostics.log(Event.ACCESS,permissions.joinToString { it.substringAfterLast('.') })
                    requestPermissions(permissions.toTypedArray(),1)
                }
                .setNegativeButton(android.R.string.cancel,null).show()
            return
        }
        Diagnostics.log(Event.ACCESS,"MediaProjection")
        runCatching { startActivityForResult(getSystemService(MediaProjectionManager::class.java)!!.createScreenCaptureIntent(),2) }
            .onFailure { Diagnostics.log(Event.LAUNCH,"MediaProjection",it); Control.update(this,State.DENIED) }
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        permissions.forEachIndexed { i, name ->
            Diagnostics.log(Event.RESULT,"${name.substringAfterLast('.')}=${results.getOrNull(i) == PackageManager.PERMISSION_GRANTED}")
        }
        if (code == 5) updateUi.permissionsResult()
        if (code == 1) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start(true)
            else Control.update(this,State.DENIED)
        }
    }
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code,result,data)
        when (code) {
            6 -> if (result == RESULT_OK) {
                val uri = data?.data
                if (uri?.scheme == "content") exportReport(uri) else reportFailed(IllegalArgumentException())
            } else reportResult(tr("Сохранение отменено","Save cancelled"))
            2 -> handleCaptureConsent(result,data)
            3 -> {
                Diagnostics.log(Event.RESULT,"SYSTEM_ALERT_WINDOW=${Settings.canDrawOverlays(this)}")
                if (Settings.canDrawOverlays(this) && pendingOverlay.isNotEmpty()) selectControls(pendingOverlay)
                else message(tr("Нет разрешения поверх окон","Overlay permission not granted"))
                pendingOverlay = ""
            }
            4 -> {
                Updates.visit.enter()
                if (packageManager.canRequestPackageInstalls()) Updates.install(this)
                else message(tr("Установка не разрешена. APK сохранён.","Install permission denied. APK saved."))
            }
        }
    }

    private fun choices() {
        targetButton = button("") {
            val list = languages.sortedBy { languageName(it) }
            search(tr("Язык перевода","Target language"),list.map { languageName(it)+" · "+it },list.indexOf(target)) {
                save("target",list[it]); changed()
            }
        }
        voiceButton = button("") { chooseVoice() }
        modelButton = button("") {
            val m = models
            search(tr("Модель","Model"),m.items,m.items.indexOf(m.selected)) {
                store(m.copy(selected=m.items[it])); changed()
            }
        }
        updateChoices()
    }
    private fun changed() { updateChoices(); Control.live?.reconfigure() }
    private fun Button.choice(label: String, current: String, id: Int) {
        val caption = "$label\n$current"
        if (text.toString() == caption) return
        text = SpannableString(caption).apply {
            setSpan(android.text.style.RelativeSizeSpan(0.87f),0,label.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(android.text.style.ForegroundColorSpan(colors.muted),0,label.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        setTextColor(colors.ink)
        setLineSpacing(dp(2).toFloat(),1f)
        symbol(id,colors.accent)
        val arrow = getDrawable(R.drawable.ic_arrow)!!.mutate().apply { setTint(colors.muted) }
        setCompoundDrawablesRelativeWithIntrinsicBounds(compoundDrawablesRelative[0],null,arrow,null)
        contentDescription = "$label. $current"
    }

    private fun updateChoices() {
        targetButton.choice(tr("Язык перевода","Target language"),languageName(target),R.drawable.ic_language)
        voiceButton.choice(tr("Голос","Voice"),if (voiceId.isEmpty()) autoVoice else value("voiceName",voiceId),R.drawable.wave)
        modelButton.choice(tr("Модель","Model"),modelId,R.drawable.ic_model)
    }

    private fun search(titleText: String, options: List<String>, selected: Int,
                       searchable: Boolean = true, descriptions: List<String>? = null, choose: (Int)->Unit) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12),dp(12),dp(12),0)
        }
        val input = EditText(this).apply {
            hint = tr("Поиск","Search")
            setSingleLine()
            setHintTextColor(colors.muted)
            setTextColor(colors.ink)
            minHeight = dp(52)
            background = surface(colors.canvas,14,colors.edge)
            setPadding(dp(14),dp(8),dp(14),dp(8))
        }
        if (searchable) root.addView(input)
        val empty = TextView(this).apply {
            text = tr("Ничего не найдено","No matches")
            setTextColor(colors.muted)
            setPadding(dp(14),dp(16),dp(14),dp(16))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        root.addView(empty)
        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            divider = null
            dividerHeight = dp(3)
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
            emptyView = empty
        }
        val height = if (searchable) (resources.displayMetrics.heightPixels*0.5).toInt() else -2
        root.addView(list,LinearLayout.LayoutParams(-1,height).apply { topMargin = dp(10) })
        val dialog = AlertDialog.Builder(this).setTitle(titleText).setView(root)
            .setNegativeButton(android.R.string.cancel,null).create()
        fun filter(q: String) {
            val ids = options.indices.filter { options[it].contains(q.trim(),true) }
            list.clearChoices()
            list.adapter = object : BaseAdapter() {
                override fun getCount() = ids.size
                override fun getItem(position: Int) = options[ids[position]]
                override fun getItemId(position: Int) = ids[position].toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val chosen = ids[position] == selected
                    return ((convertView as? CheckedTextView) ?: CheckedTextView(this@MainActivity)).apply {
                        text = getItem(position)
                        contentDescription = descriptions?.get(ids[position])
                        textSize = 16f
                        gravity = Gravity.CENTER_VERTICAL
                        minHeight = dp(54)
                        isChecked = chosen
                        checkMarkDrawable = if (chosen) getDrawable(R.drawable.ic_check)!!.mutate().apply { setTint(colors.accent) } else null
                        setPadding(dp(14),dp(10),dp(14),dp(10))
                        background = if (chosen) surface(colors.tint,14) else null
                        setTextColor(if (chosen) colors.accent else colors.ink)
                    }
                }
            }
            val pos = ids.indexOf(selected)
            if (pos >= 0) {
                list.setItemChecked(pos,true)
                if (q.isBlank()) list.setSelection(pos)
            }
            list.setOnItemClickListener { _,_,i,_ -> dialog.dismiss(); choose(ids[i]) }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) { filter(s.toString()) }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        filter("")
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
    }
    private fun chooseVoice() {
        val voices = catalog ?: return loadVoices(true)
        voiceDialog?.dismiss()
        voiceDialog = VoiceDialog(this,voices) { item ->
            prefs.edit().putString("voice",item.id).putString("voiceName",item.name).apply()
            changed()
        }.also { it.show() }
    }

    private fun loadVoices(open: Boolean) {
        if (checking) return
        checking = true
        val file = File(filesDir,"prebuilt-voices.json")
        val legacy = value("voices")
        if (!open || !file.exists()) message(tr("Загрузка голосов…","Loading voices…"))
        thread(name="VoiceCatalog") {
            val result = runCatching {
                if (open && file.exists()) {
                    val cached = runCatching { Voice.parse(JSONArray(file.readText())) }.getOrNull()
                    if (!cached.isNullOrEmpty()) return@runCatching cached
                }
                val key = Vault.read(this)
                if (key.isEmpty()) throw GoogleLive.HttpError(401)
                val voices = GoogleLive.voices(key)
                runCatching {
                    val temp = File.createTempFile("voices",".tmp",filesDir)
                    try {
                        temp.writeText(Voice.encode(voices))
                        check(temp.renameTo(file))
                        prefs.edit().remove("voices").apply()
                    } finally { temp.delete() }
                }.onFailure { Diagnostics.log(Event.API,"voices cache write") }
                voices
            }
            runOnUiThread {
                checking = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                result.onSuccess { voices ->
                    catalog = voices
                    voices.firstOrNull { it.id == voiceId }?.let { save("voiceName",it.name) }
                    if (page == "home" || page == "settings") updateChoices()
                    if (open) chooseVoice() else message(tr("Голосов загружено","Voices loaded")+" · "+voices.size)
                }.onFailure {
                    val code = (it as? GoogleLive.HttpError)?.code
                    Diagnostics.log(Event.API,"voices HTTP=$code",it)
                    message(when (code) {
                        400,401,403 -> describe(State.KEY)
                        429 -> tr("Лимит запросов исчерпан. Повторите позже.","Rate limit reached. Try again later.")
                        else -> tr("Не удалось загрузить голоса. Проверьте сеть","Cannot load voices. Check your network")
                    })
                    if (open && legacy.isNotBlank()) {
                        catalog = legacy.lines().filter { id -> id.isNotBlank() }.map { id -> Voice(id) }
                        chooseVoice()
                        catalog = null
                    }
                }
            }
        }
    }

    private fun speedSettings() {
        val title = tr("Скорость озвучки","Translation playback speed")
        val options = speechSpeeds.map { "${it}x" }
        val spoken = speechSpeeds.map {
            val multiplier = it.toString().removeSuffix(".0")
            if (it == 1f) tr("Обычная скорость","Normal speed")
            else tr("В ${multiplier.replace('.',',')} раза быстрее","$multiplier times normal speed")
        }
        lateinit var selector: Button
        fun showSpeed(i: Int) {
            selector.choice(title,options[i],R.drawable.wave)
            if (Build.VERSION.SDK_INT >= 30) {
                selector.contentDescription = title
                selector.stateDescription = spoken[i]
            } else selector.contentDescription = "$title. ${spoken[i]}"
        }
        selector = button("") {
            search(title,options,speechSpeeds.indexOf(speechSpeed),false,spoken) { i ->
                prefs.edit().putFloat("speechSpeed",speechSpeeds[i]).apply()
                showSpeed(i)
            }
        }
        showSpeed(speechSpeeds.indexOf(speechSpeed))
        toggle(tr("Автоускорение при отставании","Speed up automatically when behind"),"autoSpeed",true)
        line(tr("Если перевод отстаёт от быстрой речи или видео на скорости 1,5x в YouTube, озвучка плавно ускоряется, а затем возвращается к выбранной скорости.",
            "If the translation falls behind fast speech or a video playing at 1.5x on YouTube, playback gradually speeds up and then returns to your chosen speed."))
    }

    private fun settings() {
        line(tr("Оформление","Appearance"),20,true)
        val themes = listOf("system","light","dark")
        val themeNames = listOf(tr("Системная","System"),tr("Светлая","Light"),tr("Тёмная","Dark"))
        val themeTitle = tr("Тема","Theme")
        val currentTheme = themes.indexOf(value("theme","system")).coerceAtLeast(0)
        themeButton = button("") {
            search(themeTitle,themeNames,currentTheme,false) { i ->
                if (i != currentTheme) {
                    restoreThemeFocus = getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
                    save("theme",themes[i])
                    Control.live?.refresh()
                    recreate()
                }
            }
        }.apply { choice(themeTitle,themeNames[currentTheme],R.drawable.ic_theme) }
        val langs = listOf("","ru","en")
        val titles = listOf(tr("Системный","System"),"Русский","English")
        val uiTitle = tr("Язык интерфейса","Interface language")
        val uiIndex = langs.indexOf(value("ui")).coerceAtLeast(0)
        button("") {
            search(uiTitle,titles,uiIndex,false) { i ->
                save("ui",langs[i])
                Control.live?.refresh()
                recreate()
            }
        }.choice(uiTitle,titles[uiIndex],R.drawable.ic_language)
        line("Google AI Studio",20,true)
        val keyState = line(if (value("secret").isEmpty()) describe(State.KEY) else tr("Ключ сохранён","Key saved")).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        button(tr("Ввести или заменить API-ключ","Enter or replace API key")) {
            val field = EditText(this).apply {
                minHeight = dp(56)
                setPadding(dp(24),dp(12),dp(24),dp(12))
                hint = "API key"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            val d = AlertDialog.Builder(this).setTitle("Google AI Studio").setView(field)
                .setPositiveButton(tr("Сохранить","Save")) { _,_ ->
                    val key = field.text.toString().trim()
                    field.text.clear()
                    runCatching { require(key.isNotBlank()); Vault.write(this,key) }.onSuccess {
                        keyState.text = tr("Ключ сохранён","Key saved")
                        Control.live?.reconfigure()
                        if (!Control.running) Control.update(this,State.STOPPED)
                    }.onFailure { Diagnostics.log(Event.LAUNCH,"Vault",it); keyState.text = describe(State.KEY) }
                }.setNeutralButton(tr("Удалить ключ","Delete key")) { _,_ ->
                    Control.live?.stop()
                    Vault.write(this,"")
                    keyState.text = describe(State.KEY)
                }.setNegativeButton(android.R.string.cancel,null).create()
            d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            d.show()
        }
        button(tr("Проверить API-ключ","Check API key")) {
            val key = Vault.read(this)
            if (key.isBlank()) keyState.text = describe(State.KEY)
            else {
                keyState.text = tr("Проверка…","Checking…")
                checkLive(key) { result -> if (!isDestroyed && key == Vault.read(this)) keyState.text = result }
            }
        }
        line(tr("Перевод","Translation"),20,true)
        choices()
        button(tr("Добавить модель","Add model")) { editModel(null) }
        button(tr("Изменить выбранную модель","Edit selected model")) { editModel(modelId) }
        button(tr("Удалить выбранную модель","Delete selected model")) {
            val m = models
            if (m.items.size == 1) message(tr("Оставьте хотя бы одну модель","Keep at least one model"))
            else AlertDialog.Builder(this).setTitle(m.selected)
                .setPositiveButton(tr("Удалить","Delete")) { _,_ -> store(m.change(m.selected,null)); changed() }
                .setNegativeButton(android.R.string.cancel,null).show()
        }
        button(tr("Обновить список голосов","Refresh voice list")) { loadVoices(false) }
        toggle(tr("Озвучивать речь на выбранном языке","Echo speech already in target language"),"echo") { changed() }
        line(tr("Звук","Audio"),20,true)
        speedSettings()
        toggle(tr("Сбрасывать прошлый перевод при паузе/смене аудио",
            "Reset previous translation after a pause or audio change"),"autoReset",true)
        line(tr("При новой речи после 2,4 секунды полной тишины старый перевод прервётся.",
            "New speech after 2.4 seconds of digital silence stops the previous translation."))
        toggle(tr("Приглушать оригинал во время перевода","Lower original audio during translation"),"duck",true)
        line(tr("Если видео встаёт на паузу, выключите приглушение.","If playback pauses, disable volume lowering."))
        val label = tr("Громкость перевода","Translation volume")
        val volumeText = line("$label · $volume%").apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        add(SeekBar(this).apply {
            minimumHeight = dp(52)
            contentDescription = label
            max = 200
            progress = this@MainActivity.volume
            if (Build.VERSION.SDK_INT>=30) stateDescription = "$progress%"
            else contentDescription = "$label · $progress%"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, p: Int, user: Boolean) {
                    prefs.edit().putInt("volume",p).apply()
                    volumeText.text = "$label · $p%"
                    if (Build.VERSION.SDK_INT>=30) bar.stateDescription = "$p%" else bar.contentDescription = volumeText.text
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        })
        line(tr("Управление","Controls"),20,true)
        val names = listOf(tr("Панель уведомлений","Notification panel"),tr("Плавающая кнопка","Floating control"),tr("Оба варианта","Both"))
        val modes = listOf("panel","float","both")
        val controlTitle = tr("Способ управления","Control mode")
        button("") {
            search(controlTitle,names,modes.indexOf(controls),false) { i ->
                if (i != 0 && !Settings.canDrawOverlays(this)) {
                    Diagnostics.log(Event.ACCESS,"SYSTEM_ALERT_WINDOW")
                    pendingOverlay = modes[i]
                    startActivityForResult(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:$packageName")),3)
                } else selectControls(modes[i])
            }
        }.choice(controlTitle,names[modes.indexOf(controls)],R.drawable.ic_sliders)
        toggle(tr("Оставлять уведомление после остановки","Keep notification when stopped"),"persistent",true) { Control.idle(this) }
        line(tr("При захвате Android требует уведомление. Долгое нажатие переносит плавающую кнопку на другой край.",
            "Android requires a notification during capture. Long press a floating control to switch sides."))
        button(tr("Разрешения уведомлений","Notification permissions")) {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,packageName))
        }
        card()
        button(tr("Диагностика","Diagnostics")) { navigate("diagnostics") }
        button(tr("Обновления приложения","App updates")) { navigate("updates") }
    }
    private fun selectControls(mode: String) {
        save("controls",mode)
        Control.live?.refresh() ?: Control.idle(this)
        navigate("settings")
    }
    private fun editModel(old: String?) {
        val field = EditText(this).apply {
            minHeight = dp(56)
            setPadding(dp(24),dp(12),dp(24),dp(12))
            hint = tr("ID модели","Model ID")
            setSingleLine()
            setText(old.orEmpty())
        }
        AlertDialog.Builder(this).setTitle(tr("Модель","Model")).setView(field)
            .setPositiveButton(tr("Сохранить","Save")) { _,_ ->
                runCatching { models.change(old,field.text.toString()) }
                    .onSuccess { store(it); changed() }
                    .onFailure { message(tr("Неверный или повторяющийся ID","Invalid or duplicate ID")) }
            }.setNegativeButton(android.R.string.cancel,null).show()
    }
    private fun checkLive(key: String, result: (String)->Unit) {
        val handler = Handler(Looper.getMainLooper())
        val setup = GoogleLive.setup(modelId,target,prefs.getBoolean("echo",false),voiceId)
        val done = java.util.concurrent.atomic.AtomicBoolean()
        fun finish(ws: okhttp3.WebSocket, text: String) {
            if (done.compareAndSet(false,true)) {
                handler.removeCallbacksAndMessages(null)
                ws.cancel()
                handler.post { result(text) }
            }
        }
        val error = tr("Сбой подключения к Gemini","Gemini connection failed")
        fun failure(code: Int, detail: String): String = when (val kind = failureKind(code,detail)) {
            State.RETRY,State.WAITING -> error
            State.QUOTA -> tr("Лимит запросов исчерпан","Rate limit reached")
            else -> describe(kind)
        }
        val ws = GoogleLive.http.newWebSocket(GoogleLive.request(key),object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) { webSocket.send(setup) }
            override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) = onMessage(webSocket,bytes.utf8())
            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                val response = runCatching { org.json.JSONObject(text) }.onFailure { Diagnostics.log(Event.API,"check",it) }.getOrNull() ?: return
                if (response.has("setupComplete")) finish(webSocket,tr("Ключ и модель приняты Gemini","Gemini accepted the key and model"))
                response.optJSONObject("error")?.let { finish(webSocket,failure(it.optInt("code"),it.toString())) }
            }
            override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) = finish(webSocket,failure(code,reason))
            override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                if (!done.get()) Diagnostics.log(Event.NETWORK,"check HTTP=${response?.code}",t)
                finish(webSocket,if (response?.code == 400) describe(State.KEY) else failure(response?.code ?: 0,""))
            }
        })
        handler.postDelayed({ finish(ws,error) },18000)
    }

    private var refreshLog: (() -> Unit)? = null
    private var reportStatus: TextView? = null
    private val logHandler = Handler(Looper.getMainLooper())
    private val logTick = object : Runnable {
        override fun run() {
            refreshLog?.invoke() ?: return
            logHandler.postDelayed(this,2500)
        }
    }
    private fun reportResult(result: String) {
        val label = reportStatus
        if (label == null || isDestroyed || isFinishing || label.text == result) message(result)
        else label.text = result
    }
    private fun reportFailed(t: Throwable) {
        Diagnostics.log(Event.IO,"report",t)
        reportResult(tr("Не удалось подготовить файл диагностики","Could not prepare the diagnostic file"))
    }
    private fun exportReport(uri: Uri?) {
        reportResult(tr("Подготовка отчёта…","Preparing report…"))
        Diagnostics.export(uri) { result ->
            runOnUiThread {
                result.onSuccess { file ->
                    if (uri != null) reportResult(tr("Файл диагностики сохранён","Diagnostic file saved"))
                    else if (!isDestroyed && !isFinishing) runCatching {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM,file)
                            clipData = ClipData.newRawUri("Diagnostics",file)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(send,tr("Поделиться файлом диагностики","Share diagnostic file")))
                        reportStatus?.text = ""
                    }.onFailure(::reportFailed)
                }.onFailure { reportFailed(it) }
            }
        }
    }
    private fun diagnostics() {
        card()
        toggle(tr("Запись диагностики","Record diagnostics"),"diagnostics",true) {
            Diagnostics.enabled = prefs.getBoolean("diagnostics",true)
            refreshLog?.invoke()
        }
        val stats = line("")
        line(tr("Журнал хранится на устройстве, до 2 МБ. Отчёт содержит параметры устройства и звука без записи речи и ключа.",
            "Up to 2 MB are kept on this device. Reports include device and audio settings without speech recordings or the key."),14)
        card()
        button(tr("Сохранить файл диагностики","Save diagnostic file"),true) {
            runCatching {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE,Diagnostics.filename())
                },6)
            }.onFailure(::reportFailed)
        }
        button(tr("Поделиться файлом диагностики","Share diagnostic file")) { exportReport(null) }
        val clearLabel = tr("Очистить диагностику","Clear diagnostics")
        button(clearLabel) {
            AlertDialog.Builder(this).setTitle(clearLabel)
                .setMessage(tr("Удалить все события и временный файл? Сохранённые вами копии останутся.",
                    "Delete all events and the temporary report? Copies you saved will remain."))
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(tr("Очистить","Clear")) { _,_ ->
                    Diagnostics.clear { ok -> runOnUiThread {
                        refreshLog?.invoke()
                        reportResult(if (ok) tr("Диагностика очищена","Diagnostics cleared")
                            else tr("Не удалось очистить журнал","Could not clear the log"))
                    } }
                }.show()
        }.setTextColor(colors.danger)
        reportStatus = line("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        line(tr("Последние события","Recent events"),20,true)
        var shown = 5
        val rows = mutableListOf<TextView>()
        var history = emptyList<Entry>()
        lateinit var more: Button
        fun renderHistory() {
            val items = history.take(shown)
            while (rows.size < maxOf(1,items.size)) rows.add(line("",14))
            rows.forEachIndexed { i, row ->
                val item = items.getOrNull(i)
                row.visibility = if (item != null || i == 0) View.VISIBLE else View.GONE
                if (row.visibility == View.VISIBLE) {
                    row.update(item?.render(ru,true) ?: tr("Событий пока нет","No events yet"))
                    row.setTextColor(if (item?.event?.error == true) colors.danger else colors.muted)
                }
            }
            more.visibility = if (history.size>5) View.VISIBLE else View.GONE
            more.update(if (shown == 5) tr("Показать все последние события","Show all recent events")
                else tr("Показать только пять","Show only five"))
        }
        more = button("") { shown = if (shown == 5) 40 else 5; renderHistory() }
        val list = column
        var reading = false
        refreshLog = {
            if (!reading) {
                reading = true
                Diagnostics.stats { log -> runOnUiThread {
                    reading = false
                    if (page != "diagnostics" || list !== column || isDestroyed) return@runOnUiThread
                    val state = when {
                        Diagnostics.fault || log == null -> tr("Ошибка журнала","Log unavailable")
                        Diagnostics.enabled -> tr("Запись включена","Recording on")
                        else -> tr("Запись выключена","Recording off")
                    }
                    if (log == null) stats.update(state) else {
                        val last = log.recent.firstOrNull()?.time ?: "—"
                        stats.update("$state · ${sizeText(log.bytes,ru)}\n" +
                            tr("Событий ${log.count} · Ошибок ${log.errors}\nПоследняя запись $last",
                                "Events ${log.count} · Errors ${log.errors}\nLast entry $last"))
                        if (rows.isEmpty() || log.recent != history) {
                            history = log.recent
                            renderHistory()
                        }
                    }
                } }
            }
        }
        logTick.run()
    }

    private fun updateScreen() {
        toggle(tr("Автоматически проверять обновления","Automatically check for updates"),AUTO_CHECK) {
            updateUi.automaticChanged()
        }
        line(tr("При входе и раз в минуту, пока Live Переводчик открыт. Уже найденная новая версия показывается сразу.",
            "On entry and every minute while Live Translator is open. Previously found updates appear immediately."))
        button(tr("Уведомления фоновой загрузки","Background download notifications")) { updateUi.notificationSettings() }
        card()
        val check = button(tr("Проверить обновления","Check for updates")) { Updates.check(this) }
        line(tr("Узнать, опубликована ли новая версия Live Переводчика","Find out if a new version of Live Translator is available"))
        val saved = button(tr("Установить скачанное обновление","Install downloaded update")) { updateUi.installSaved() }
        line(tr("Повторить установку проверенного APK из $UPDATE_FOLDER","Retry installing the verified APK from $UPDATE_FOLDER"))
        button(tr("Открыть папку обновлений","Open updates folder")) { UpdateFiles.open(this) }
        line(tr("$UPDATE_FOLDER. APK остаются после установки. Их можно удалить самостоятельно.",
            "$UPDATE_FOLDER. APK files remain after installation. You can delete them yourself."))
        card()
        line(tr("Установленная версия","Installed version")+" · "+BuildConfig.VERSION_NAME,17).setTextColor(colors.ink)
        line(tr("Обновления скачиваются только с вашего согласия","Updates are downloaded only with your consent"))
        val status = line("")
        updateRender = {
            check.isEnabled = !Updates.busy || Updates.checking
            saved.isEnabled = check.isEnabled && Updates.active == null
            val installing = Updates.busy && !Updates.checking && Updates.window == UpdateWindow.NONE
            status.visibility = if (installing) View.VISIBLE else View.GONE
            if (installing) status.update(Updates.status)
        }
        updateRender?.invoke()
    }
}
