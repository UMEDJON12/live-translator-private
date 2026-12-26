package com.umedjon.livetranslator

import org.json.JSONArray
import org.json.JSONObject

internal data class Voice(
    val id: String,
    val name: String = id,
    val gender: String = "",
    val pitch: String = "",
    val accent: String = "",
    val description: String = ""
) {
    private fun genderLabel(ru: Boolean) = when (gender) {
        "male" -> if (ru) "Мужской" else "Male"
        "female" -> if (ru) "Женский" else "Female"
        "neutral" -> if (ru) "Нейтральный" else "Neutral"
        else -> ""
    }

    fun details(ru: Boolean): String {
        val tone = when (pitch) {
            "low" -> if (ru) "Низкий тон" else "Low pitch"
            "medium" -> if (ru) "Средний тон" else "Medium pitch"
            "high" -> if (ru) "Высокий тон" else "High pitch"
            else -> ""
        }
        val summary = if (description.length > 150) description.take(147)+"…" else description
        return listOf(genderLabel(ru),tone,accent,summary).filter { it.isNotBlank() }.joinToString(" · ")
    }

    fun matches(query: String): Boolean {
        if (query.isEmpty()) return true
        // "male" must not match "female" as a substring.
        val term = query.lowercase()
        if (term in genders) return gender == term || genderLabel(true).equals(term,true)
        return name.contains(term,true) || id.contains(term,true) || accent.contains(term,true) ||
            description.contains(term,true) || gender.startsWith(term,true) || genderLabel(true).startsWith(term,true)
    }

    companion object {
        private val genders = setOf("male","female","neutral","мужской","женский","нейтральный")

        fun parse(items: JSONArray?): List<Voice> = buildList {
            if (items == null) return@buildList
            for (i in 0 until items.length()) {
                val v = items.optJSONObject(i) ?: continue
                fun field(key: String) = (v.opt(key) as? String)?.trim().orEmpty()
                if (!field("type").ifEmpty { "prebuilt" }.equals("prebuilt",true)) continue
                val id = field("id").ifEmpty { field("name").substringAfterLast('/') }
                if (id.isBlank()) continue
                val name = field("display_name").ifEmpty { field("displayName") }.ifEmpty { id }
                add(Voice(id,name,field("gender").lowercase(),field("pitch").lowercase(),
                    field("accent"),field("description")))
            }
        }

        fun encode(items: List<Voice>): String = JSONArray().apply {
            for (v in items) put(JSONObject().put("id",v.id).put("display_name",v.name)
                .put("gender",v.gender).put("pitch",v.pitch).put("accent",v.accent)
                .put("description",v.description))
        }.toString()
    }
}
