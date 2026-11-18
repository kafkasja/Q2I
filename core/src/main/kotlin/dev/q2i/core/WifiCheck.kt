package dev.q2i.core

import java.time.LocalDateTime
import java.time.ZoneId

/** The current connection, from WifiManager (no SSID or BSSID: Q2I never needs them). */
data class WifiNow(
    val connected: Boolean,
    val frequencyMhz: Int? = null,
    val rssiDbm: Int? = null,
    val linkMbps: Int? = null,
    /** ScanResult.WIFI_STANDARD_*: 1 legacy, 4 Wi-Fi 4 (n), 5 Wi-Fi 5 (ac), 6 Wi-Fi 6 (ax), 8 Wi-Fi 7 (be). */
    val standard: Int? = null,
)

enum class WifiBand { GHZ_2_4, GHZ_5, GHZ_6 }

/** One StaEventList entry from `dumpsys wifi`. */
data class WifiEvent(val epochS: Long, val type: String, val screenOn: Boolean)

enum class WifiVerdict { GOOD, OK, POOR, OFFLINE }

data class WifiReport(
    val now: WifiNow,
    val band: WifiBand?,
    val standardName: String?,
    /** Disconnects while the headset was awake in the last 24 h; null when the event log couldn't be read. */
    val disconnects24h: Int?,
    /** Per day over the whole event log (at least one day), null when unreadable. */
    val disconnectsPerDay: Double?,
    val verdict: WifiVerdict,
    val headline: String,
    val advice: List<String>,
)

object WifiCheck {
    fun band(mhz: Int?): WifiBand? = when (mhz) {
        null -> null
        in 2400..2500 -> WifiBand.GHZ_2_4
        in 4900..5900 -> WifiBand.GHZ_5
        in 5925..7125 -> WifiBand.GHZ_6
        else -> null
    }

    fun bandName(b: WifiBand) = when (b) {
        WifiBand.GHZ_2_4 -> "2.4 GHz"
        WifiBand.GHZ_5 -> "5 GHz"
        WifiBand.GHZ_6 -> "6 GHz"
    }

    fun standardName(s: Int?) = when (s) {
        1 -> "Older Wi-Fi (a/b/g)"
        4 -> "Wi-Fi 4"
        5 -> "Wi-Fi 5"
        6 -> "Wi-Fi 6"
        7 -> "WiGig"
        8 -> "Wi-Fi 7"
        else -> null
    }

    private val staLine = Regex("""^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3}) ([A-Z][A-Z0-9_]+)\b(.*)$""")

    /**
     * StaEventList lines (`MM-dd HH:mm:ss.SSS EVENT_NAME …`) as filtered by [DiagCommand.WIFI_EVENTS]. The log has no
     * year: a date later than [nowEpochS] belongs to the previous year.
     */
    fun parseEvents(stdout: String, nowEpochS: Long, zone: ZoneId): List<WifiEvent> {
        val nowYear = java.time.Instant.ofEpochSecond(nowEpochS).atZone(zone).year
        return stdout.lineSequence().mapNotNull { raw ->
            val m = staLine.find(raw.trimEnd('\r')) ?: return@mapNotNull null
            val g = m.groupValues
            fun at(year: Int) = runCatching {
                LocalDateTime.of(year, g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt()).atZone(zone).toEpochSecond()
            }.getOrNull()
            val t = at(nowYear)?.let { if (it > nowEpochS + 86_400) at(nowYear - 1) else it } ?: return@mapNotNull null
            WifiEvent(t, g[7], !g[8].contains("screenOn=false"))
        }.toList()
    }

    private const val DISCONNECT = "NETWORK_DISCONNECTION_EVENT"

    fun check(now: WifiNow, events: List<WifiEvent>?, nowEpochS: Long): WifiReport {
        val band = band(now.frequencyMhz)
        val awakeDrops = events?.filter { it.type == DISCONNECT && it.screenOn }
        val drops24 = awakeDrops?.count { it.epochS >= nowEpochS - 86_400 }
        val perDay = events?.takeIf { it.isNotEmpty() }?.let { ev ->
            val days = maxOf(1.0, (nowEpochS - ev.minOf { it.epochS }) / 86_400.0)
            (awakeDrops?.size ?: 0) / days
        }
        if (!now.connected) {
            return WifiReport(now, null, null, drops24, perDay, WifiVerdict.OFFLINE, "Not connected to Wi-Fi", listOf("Connect to Wi-Fi in Quick settings to use Air Link, Virtual Desktop or downloads."))
        }
        val advice = mutableListOf<String>()
        var verdict = WifiVerdict.GOOD
        fun worse(v: WifiVerdict) { if (v.ordinal > verdict.ordinal) verdict = v }
        val rssi = now.rssiDbm
        val link = now.linkMbps
        if (band == WifiBand.GHZ_2_4) {
            worse(WifiVerdict.POOR)
            advice += "You're on 2.4 GHz: Air Link and Virtual Desktop will stutter. Connect to your router's 5 GHz network (often the name ending in 5G)."
        }
        if (rssi != null && rssi < -70) {
            worse(WifiVerdict.POOR)
            advice += "The signal is weak ($rssi dBm). Streaming works best with the router in the same room and nothing in the way."
        } else if (rssi != null && rssi < -60) {
            worse(WifiVerdict.OK)
            advice += "The signal is fair ($rssi dBm). For streaming, play closer to the router or in line of sight."
        }
        if (link != null && band != WifiBand.GHZ_2_4 && link < 400) {
            worse(WifiVerdict.OK)
            advice += "The link runs at $link Mbps. PC streaming at high quality needs about 400 Mbps or more; a router on 80 MHz channels helps."
        }
        if (drops24 != null && drops24 >= 3) {
            worse(WifiVerdict.POOR)
            advice += "The headset lost Wi-Fi $drops24 times in the last 24 hours. Try a separate 5 GHz network name, or switch off Wi-Fi 6/7 extras (like MLO or band steering) on the router."
        } else if (drops24 != null && drops24 > 0) {
            worse(WifiVerdict.OK)
        }
        if (now.standard == 8) {
            advice += "Your router uses Wi-Fi 7. Some Quest updates had trouble with Wi-Fi 7 features; if you see drops, turn them off for this network."
        }
        val headline = when (verdict) {
            WifiVerdict.GOOD -> "Good for Air Link and Virtual Desktop"
            WifiVerdict.OK -> "Fine for browsing; streaming may stutter at times"
            WifiVerdict.POOR -> "Streaming will likely stutter"
            WifiVerdict.OFFLINE -> "Not connected to Wi-Fi"
        }
        return WifiReport(now, band, standardName(now.standard), drops24, perDay, verdict, headline, advice)
    }
}
