package com.umedjon.livetranslator

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*

internal class VoiceDialog(
    private val host: Activity,
    catalog: List<Voice>,
    private val select: (Voice) -> Unit
) {
    private val colors = Palette(host.darkMode)
    private val russian = host.ru
    private val selected = host.voiceId
    private val auto = Voice("",host.autoVoice,description = host.tr(
        "В шумных сценах и быстрых диалогах модель может путать пол голоса. Для постоянной озвучки выберите голос из списка.",
        "In noisy scenes and rapid dialogue, the model may misidentify a speaker’s gender. Choose a voice for consistent narration."))
    private val voices = listOf(auto) + catalog
    private val list = ListView(host)
    private val error = TextView(host)
    private val preview = VoicePreview(host,::refresh)
    private lateinit var dialog: AlertDialog

    private inner class Row : LinearLayout(host) {
        val choice = RadioButton(host)
        val play = Button(host)
        lateinit var voice: Voice

        init {
            orientation = VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            choice.apply {
                textSize = 16f
                minHeight = host.dp(54)
                setPadding(host.dp(6),host.dp(12),host.dp(10),host.dp(12))
                setOnClickListener {
                    dismiss()
                    select(voice)
                }
            }
            addView(choice,LinearLayout.LayoutParams(-1,-2))
            play.skin(colors.accent,colors.tint,true)
            play.setOnClickListener { preview.toggle(voice) }
            addView(play,LinearLayout.LayoutParams(-1,-2).apply {
                marginStart = host.dp(10)
                marginEnd = host.dp(10)
                bottomMargin = host.dp(10)
            })
        }

        fun bind(item: Voice) {
            voice = item
            val checked = item.id == selected
            background = host.surface(colors.card,14,if (checked) colors.accent else colors.edge)
            choice.isChecked = checked
            choice.setTextColor(if (checked) colors.accent else colors.ink)
            val details = item.details(russian)
            choice.text = listOf(item.name,details).filter { it.isNotBlank() }.joinToString("\n")
            choice.contentDescription = listOf(item.name,details).filter { it.isNotBlank() }.joinToString(". ")
            play.visibility = if (item.id.isEmpty()) GONE else VISIBLE
            updateAction()
        }

        fun updateAction() {
            if (voice.id.isEmpty()) return
            val active = preview.id == voice.id
            val name = voice.name
            val label = if (active) host.tr("Стоп","Stop") else host.tr("Воспроизвести","Play")
            val spoken = when {
                !active -> host.tr("Воспроизвести пример голоса $name","Play voice preview for $name")
                preview.loading -> host.tr("Загрузка примера голоса $name. Отменить загрузку",
                    "Loading voice preview for $name. Cancel download")
                else -> host.tr("Остановить воспроизведение голоса $name","Stop voice preview for $name")
            }
            if (play.text.toString() != label) play.text = label
            if (play.contentDescription != spoken) play.contentDescription = spoken
        }
    }

    private fun refresh(message: String?) {
        // Keep the accessibility focus on the same button during state changes.
        for (i in 0 until list.childCount) (list.getChildAt(i) as? Row)?.updateAction()
        error.visibility = if (message == null) View.GONE else View.VISIBLE
        error.text = message
    }

    fun show() = with(host) {
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12),dp(8),dp(12),0)
        }
        val input = EditText(host).apply {
            hint = tr("Имя, пол или описание","Name, gender or description")
            setSingleLine()
            minHeight = dp(52)
            setTextColor(colors.ink)
            setHintTextColor(colors.muted)
            setPadding(dp(12),dp(8),dp(12),dp(8))
            background = surface(colors.canvas,14,colors.edge)
        }
        root.addView(input)
        error.apply {
            setTextColor(colors.danger)
            setPadding(dp(8),dp(6),dp(8),dp(6))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = View.GONE
        }
        root.addView(error)
        val empty = TextView(host).apply {
            text = tr("Ничего не найдено","No matches")
            setTextColor(colors.muted)
            setPadding(dp(8),dp(10),dp(8),dp(10))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(empty)
        list.setItemsCanFocus(true)
        list.divider = null
        list.dividerHeight = dp(8)
        list.emptyView = empty
        root.addView(list,LinearLayout.LayoutParams(-1,(resources.displayMetrics.heightPixels*0.54).toInt())
            .apply { topMargin = dp(8) })
        var visible = voices
        val adapter = object : BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(position: Int) = visible[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                ((convertView as? Row) ?: Row()).apply { bind(getItem(position)) }
        }
        list.adapter = adapter
        list.setSelection(voices.indexOfFirst { it.id == selected }.coerceAtLeast(0))
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s.toString().trim()
                visible = if (q.isEmpty()) voices else voices.filter { it.matches(q) }
                if (visible.none { it.id == preview.id }) preview.stop()
                adapter.notifyDataSetChanged()
                list.setSelection(0)
            }
        })
        dialog = AlertDialog.Builder(host).setTitle(tr("Голос перевода","Translation voice"))
            .setView(root).setNegativeButton(android.R.string.cancel,null).create()
        dialog.setOnDismissListener { preview.stop() }
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
    }

    fun stop() = preview.stop()

    fun dismiss() {
        stop()
        dialog.dismiss()
    }
}
