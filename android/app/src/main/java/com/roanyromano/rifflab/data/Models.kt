package com.roanyromano.rifflab.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

val AppJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

@Serializable
data class Stem(
    val name: String,
    val label: String,
    val file: String,
    val group: String,                 // "guitar" | "guitar_part" | "other"
    val energy_share: Double? = null,
)

@Serializable
data class Effect(
    val effect: String,
    val detected: Boolean? = null,     // null = non determinabile
    val label: String? = null,
    val confidence: Double = 0.0,
    val params: JsonObject = JsonObject(emptyMap()),
    val description: String = "",
)

@Serializable
data class ChainItem(val blocco: String, val impostazioni: String)

@Serializable
data class TuningRef(val a4_hz: Double = 440.0, val offset_cent: Double = 0.0)

@Serializable
data class EffectsReport(
    val effects: List<Effect> = emptyList(),
    val chain: List<ChainItem> = emptyList(),
    val tuning_reference: TuningRef? = null,
    val silent: Boolean = false,
)

@Serializable
data class StatusOnly(val status: String = "")

@Serializable
data class Job(
    val id: String,
    val title: String = "Brano",
    val status: String = "queued",
    val stage: String = "",
    val progress: Double = 0.0,
    val duration_s: Double = 0.0,
    val tempo: Double? = null,
    val key: String? = null,
    val guitar_split: Boolean = false,
    val stems: List<Stem> = emptyList(),
    val effects: Map<String, EffectsReport> = emptyMap(),
    val transcriptions: Map<String, StatusOnly> = emptyMap(),
    val error: String? = null,
)

@Serializable
data class Transcription(
    val status: String = "running",
    val stem: String? = null,
    val instrument: String? = null,
    val tempo: Double? = null,
    val tuning: List<String>? = null,
    val n_notes: Int = 0,
    val alphatex: String = "",
    val ascii_tab: String = "",
    val midi_file: String? = null,
    val error: String? = null,
)

@Serializable
data class CreatedJob(val job_id: String)

@Serializable
data class MixResult(val file: String)

@Serializable
data class RecentSong(val id: String, val title: String)

/** Rende leggibile un valore di parametro (numeri, stringhe, oggetti annidati). */
fun JsonElement.pretty(): String = when (this) {
    is JsonPrimitive -> if (isString) content else content
    is JsonObject -> entries.joinToString(" · ") { (k, v) -> "${k.replace('_', ' ')} ${v.pretty()}" }
    else -> toString()
}
