package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

object ProfileGeolocator {

    data class GeoInfo(val country: String, val city: String, val cc: String)

    private fun isWarpProfile(guid: String, profile: ProfileItem): Boolean {
        if (profile.configType == EConfigType.WIREGUARD) return true
        if (profile.remarks.contains("[WARP]", ignoreCase = true)) return true
        if (profile.configType == EConfigType.CUSTOM) {
            val rawJson = MmkvManager.decodeServerRaw(guid) ?: return false
            val outbounds = JSONObject(rawJson).optJSONArray("outbounds") ?: return false
            for (i in 0 until outbounds.length()) {
                val protocol = outbounds.optJSONObject(i)?.optString("protocol") ?: continue
                if (protocol.equals("wireguard", ignoreCase = true)) return true
            }
        }
        return false
    }

    private fun extractServerAddress(guid: String, profile: ProfileItem): String? {
        if (!profile.server.isNullOrBlank()) return profile.server
        if (profile.configType == EConfigType.CUSTOM) {
            val rawJson = MmkvManager.decodeServerRaw(guid) ?: return null
            val outbounds = JSONObject(rawJson).optJSONArray("outbounds") ?: return null
            val proxyProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2", "tuic")

            var selectedOutbound: JSONObject? = null
            for (i in 0 until outbounds.length()) {
                val ob = outbounds.optJSONObject(i) ?: continue
                if (ob.optString("protocol").lowercase() in proxyProtocols) {
                    selectedOutbound = ob
                    break
                }
            }
            if (selectedOutbound == null) {
                for (i in 0 until outbounds.length()) {
                    val ob = outbounds.optJSONObject(i) ?: continue
                    if (ob.optString("protocol").equals("wireguard", ignoreCase = true)) {
                        selectedOutbound = ob
                        break
                    }
                }
            }

            val settings = selectedOutbound?.optJSONObject("settings") ?: return null
            settings.optJSONArray("vnext")?.optJSONObject(0)?.optString("address")
                ?.takeIf { it.isNotBlank() }?.let { return it }
            settings.optJSONArray("servers")?.optJSONObject(0)?.optString("address")
                ?.takeIf { it.isNotBlank() }?.let { return it }
            settings.optJSONArray("peers")?.optJSONObject(0)?.optString("endpoint")
                ?.substringBeforeLast(":")?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun countryCodeToFlag(cc: String): String {
        if (cc.length != 2 || !cc.all { it.isLetter() }) return ""
        val upper = cc.uppercase()
        val first = Character.codePointAt(upper, 0) - 0x41 + 0x1F1E6
        val second = Character.codePointAt(upper, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    private fun formatRemark(geo: GeoInfo?, isWarp: Boolean): String {
        val base = if (geo == null) {
            "🌐 Unknown Location"
        } else {
            val flag = countryCodeToFlag(geo.cc)
            val country = geo.country.ifBlank { "?" }
            val loc = if (geo.city.isNotBlank() && !geo.city.equals(country, ignoreCase = true)) {
                "$country, ${geo.city}"
            } else {
                country
            }
            listOf(flag, loc).filter { it.isNotBlank() }.joinToString(" ")
        }
        return if (isWarp) "[WARP] $base" else base
    }

    private suspend fun fetchGeo(ip: String): GeoInfo? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL("https://ipwho.is/$ip").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (json.optBoolean("success", false)) {
                GeoInfo(
                    country = json.optString("country", "?"),
                    city = json.optString("city", ""),
                    cc = json.optString("country_code", "")
                )
            } else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun geolocateProfiles(guids: List<String>): Int = withContext(Dispatchers.IO) {
        val semaphore = Semaphore(10)
        val profiles = guids.mapNotNull { guid ->
            MmkvManager.decodeServerConfig(guid)?.let { guid to it }
        }

        val addrToIp = profiles.mapNotNull { (guid, p) -> extractServerAddress(guid, p) }
            .distinct()
            .map { addr ->
                async {
                    semaphore.withPermit {
                        val ip = try {
                            InetAddress.getByName(addr).hostAddress
                        } catch (_: Exception) {
                            null
                        }
                        addr to ip
                    }
                }
            }.awaitAll().toMap()

        val ipToGeo = addrToIp.values.filterNotNull().distinct().map { ip ->
            async {
                semaphore.withPermit {
                    ip to fetchGeo(ip)
                }
            }
        }.awaitAll().toMap()

        var updatedCount = 0
        for ((guid, profile) in profiles) {
            val addr = extractServerAddress(guid, profile) ?: continue
            val ip = addrToIp[addr] ?: continue
            val geo = ipToGeo[ip]
            val isWarp = isWarpProfile(guid, profile)

            profile.remarks = formatRemark(geo, isWarp)
            MmkvManager.encodeServerConfig(guid, profile)

            if (profile.configType == EConfigType.CUSTOM) {
                MmkvManager.decodeServerRaw(guid)?.let { raw ->
                    val jsonObj = JSONObject(raw)
                    jsonObj.put("remarks", profile.remarks)
                    MmkvManager.encodeServerRaw(guid, jsonObj.toString())
                }
            }
            updatedCount++
        }
        updatedCount
    }
}
