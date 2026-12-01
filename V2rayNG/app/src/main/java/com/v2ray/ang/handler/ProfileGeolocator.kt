package com.v2ray.ang.handler

import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.JsonUtil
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

    private fun isWarpProfile(profile: ProfileItem): Boolean {
        if (profile.configType == EConfigType.WIREGUARD) return true
        if (profile.remarks.contains("[WARP]", ignoreCase = true)) return true
        if (profile.configType == EConfigType.CUSTOM) {
            val rawJson = MmkvManager.decodeServerRaw(profile.guid) ?: return false
            val config = JsonUtil.fromJson(rawJson, V2rayConfig::class.java) ?: return false
            return config.outbounds.any { it.protocol.equals("wireguard", ignoreCase = true) }
        }
        return false
    }

    private fun extractServerAddress(profile: ProfileItem): String? {
        if (!profile.server.isNullOrBlank()) return profile.server
        if (profile.configType == EConfigType.CUSTOM) {
            val rawJson = MmkvManager.decodeServerRaw(profile.guid) ?: return null
            val config = JsonUtil.fromJson(rawJson, V2rayConfig::class.java) ?: return null
            val proxyProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2", "tuic")
            val mainOutbound = config.outbounds.firstOrNull {
                it.protocol.lowercase() in proxyProtocols
            } ?: config.outbounds.firstOrNull {
                it.protocol.equals("wireguard", ignoreCase = true)
            } ?: return null

            return mainOutbound.settings?.vnext?.firstOrNull()?.address
                ?: mainOutbound.settings?.servers?.firstOrNull()?.address
                ?: mainOutbound.settings?.peers?.firstOrNull()?.endpoint?.substringBeforeLast(":")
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
            val conn = (URL("https://ipwho.is").openConnection() as HttpURLConnection).apply {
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

        val addrToIp = profiles.mapNotNull { (_, p) -> extractServerAddress(p) }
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
            val addr = extractServerAddress(profile) ?: continue
            val ip = addrToIp[addr] ?: continue
            val geo = ipToGeo[ip]
            val isWarp = isWarpProfile(profile)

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
