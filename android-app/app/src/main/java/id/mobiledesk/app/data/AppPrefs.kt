package id.mobiledesk.app.data

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("mobile_desk_prefs", Context.MODE_PRIVATE)

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (existing != null && DEVICE_ID_RE.matches(existing)) return existing
        val generated = Random.nextInt(100_000_000, 1_000_000_000).toString()
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun getDeviceName(): String {
        val saved = prefs.getString(KEY_DEVICE_NAME, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return Build.MODEL.ifBlank { "Android" }.take(32)
    }

    fun setDeviceName(name: String) {
        prefs.edit().putString(KEY_DEVICE_NAME, name.trim().take(32)).apply()
    }

    fun getServerUrl(): String {
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)
            ?.trim()
            ?.trimEnd('/')
            .orEmpty()
            .ifEmpty { DEFAULT_SERVER_URL }
    }

    fun setServerUrl(url: String) {
        prefs.edit().putString(KEY_SERVER_URL, url.trim().trimEnd('/')).apply()
    }

    fun getQualityPreset(): QualityPreset {
        val raw = prefs.getString(KEY_QUALITY, QualityPreset.BALANCED.name)
        return QualityPreset.entries.firstOrNull { it.name == raw } ?: QualityPreset.BALANCED
    }

    fun setQualityPreset(preset: QualityPreset) {
        prefs.edit().putString(KEY_QUALITY, preset.name).apply()
    }

    fun isAudioEnabled(): Boolean = prefs.getBoolean(KEY_AUDIO_ENABLED, true)

    fun setAudioEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUDIO_ENABLED, enabled).apply()
    }

    fun getThemeMode(): ThemeMode {
        val raw = prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name)
        return ThemeMode.entries.firstOrNull { it.name == raw } ?: ThemeMode.SYSTEM
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun getRecentDevices(): List<RecentDevice> {
        val raw = prefs.getString(KEY_RECENT_DEVICES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (!DEVICE_ID_RE.matches(id)) continue
                    add(
                        RecentDevice(
                            id = id,
                            name = obj.optString("name").ifBlank { "Android" },
                            lastConnectedAt = obj.optLong("lastConnectedAt", 0L),
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveRecentDevice(id: String, name: String): List<RecentDevice> {
        if (!DEVICE_ID_RE.matches(id)) return getRecentDevices()
        val cleanName = name.trim().ifBlank { "Android" }.take(32)
        val next = (listOf(RecentDevice(id, cleanName, System.currentTimeMillis())) +
            getRecentDevices().filterNot { it.id == id }).take(MAX_RECENT_DEVICES)
        writeRecentDevices(next)
        return next
    }

    fun removeRecentDevice(id: String): List<RecentDevice> {
        val next = getRecentDevices().filterNot { it.id == id }
        writeRecentDevices(next)
        return next
    }

    private fun writeRecentDevices(list: List<RecentDevice>) {
        val arr = JSONArray()
        list.forEach { item ->
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("lastConnectedAt", item.lastConnectedAt),
            )
        }
        prefs.edit().putString(KEY_RECENT_DEVICES, arr.toString()).apply()
    }

    companion object {
        private val DEVICE_ID_RE = Regex("^\\d{9}$")
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_QUALITY = "quality_preset"
        private const val KEY_AUDIO_ENABLED = "audio_enabled"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_RECENT_DEVICES = "recent_devices"
        private const val MAX_RECENT_DEVICES = 10

        // Updated immediately once wrangler deploy outputs the live workers.dev URL.
        const val DEFAULT_SERVER_URL = "https://mobile-desk-signaling.adistian59.workers.dev"
    }
}
