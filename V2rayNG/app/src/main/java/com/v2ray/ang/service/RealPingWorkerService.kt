package com.v2ray.ang.service

import android.content.Context
import com.google.gson.JsonParser
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import android.os.SystemClock

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    /**
     * Проверяет, соответствует ли JSON структуре WARP + VLESS из warp_tool.py:
     * outbounds[0]: protocol == "vless", tag == "proxy-out", есть dialerProxy
     * outbounds[1]: protocol == "wireguard", tag == dialerProxy
     * outbounds[2] (опционально): protocol == "freedom", settings.noises
     */
    fun isWarpVlessTemplate(rawJson: String): Boolean {
        return try {
            val root = JsonParser.parseString(rawJson).asJsonObject
            val outbounds = root.getAsJsonArray("outbounds") ?: return false
            if (outbounds.size() !in 2..3) return false

            val first = outbounds[0].asJsonObject
            if (first.get("protocol")?.asString != "vless") return false
            if (first.get("tag")?.asString != "proxy-out") return false

            val dialerProxy = first.getAsJsonObject("streamSettings")
                ?.getAsJsonObject("sockopt")
                ?.get("dialerProxy")?.asString
            if (dialerProxy.isNullOrEmpty()) return false

            val second = outbounds[1].asJsonObject
            if (second.get("protocol")?.asString != "wireguard") return false
            if (second.get("tag")?.asString != dialerProxy) return false

            if (outbounds.size() == 3) {
                val third = outbounds[2].asJsonObject
                if (third.get("protocol")?.asString != "freedom") return false
                val hasNoises = third.getAsJsonObject("settings")?.has("noises") == true
                if (!hasNoises) return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Проверяет, соответствует ли JSON структуре чистого WARP-шаблона:
     * outbounds[0]: protocol == "wireguard"
     * Если указан dialerProxy — outbounds[1] должен совпадать по tag и иметь protocol == "freedom"
     * Остальные outbounds (если есть) — только служебные freedom/blackhole
     */
    fun isWarpOnlyTemplate(rawJson: String): Boolean {
        return try {
            val root = JsonParser.parseString(rawJson).asJsonObject
            val outbounds = root.getAsJsonArray("outbounds") ?: return false
            if (outbounds.size() !in 1..3) return false

            val first = outbounds[0].asJsonObject
            if (first.get("protocol")?.asString != "wireguard") return false

            val dialerProxy = first.getAsJsonObject("streamSettings")
                ?.getAsJsonObject("sockopt")
                ?.get("dialerProxy")?.asString

            if (!dialerProxy.isNullOrEmpty()) {
                if (outbounds.size() < 2) return false
                val second = outbounds[1].asJsonObject
                if (second.get("tag")?.asString != dialerProxy) return false
                if (second.get("protocol")?.asString != "freedom") return false
            }

            for (i in 1 until outbounds.size()) {
                val proto = outbounds[i].asJsonObject.get("protocol")?.asString
                if (proto != "freedom" && proto != "blackhole") return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Убирает inbounds/dns/routing для безопасного параллельного замера в Libv2ray,
     * не изменяя сам сохранённый профиль.
     */
    fun stripInboundsForParallelTest(rawJson: String): String {
        return try {
            val root = JsonParser.parseString(rawJson).asJsonObject
            root.remove("inbounds")
            root.remove("dns")
            root.remove("routing")
            root.toString()
        } catch (_: Throwable) {
            rawJson
        }
    }

    suspend fun <T> run(configType: EConfigType, isParallelCustom: Boolean, block: () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches, except verified WARP / WARP+VLESS templates.
        return if (configType == EConfigType.CUSTOM && !isParallelCustom) {
            customConfigMutex.withLock { block() }
        } else {
            block()
        }
    }
}

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch owns its own CoroutineScope/dispatcher and can be cancelled separately.
 */
class RealPingWorkerService(
    private val context: Context,
    private val guids: List<String>,
    private val onlyTcp: Boolean = false,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val job = SupervisorJob()
    private val concurrency = SettingsManager.getRealPingConcurrency()
    private val dispatcher = Executors.newFixedThreadPool(if (onlyTcp) concurrency * 2 else concurrency).asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("RealPingBatchWorker"))

    private val runningCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)
    private val lastProgressEmitMs = AtomicLong(0L)

    fun start() {
        val jobs = guids.map { guid ->
            totalCount.incrementAndGet()
            scope.launch {
                runningCount.incrementAndGet()
                try {
                    val result = if (onlyTcp) startTcping(guid) else startRealPing(guid)
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Result(guid, result))
                    }
                } catch (_: Throwable) {
                    // ignore
                } finally {
                    val count = totalCount.decrementAndGet()
                    val left = runningCount.decrementAndGet()
                    if (scope.isActive) {
                        val now = SystemClock.elapsedRealtime()
                        val prev = lastProgressEmitMs.get()
                        if (count == 0 || (now - prev >= 250L && lastProgressEmitMs.compareAndSet(prev, now))) {
                            onEvent(RealPingEvent.Progress("$left / $count"))
                        }
                    }
                }
            }
        }

        scope.launch {
            try {
                joinAll(*jobs.toTypedArray())
                if (isActive) {
                    onEvent(RealPingEvent.Finish("0"))
                }
            } catch (_: CancellationException) {
                // If cancelled, don't send finish event to avoid confusion
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
    }

    private fun close() {
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private suspend fun startRealPing(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.startsWith("h3") != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)
            if (tcpTime <= -1L) {
                return retFailure
            }
        }

        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            return retFailure
        }

        val isWarpCustom = config.configType == EConfigType.CUSTOM &&
            (RealPingExecutionLimiter.isWarpVlessTemplate(configResult.content) ||
             RealPingExecutionLimiter.isWarpOnlyTemplate(configResult.content))

        val testContent = if (isWarpCustom) {
            RealPingExecutionLimiter.stripInboundsForParallelTest(configResult.content)
        } else {
            configResult.content
        }

        return RealPingExecutionLimiter.run(config.configType, isWarpCustom) {
            CoreNativeManager.measureOutboundDelay(testContent, SettingsManager.getDelayTestUrl())
        }
    }

    private fun startTcping(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.split(',')?.all { it.trim().startsWith("h3") } != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)

            return tcpTime
        }

        return retFailure
    }
}
