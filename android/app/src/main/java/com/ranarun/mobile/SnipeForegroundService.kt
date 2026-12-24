package com.ranarun.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class SnipeForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.ranarun.mobile.ACTION_START"
        const val ACTION_STOP = "com.ranarun.mobile.ACTION_STOP"
        const val EXTRA_ALLOW_IMMEDIATE = "extra_allow_immediate"

        private const val CHANNEL_PROGRESS = "ranarun_snipe_progress"
        private const val CHANNEL_SUCCESS = "ranarun_snipe_success"
        private const val NOTIF_ID_PROGRESS = 1001
        private const val NOTIF_ID_SUCCESS = 2002

        fun startService(context: Context, allowImmediate: Boolean = false) {
            val intent = Intent(context, SnipeForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ALLOW_IMMEDIATE, allowImmediate)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, SnipeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun parseBeijingDateTimeMs(dateTimeStr: String): Long? {
            if (dateTimeStr.isBlank()) return null
            return try {
                val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT+08:00")
                    isLenient = false
                }
                sdf.parse(dateTimeStr.trim())?.time
            } catch (_: Exception) {
                null
            }
        }

        fun formatBeijingDateTime(epochMs: Long): String {
            if (epochMs <= 0L) return ""
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT+08:00")
            }
            return sdf.format(Date(epochMs))
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SnipeState.appendLog("收到手动停止指令，正在停止前台任务...")
            stopSnipeAndSelf("已手动停止")
            return START_NOT_STICKY
        }

        val allowImmediate = intent?.getBooleanExtra(EXTRA_ALLOW_IMMEDIATE, false) ?: false
        val cfg = EnvStore.loadConfig(this)

        promoteToForeground("RanaRun 正在准备", "正在初始化时钟校准与连接...")
        acquireWakeLock()

        workerJob?.cancel()
        workerJob = serviceScope.launch {
            try {
                if (cfg.mode == "resale") {
                    runResaleLoop(cfg)
                } else {
                    runPresaleFlow(cfg, allowImmediate)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SnipeState.appendLog("任务运行异常: ${e.message}")
                stopSnipeAndSelf("异常退出: ${e.message}")
            } finally {
                releaseWakeLock()
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun runPresaleFlow(cfg: SavedSnipeConfig, allowImmediate: Boolean) {
        val client = AllcppClient.getInstance(this)
        client.reloadFromStore()

        val purchaserIdsStr = cfg.selectedPurchaserIds.joinToString(",")
        val count = max(1, cfg.selectedPurchaserIds.size)
        if (cfg.ticketId.isBlank() || purchaserIdsStr.isBlank()) {
            SnipeState.appendLog("[错误] 票种或购票人未选择，无法启动预售")
            stopSnipeAndSelf("配置不完整")
            return
        }

        val saleStartMs = parseBeijingDateTimeMs(cfg.customPresaleTime) ?: cfg.sellStartTimeMs
        if (saleStartMs <= 0L) {
            SnipeState.appendLog("[安全拦截] 未设置有效开抢时间，已停止以防提前刷封 IP")
            stopSnipeAndSelf("缺少开抢时间")
            return
        }

        SnipeState.setRunning(true, "presale", "初校时钟中...", "正在测量腾讯云 NTP 与网络 RTT")
        SnipeState.appendLog("=== 预售前台进程启动 [${cfg.ticketName.ifBlank { cfg.ticketId }}] x$count ===")

        // 1. 创建进程时立即初校
        val initMetrics = TimeSyncEngine.measureFullMetrics(client.httpClient)
        SnipeState.updateMetrics(initMetrics)
        SnipeState.appendLog(
            "[初校完成] 钟差=${"%.2f".format(initMetrics.ntpOffsetMs)}ms " +
                "(偏差=${"%.2f".format(initMetrics.ntpSpreadMs)}ms, 保护垫=+${"%.2f".format(initMetrics.clockGuardMs)}ms, " +
                "RTT=${"%.2f".format(initMetrics.rttMedianMs)}ms, 源=${initMetrics.timeSource})"
        )

        var currentClockOffsetMs = initMetrics.ntpOffsetMs
        var currentTriggerOffsetMs = initMetrics.triggerOffsetMs
        var targetLocalMs = (saleStartMs - currentTriggerOffsetMs).toLong()

        val initialWaitMs = targetLocalMs - System.currentTimeMillis()
        if (initialWaitMs < -5000L && !allowImmediate) {
            SnipeState.appendLog(
                "[安全拦截] 目标开抢时间 (${formatBeijingDateTime(saleStartMs)}) 已过去 ${(-initialWaitMs / 1000)} 秒！" +
                    "若是二开，请修改开抢时间或确认立即开抢。"
            )
            stopSnipeAndSelf("开抢时间已过期(已安全拦截)")
            return
        }

        if (initialWaitMs > 0L) {
            SnipeState.appendLog(
                "目标开售(北京时间): ${formatBeijingDateTime(saleStartMs)}.000 | " +
                    "预计等待 ${"%.2f".format(initialWaitMs / 1000.0)} 秒"
            )

            // 使用单调时钟锚点计时，支持开抢前 8 秒自动二次校准平滑更新锚点
            val targetNanoRef = AtomicLong(System.nanoTime() + initialWaitMs * 1_000_000L)
            var lastReanchorNano = System.nanoTime()
            var preStartRecalibrated = !cfg.autoRecalibrateBeforeStart
            var connectionWarmed = false
            var lastNotifSec = -1L

            while (serviceScope.isActive) {
                val nowNano = System.nanoTime()
                var remNs = targetNanoRef.get() - nowNano
                if (remNs <= 0L) break

                val remMs = remNs / 1_000_000.0

                // 长等待阶段(>3s)每 5 秒对齐一次系统墙钟，防止长时间休眠期间 nanoTime 与墙钟漂移
                if (remMs > 3000.0 && (nowNano - lastReanchorNano) >= 5_000_000_000L) {
                    targetLocalMs = (saleStartMs - currentTriggerOffsetMs).toLong()
                    val wallRemMs = targetLocalMs - System.currentTimeMillis()
                    targetNanoRef.set(System.nanoTime() + wallRemMs * 1_000_000L)
                    lastReanchorNano = System.nanoTime()
                    remNs = targetNanoRef.get() - lastReanchorNano
                    if (remNs <= 0L) break
                }

                // 【核心特性】开抢前 T - 8 秒：独立后台异步二次精准校准钟差，零阻塞主计时线程
                if (!preStartRecalibrated && remMs in 3500.0..8500.0) {
                    preStartRecalibrated = true
                    serviceScope.launch {
                        val res = withTimeoutOrNull(2200L) {
                            TimeSyncEngine.quickRecalibrateClock(client.httpClient)
                        }
                        if (res != null) {
                            val (newTriggerOffsetMs, sample) = res
                            currentClockOffsetMs = sample.offsetMedianMs
                            currentTriggerOffsetMs = newTriggerOffsetMs
                            val updatedTargetLocalMs = (saleStartMs - newTriggerOffsetMs).toLong()
                            val newRemMs = updatedTargetLocalMs - System.currentTimeMillis()
                            if (newRemMs > 300L) {
                                targetNanoRef.set(System.nanoTime() + newRemMs * 1_000_000L)
                            }
                            SnipeState.appendLog(
                                "[临战自动校准] 开抢前二次校准成功！最新钟差=${"%.2f".format(sample.offsetMedianMs)}ms " +
                                    "(采样偏差=${"%.2f".format(sample.spreadMs)}ms, 源=${sample.source})"
                            )
                        } else {
                            SnipeState.appendLog("[临战自动校准] 二次采样超时，继续使用初校锚点")
                        }
                    }
                }

                // 开抢前 T - 2.5 秒：独立后台异步预热 OkHttp TLS 连接池，零阻塞主计时线程
                if (!connectionWarmed && remMs in 700.0..2600.0) {
                    connectionWarmed = true
                    serviceScope.launch {
                        val ok = withTimeoutOrNull(1300L) { client.warmupConnectionBlocking() } == true
                        if (ok) {
                            SnipeState.appendLog("[后台预热] HTTPS/TLS 连接池预热完成")
                        }
                    }
                }

                // 更新通知栏与 UI 倒计时（每秒刷新一次，最后 1 秒不触发通知 I/O 防抖动）
                val remSec = (remMs / 1000.0).toLong()
                if (remMs > 1000.0 && remSec != lastNotifSec) {
                    lastNotifSec = remSec
                    val text = "距离开抢还剩 ${remSec} 秒"
                    SnipeState.setRunning(true, "presale", "倒计时等待中 (${remSec}s)", text)
                    if (remSec % 5L == 0L || remSec <= 15L) {
                        updateForegroundNotification("预售倒计时中", text)
                    }
                }

                // 分级高精度休眠与最后微步自旋卡点
                when {
                    remMs > 15_000.0 -> delay(1000L)
                    remMs > 2_000.0 -> delay(100L)
                    remMs > 15.0 -> delay(max(1L, ((remMs - 12.0) * 0.5).toLong()))
                    remMs > 1.5 -> Thread.sleep(0, 300_000) // 0.3ms
                    else -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            Thread.onSpinWait()
                        } else {
                            Thread.yield()
                        }
                    }
                }
            }
        }

        // 2. 达到可信目标时间，立即发射首枪！
        SnipeState.appendLog("[触发开火] 达到可信目标时刻，首枪 0ms 直发！")
        updateForegroundNotification("正在冲刺抢票中", "${cfg.ticketName.ifBlank { cfg.ticketId }} 高速请求中...")

        val fireStartWallMs = System.currentTimeMillis()
        val burstEndWallMs = fireStartWallMs + 2000L
        val deadlineWallMs = fireStartWallMs + max(30_000L, (cfg.maxDurationMin * 60_000.0).toLong())

        var attempts = 0
        var consecutiveOutOfStock = 0

        while (serviceScope.isActive) {
            val cycleStartNano = System.nanoTime()
            val nowMs = System.currentTimeMillis()
            if (nowMs >= deadlineWallMs) {
                SnipeState.appendLog("[超时保护] 已达最长冲刺时长 ${cfg.maxDurationMin} 分钟，自动停机保护手机 IP")
                stopSnipeAndSelf("冲刺超时已自动停止")
                return
            }

            val inBurst = nowMs < burstEndWallMs
            val isSoldOutCooldown = consecutiveOutOfStock >= 20 && (nowMs - fireStartWallMs) >= 15_000L
            val targetDelayMs = when {
                inBurst -> cfg.burstDelayMs
                isSoldOutCooldown -> max(1200, cfg.normalDelayMs)
                else -> cfg.normalDelayMs
            }
            val modeLabel = when {
                inBurst -> "爆发"
                isSoldOutCooldown -> "降频保护"
                else -> "常规"
            }

            var actualSleepMs = 0.0
            if (attempts > 0) {
                val plannedMs = TimeSyncEngine.computeWaitDelayMs(targetDelayMs)
                val s0 = System.nanoTime()
                delay(plannedMs)
                actualSleepMs = (System.nanoTime() - s0) / 1_000_000.0
            }

            val req0 = System.nanoTime()
            val res = client.submitOrderBlocking(
                ticketId = cfg.ticketId,
                purchaserIds = purchaserIdsStr,
                count = count,
                clockOffsetMs = currentClockOffsetMs
            )
            val reqEnd = System.nanoTime()
            attempts++

            val reqMs = (reqEnd - req0) / 1_000_000.0
            val cycleMs = (reqEnd - cycleStartNano) / 1_000_000.0

            SnipeState.setRunning(
                running = true,
                mode = "presale",
                phase = "[$modeLabel] 已冲刺 $attempts 次",
                detail = "最近响应: ${res.message}",
                attempts = attempts
            )
            SnipeState.appendLog(
                "[$modeLabel] #$attempts | 请求:${"%.1f".format(reqMs)}ms 休眠:${"%.1f".format(actualSleepMs)}ms " +
                    "周期:${"%.1f".format(cycleMs)}ms | ${res.message}"
            )

            if (res.success) {
                onOrderSuccess(cfg.ticketName.ifBlank { "票种 ${cfg.ticketId}" }, attempts, res.orderInfo, res.payUrl)
                return
            }

            if (res.shouldStop || !res.retry) {
                SnipeState.appendLog("[终止] 检测到不可重试状态: ${res.message}")
                stopSnipeAndSelf("已停止: ${res.message}")
                return
            }

            when {
                res.notStartedYet -> delay(30L)
                res.wafBlocked -> delay(1000L)
                res.rateLimited -> delay(600L)
                res.outOfStock -> {
                    consecutiveOutOfStock++
                    if (consecutiveOutOfStock == 20 && (System.currentTimeMillis() - fireStartWallMs) >= 15_000L) {
                        SnipeState.appendLog("[防封保护] 连续20次提示无余票，自动降频至 1200ms 温和探测")
                    }
                }
                else -> consecutiveOutOfStock = 0
            }
        }
    }

    private suspend fun runResaleLoop(cfg: SavedSnipeConfig) {
        val client = AllcppClient.getInstance(this)
        client.reloadFromStore()

        val purchaserIdsStr = cfg.selectedPurchaserIds.joinToString(",")
        val count = max(1, cfg.selectedPurchaserIds.size)
        if (cfg.eventId.isBlank() || cfg.ticketId.isBlank() || purchaserIdsStr.isBlank()) {
            SnipeState.appendLog("[错误] 回流模式需完整选择活动、票种与购票人")
            stopSnipeAndSelf("配置不完整")
            return
        }

        val clockSample = TimeSyncEngine.quickRecalibrateClock(client.httpClient)?.second
        val clockOffsetMs = clockSample?.offsetMedianMs ?: 0.0
        SnipeState.appendLog("=== 回流捡漏监控启动 (间隔 ${cfg.resaleRefreshMs}ms, 钟差 ${"%.1f".format(clockOffsetMs)}ms) ===")

        var checks = 0
        var orderAttempts = 0

        while (serviceScope.isActive) {
            checks++
            val ticketsRes = client.getTicketTypes(cfg.eventId)
            if (ticketsRes.isFailure) {
                val err = ticketsRes.exceptionOrNull()?.message.orEmpty()
                if (checks == 1 || checks % 5 == 0) {
                    SnipeState.appendLog("[回流警告] 第 $checks 次查询失败 ($err)，退避 3 秒...")
                }
                SnipeState.setRunning(true, "resale", "回流退避冷却中", "第 $checks 次查询限流/异常", checks)
                delay(3000L)
                continue
            }

            val target = ticketsRes.getOrNull()?.second?.firstOrNull { it.id == cfg.ticketId }
            if (target == null) {
                SnipeState.appendLog("[回流错误] 活动中未找到目标票种 ID=${cfg.ticketId}")
                stopSnipeAndSelf("未找到目标票种")
                return
            }

            if (target.remainder >= count) {
                SnipeState.appendLog("🔥 发现回流余票 ${target.remainder} 张！立即发起锁单...")
                repeat(5) { idx ->
                    if (!serviceScope.isActive) return
                    orderAttempts++
                    val res = client.submitOrderBlocking(cfg.ticketId, purchaserIdsStr, count, clockOffsetMs)
                    SnipeState.appendLog("[回流锁单 #${idx + 1}] ${res.message}")
                    if (res.success) {
                        onOrderSuccess(target.name, orderAttempts, res.orderInfo, res.payUrl)
                        return
                    }
                    if (res.shouldStop) {
                        stopSnipeAndSelf("已停止: ${res.message}")
                        return
                    }
                    if (res.outOfStock) return@repeat
                    delay(100L)
                }
            } else {
                if (checks == 1 || checks % 10 == 0) {
                    SnipeState.appendLog("[回流监控] 已扫描 $checks 次，当前余票: ${target.remainder}")
                }
                SnipeState.setRunning(
                    running = true,
                    mode = "resale",
                    phase = "回流扫描中 ($checks 次)",
                    detail = "${target.name} 当前余票: ${target.remainder}",
                    attempts = checks
                )
                if (checks % 10 == 0) {
                    updateForegroundNotification("回流监控运行中", "已扫描 $checks 次 | ${target.name} 余票: ${target.remainder}")
                }
            }

            val waitMs = TimeSyncEngine.computeWaitDelayMs(max(1000, cfg.resaleRefreshMs), jitterRatio = 0.12)
            delay(waitMs)
        }
    }

    private fun onOrderSuccess(ticketName: String, attempts: Int, orderInfo: String?, payUrl: String?) {
        SnipeState.appendLog("🎉🎉🎉 抢票锁单成功！($ticketName, 尝试 $attempts 次)")
        if (!payUrl.isNullOrBlank()) {
            SnipeState.appendLog("支付宝H5链接: $payUrl")
        }
        SnipeState.markSuccess(ticketName, attempts, orderInfo, payUrl)
        triggerSoundAndVibration()
        postSuccessNotification(ticketName)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopSnipeAndSelf(reason: String) {
        workerJob?.cancel()
        SnipeState.setRunning(false, phase = "已停止", detail = reason)
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun triggerSoundAndVibration() {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(applicationContext, uri)?.play()
        }
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            val timings = longArrayOf(0, 500, 200, 500, 200, 700)
            vibrator?.vibrate(VibrationEffect.createWaveform(timings, -1))
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RanaRun:PrecisionSnipeLock").apply {
                setReferenceCounted(false)
                acquire(20 * 60 * 1000L) // 最长持有20分钟安全兜底
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            wakeLock = null
        }
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val progressCh = NotificationChannel(
                CHANNEL_PROGRESS,
                "抢票倒计时与后台保活",
                NotificationManager.IMPORTANCE_LOW
            )
            val successCh = NotificationChannel(
                CHANNEL_SUCCESS,
                "抢票成功强提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
            }
            nm.createNotificationChannel(progressCh)
            nm.createNotificationChannel(successCh)
        }
    }

    private fun buildContentPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildProgressNotification(title: String, text: String): Notification {
        val stopIntent = Intent(this, SnipeForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(buildContentPendingIntent())
            .addAction(0, "停止任务", stopPending)
            .build()
    }

    private fun promoteToForeground(title: String, text: String) {
        val notif = buildProgressNotification(title, text)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID_PROGRESS, notif, fgsType)
    }

    private fun updateForegroundNotification(title: String, text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_PROGRESS, buildProgressNotification(title, text))
        }
    }

    private fun postSuccessNotification(ticketName: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(this, CHANNEL_SUCCESS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("🎉 抢票锁单成功！")
                .setContentText("$ticketName 已锁单，请立即打开 ALLCPP App 或支付宝付款！")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(buildContentPendingIntent())
                .build()
            nm.notify(NOTIF_ID_SUCCESS, notif)
        }
    }

    override fun onDestroy() {
        workerJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }
}
