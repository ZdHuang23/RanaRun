package com.ranarun.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SnipeUiStatus(
    val isRunning: Boolean = false,
    val mode: String = "presale",
    val phaseText: String = "空闲待命",
    val detailText: String = "配置好票种与购票人后即可启动前台进程",
    val attemptCount: Int = 0,
    val lastMetrics: TimeSyncMetrics? = null,
    val logs: List<String> = emptyList(),
    val successTicketName: String? = null,
    val successOrderInfo: String? = null,
    val successPayUrl: String? = null
)

object SnipeState {
    private const val MAX_LOG_LINES = 250
    private val _status = MutableStateFlow(SnipeUiStatus())
    val status: StateFlow<SnipeUiStatus> = _status.asStateFlow()

    private fun nowTimeStr(): String {
        return SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    }

    fun appendLog(msg: String) {
        val line = "[${nowTimeStr()}] $msg"
        _status.update { cur ->
            val next = (cur.logs + line).takeLast(MAX_LOG_LINES)
            cur.copy(logs = next)
        }
    }

    fun clearLogs() {
        _status.update { it.copy(logs = emptyList()) }
    }

    fun clearSuccessBanner() {
        _status.update {
            it.copy(successTicketName = null, successOrderInfo = null, successPayUrl = null)
        }
    }

    fun updateMetrics(metrics: TimeSyncMetrics) {
        _status.update { it.copy(lastMetrics = metrics) }
    }

    fun setRunning(
        running: Boolean,
        mode: String = _status.value.mode,
        phase: String,
        detail: String = _status.value.detailText,
        attempts: Int = _status.value.attemptCount
    ) {
        _status.update {
            it.copy(
                isRunning = running,
                mode = mode,
                phaseText = phase,
                detailText = detail,
                attemptCount = attempts
            )
        }
    }

    fun markSuccess(ticketName: String, attempts: Int, orderInfo: String?, payUrl: String?) {
        _status.update {
            it.copy(
                isRunning = false,
                phaseText = "🎉 抢票锁单成功！",
                detailText = "共尝试 $attempts 次，请立即打开 ALLCPP App 或支付宝付款！",
                attemptCount = attempts,
                successTicketName = ticketName,
                successOrderInfo = orderInfo,
                successPayUrl = payUrl
            )
        }
    }
}
