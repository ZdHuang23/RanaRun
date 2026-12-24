package com.ranarun.mobile

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

data class ClockSyncSample(
    val source: String,
    val offsetMedianMs: Double,
    val spreadMs: Double,
    val samples: Int
)

data class TimeSyncMetrics(
    val triggerOffsetMs: Double,  // local_fire_ms = sell_start_ms - triggerOffsetMs
    val ntpOffsetMs: Double,      // server_time - local_time (ms)
    val ntpSpreadMs: Double,      // NTP采样极差 (ms)
    val timeSource: String,
    val rttMedianMs: Double,      // 纯净TCP RTT中位数 (ms)
    val rttSpreadMs: Double,      // RTT P90-P10 波动 (ms)
    val schedP95Ms: Double,       // 系统休眠唤醒过冲P95 (ms)
    val clockGuardMs: Double      // 防早发时钟不确定性保护垫 (ms)
)

object TimeSyncEngine {
    private const val NTP_DELTA = 2208988800L
    private const val MAX_ABS_OFFSET_SEC = 86400.0

    val DEFAULT_NTP_SERVERS = listOf(
        "time1.cloud.tencent.com",
        "time2.cloud.tencent.com",
        "time3.cloud.tencent.com",
        "ntp.tencent.com",
        "ntp.aliyun.com"
    )

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val idx = p * (sorted.size - 1)
        val lo = idx.toInt()
        val hi = min(lo + 1, sorted.size - 1)
        val frac = idx - lo
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
    }

    /**
     * 严格按 RFC 5905 校验 NTP 响应包合法性，并按 4 时间戳公式计算偏移（秒）
     */
    fun parseAndValidateNtpPacket(
        data: ByteArray,
        length: Int,
        t1Sec: Double,
        t4Sec: Double
    ): Double? {
        if (length < 48 || data.size < 48) return null

        val firstByte = data[0].toInt() and 0xFF
        val li = (firstByte ushr 6) and 0x3
        val mode = firstByte and 0x7
        val stratum = data[1].toInt() and 0xFF

        if (li == 3) return null
        if (mode != 4 && mode != 5) return null
        if (stratum < 1 || stratum > 15) return null

        val buf = ByteBuffer.wrap(data, 0, 48).order(ByteOrder.BIG_ENDIAN)
        val rawT2Sec = buf.getInt(32).toLong() and 0xFFFFFFFFL
        val rawT2Frac = buf.getInt(36).toLong() and 0xFFFFFFFFL
        val rawT3Sec = buf.getInt(40).toLong() and 0xFFFFFFFFL
        val rawT3Frac = buf.getInt(44).toLong() and 0xFFFFFFFFL

        if (rawT2Sec <= NTP_DELTA || rawT3Sec <= NTP_DELTA) return null

        val t2 = (rawT2Sec - NTP_DELTA).toDouble() + (rawT2Frac.toDouble() / 4294967296.0)
        val t3 = (rawT3Sec - NTP_DELTA).toDouble() + (rawT3Frac.toDouble() / 4294967296.0)
        if (t3 < t2 - 0.001) return null

        val offsetSec = ((t2 - t1Sec) + (t3 - t4Sec)) / 2.0
        if (abs(offsetSec) > MAX_ABS_OFFSET_SEC) return null
        return offsetSec
    }

    /**
     * 预先解析 DNS，使用 System.nanoTime() 单调测量 UDP RTT，消除 DNS 与墙钟跳变污染
     */
    fun queryNtpServer(
        host: String,
        port: Int = 123,
        samplesCount: Int = 5,
        timeoutMs: Int = 1200
    ): ClockSyncSample? {
        val address = try {
            InetAddress.getByName(host)
        } catch (_: Exception) {
            return null
        }

        val offsetsMs = mutableListOf<Double>()
        val query = ByteArray(48).apply { this[0] = 0x23 } // LI=0, VN=4, Mode=3

        repeat(samplesCount) {
            val socket = try {
                DatagramSocket().apply { soTimeout = timeoutMs }
            } catch (_: Exception) {
                null
            } ?: return@repeat

            try {
                val outPacket = DatagramPacket(query, query.size, address, port)
                val respBuf = ByteArray(48)
                val inPacket = DatagramPacket(respBuf, respBuf.size)

                val wallT1Sec = System.currentTimeMillis() / 1000.0
                val nanoT1 = System.nanoTime()
                socket.send(outPacket)
                socket.receive(inPacket)
                val nanoT4 = System.nanoTime()

                val rttSec = (nanoT4 - nanoT1) / 1_000_000_000.0
                if (rttSec >= 0.0 && rttSec <= (timeoutMs / 1000.0)) {
                    val wallT4Sec = wallT1Sec + rttSec
                    val offSec = parseAndValidateNtpPacket(respBuf, inPacket.length, wallT1Sec, wallT4Sec)
                    if (offSec != null) {
                        offsetsMs.add(offSec * 1000.0)
                    }
                }
            } catch (_: Exception) {
                // ignore single packet loss
            } finally {
                runCatching { socket.close() }
            }
        }

        if (offsetsMs.isEmpty()) return null
        offsetsMs.sort()
        val median = percentile(offsetsMs, 0.5)
        val spread = offsetsMs.last() - offsetsMs.first()
        return ClockSyncSample(
            source = host,
            offsetMedianMs = median,
            spreadMs = spread,
            samples = offsetsMs.size
        )
    }

    private fun queryHttpsFallback(httpClient: OkHttpClient): ClockSyncSample? {
        data class Endpoint(val name: String, val origin: String, val url: String, val parse: (JSONObject) -> Double)

        val endpoints = listOf(
            Endpoint(
                "https:meituan",
                "https://cube.meituan.com/",
                "https://cube.meituan.com/ipromotion/cube/toc/component/base/getServerCurrentTime"
            ) { j -> j.getDouble("data") },
            Endpoint(
                "https:taobao",
                "https://acs.m.taobao.com/",
                "https://acs.m.taobao.com/gw/mtop.common.getTimestamp/"
            ) { j -> j.getJSONObject("data").getString("t").toDouble() },
            Endpoint(
                "https:suning",
                "https://f.m.suning.com/",
                "https://f.m.suning.com/api/ct.do"
            ) { j -> j.getDouble("currentTime") }
        )

        for (ep in endpoints) {
            try {
                // 预热 TLS 连接，不计入对称 RTT 窗口
                httpClient.newCall(Request.Builder().url(ep.origin).head().build()).execute().close()

                val offsetsMs = mutableListOf<Double>()
                repeat(3) {
                    val wallT1Ms = System.currentTimeMillis().toDouble()
                    val nanoT1 = System.nanoTime()
                    httpClient.newCall(Request.Builder().url(ep.url).get().build()).execute().use { resp ->
                        val nanoT4 = System.nanoTime()
                        val rttMs = (nanoT4 - nanoT1) / 1_000_000.0
                        if (resp.isSuccessful && rttMs in 0.0..2000.0) {
                            val bodyStr = resp.body?.string().orEmpty()
                            val serverMs = ep.parse(JSONObject(bodyStr))
                            val midLocalMs = wallT1Ms + (rttMs / 2.0)
                            offsetsMs.add(serverMs - midLocalMs)
                        }
                    }
                }
                if (offsetsMs.isNotEmpty()) {
                    offsetsMs.sort()
                    return ClockSyncSample(
                        source = ep.name,
                        offsetMedianMs = percentile(offsetsMs, 0.5),
                        spreadMs = offsetsMs.last() - offsetsMs.first(),
                        samples = offsetsMs.size
                    )
                }
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    /**
     * 快速时钟复校（专用于开抢前几秒自动二次校准，仅采样最快时间源，耗时 < 200ms，不做多次TCP Ping）
     */
    fun quickRecalibrateClock(
        httpClient: OkHttpClient,
        minGuardMs: Double = 5.0
    ): Pair<Double, ClockSyncSample>? {
        for (srv in DEFAULT_NTP_SERVERS) {
            val sample = queryNtpServer(srv, samplesCount = 4, timeoutMs = 800)
            if (sample != null) {
                val guardMs = max(minGuardMs, 0.5 * sample.spreadMs + 2.0)
                val triggerOffsetMs = sample.offsetMedianMs - guardMs
                return triggerOffsetMs to sample
            }
        }
        val httpsSample = queryHttpsFallback(httpClient)
        if (httpsSample != null) {
            val guardMs = max(minGuardMs, 0.5 * httpsSample.spreadMs + 2.0)
            val triggerOffsetMs = httpsSample.offsetMedianMs - guardMs
            return triggerOffsetMs to httpsSample
        }
        return null
    }

    /**
     * 纯净 TCP 握手 RTT 测量（剥离 DNS 与 Socket 创建/关闭开销）
     */
    fun measureTcpRtt(host: String = "www.allcpp.cn", port: Int = 443, count: Int = 8): Pair<Double, Double>? {
        val ip = try {
            InetAddress.getByName(host)
        } catch (_: Exception) {
            return null
        }
        val samples = mutableListOf<Double>()
        repeat(count) {
            val sock = Socket()
            try {
                val addr = InetSocketAddress(ip, port)
                val t0 = System.nanoTime()
                sock.connect(addr, 2000)
                val t1 = System.nanoTime()
                samples.add((t1 - t0) / 1_000_000.0)
            } catch (_: Exception) {
                // ignore failed sample
            } finally {
                runCatching { sock.close() }
            }
        }
        if (samples.isEmpty()) return null
        samples.sort()
        val median = percentile(samples, 0.5)
        val spread = percentile(samples, 0.9) - percentile(samples, 0.1)
        return median to spread
    }

    fun measureSchedulerErrorP95Ms(samples: Int = 10): Double {
        val overshoots = mutableListOf<Double>()
        repeat(samples) {
            val t0 = System.nanoTime()
            try {
                Thread.sleep(2)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return 1.0
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            overshoots.add(max(0.0, elapsedMs - 2.0))
        }
        overshoots.sort()
        return percentile(overshoots, 0.95)
    }

    /**
     * 完整测量四维指标（时钟同步偏差、TCP RTT与波动、系统调度误差），严守宁晚不早
     */
    fun measureFullMetrics(httpClient: OkHttpClient, minGuardMs: Double = 5.0): TimeSyncMetrics {
        var clockSample: ClockSyncSample? = null
        for (srv in DEFAULT_NTP_SERVERS) {
            clockSample = queryNtpServer(srv, samplesCount = 5, timeoutMs = 1200)
            if (clockSample != null) break
        }
        if (clockSample == null) {
            clockSample = queryHttpsFallback(httpClient)
        }

        val ntpOffsetMs = clockSample?.offsetMedianMs ?: 0.0
        val ntpSpreadMs = clockSample?.spreadMs ?: 15.0
        val source = clockSample?.source ?: "local_fallback"

        val (rttMedian, rttSpread) = measureTcpRtt() ?: (0.0 to 0.0)
        val schedP95 = measureSchedulerErrorP95Ms()

        val guardMs = max(minGuardMs, 0.5 * ntpSpreadMs + 2.0)
        val triggerOffsetMs = ntpOffsetMs - guardMs

        return TimeSyncMetrics(
            triggerOffsetMs = triggerOffsetMs,
            ntpOffsetMs = ntpOffsetMs,
            ntpSpreadMs = ntpSpreadMs,
            timeSource = source,
            rttMedianMs = rttMedian,
            rttSpreadMs = rttSpread,
            schedP95Ms = schedP95,
            clockGuardMs = guardMs
        )
    }

    /**
     * 零偏置对称随机抖动，围绕 delayMs 均匀分布，消除原版 +30ms 偏置
     */
    fun computeWaitDelayMs(delayMs: Int, jitterRatio: Double = 0.20, minDelayMs: Long = 12L): Long {
        val radius = min(20.0, max(0.0, delayMs * jitterRatio))
        val jitter = if (radius > 0.0) Random.nextDouble(-radius, radius) else 0.0
        return max(minDelayMs, (delayMs + jitter).toLong())
    }
}
