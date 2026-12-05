package com.tdh3.sdr.data

import android.content.Context
import com.tdh3.sdr.protocol.Modulation
import com.tdh3.sdr.protocol.SavedChannel
import org.json.JSONArray
import org.json.JSONObject

class ChannelStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<SavedChannel> {
        val raw = prefs.getString(KEY_CHANNELS, null) ?: return DEFAULT_CHANNELS
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        SavedChannel(
                            id = obj.getLong("id"),
                            name = obj.getString("name"),
                            freqHz = obj.getLong("freqHz"),
                            modulation = Modulation.fromCode(obj.optInt("mod", 0)),
                            notes = obj.optString("notes", "")
                        )
                    )
                }
            }
        }.getOrDefault(DEFAULT_CHANNELS)
    }

    fun save(channels: List<SavedChannel>) {
        val arr = JSONArray()
        channels.forEach { ch ->
            arr.put(
                JSONObject().apply {
                    put("id", ch.id)
                    put("name", ch.name)
                    put("freqHz", ch.freqHz)
                    put("mod", ch.modulation.code.toInt() and 0xFF)
                    put("notes", ch.notes)
                }
            )
        }
        prefs.edit().putString(KEY_CHANNELS, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "tdh3_sdr_channels"
        private const val KEY_CHANNELS = "saved_channels_json"

        val DEFAULT_CHANNELS = listOf(
            SavedChannel(1L, "Llamada 2m", 146_520_000L, Modulation.FM, "Simplex VHF"),
            SavedChannel(2L, "Emergencia Aérea", 121_500_000L, Modulation.AM, "Banda Aérea"),
            SavedChannel(3L, "HF 17m RX", 18_100_000L, Modulation.AM, "Solo RX"),
            SavedChannel(4L, "UHF 70cm", 435_000_000L, Modulation.FM, "Satélite / Simplex"),
            SavedChannel(5L, "GMRS Ch15", 462_625_000L, Modulation.FM, "UHF")
        )
    }
}
