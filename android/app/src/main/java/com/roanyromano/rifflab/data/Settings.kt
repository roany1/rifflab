package com.roanyromano.rifflab.data

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer

/** Impostazioni persistenti: indirizzo del server, API key, brani recenti. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("rifflab", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server", "http://192.168.1.20:8000")!!
        set(v) = prefs.edit().putString("server", v.trim().trimEnd('/')).apply()

    var apiKey: String
        get() = prefs.getString("api_key", "")!!
        set(v) = prefs.edit().putString("api_key", v.trim()).apply()

    var recent: List<RecentSong>
        get() = runCatching {
            AppJson.decodeFromString(ListSerializer(RecentSong.serializer()), prefs.getString("recent", "[]")!!)
        }.getOrDefault(emptyList())
        set(v) = prefs.edit()
            .putString("recent", AppJson.encodeToString(ListSerializer(RecentSong.serializer()), v.take(15)))
            .apply()

    fun remember(song: RecentSong) {
        recent = listOf(song) + recent.filterNot { it.id == song.id }
    }
}
