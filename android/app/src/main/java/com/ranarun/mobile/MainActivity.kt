package com.ranarun.mobile

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* ignore result */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val scheme = lightColorScheme(
            primary = Color(0xFF4F5BD5),
            secondary = Color(0xFF2E7D32),
            surface = Color(0xFFFFFFFF),
            background = Color(0xFFF4F6FA)
        )

        setContent {
            MaterialTheme(colorScheme = scheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    RanaRunMainScreen()
                }
            }
        }
    }
}

@Composable
fun RanaRunMainScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { AllcppClient.getInstance(context) }

    val uiStatus by SnipeState.status.collectAsState()
    var currentTab by remember { mutableIntStateOf(0) }
    var envProfile by remember { mutableStateOf(client.currentEnv()) }
    var config by remember { mutableStateOf(EnvStore.loadConfig(context)) }

    var eventResults by remember { mutableStateOf<List<EventItem>>(emptyList()) }
    var ticketResults by remember { mutableStateOf<List<TicketTypeItem>>(emptyList()) }
    var purchaserResults by remember { mutableStateOf<List<PurchaserItem>>(emptyList()) }

    var showPastTimeConfirm by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }

    fun updateConfig(newCfg: SavedSnipeConfig) {
        config = newCfg
        EnvStore.saveConfig(context, newCfg)
    }

    fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    Scaffold(
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF4F5BD5))
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("RanaRun 乐奈快跑", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (envProfile.hasLogin) "已登录 (${envProfile.cookies.size} Cookie)" else "未登录",
                        color = if (envProfile.hasLogin) Color(0xFFB9F6CA) else Color(0xFFFFCDD2),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "状态: ${uiStatus.phaseText} · ${uiStatus.detailText}",
                    color = Color(0xFFE8EAF6),
                    fontSize = 12.sp
                )
            }
        },
        bottomBar = {
            NavigationBar {
                val tabs = listOf("账号环境", "选票配置", "开始抢票", "实时日志")
                tabs.forEachIndexed { idx, label ->
                    NavigationBarItem(
                        selected = currentTab == idx,
                        onClick = { currentTab = idx },
                        icon = { Text("${idx + 1}", fontWeight = FontWeight.Bold) },
                        label = { Text(label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp)
        ) {
            // 抢票成功置顶横幅（支持一键拉起 ALLCPP App 或支付宝付款）
            if (uiStatus.successTicketName != null) {
                SuccessPaymentCard(
                    ticketName = uiStatus.successTicketName.orEmpty(),
                    payUrl = uiStatus.successPayUrl,
                    onDismiss = { SnipeState.clearSuccessBanner() }
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            when (currentTab) {
                0 -> AccountEnvTab(
                    envProfile = envProfile,
                    metrics = uiStatus.lastMetrics,
                    onEnvUpdated = { envProfile = client.currentEnv() },
                    onShowImport = { showImportDialog = true },
                    onMeasureTime = {
                        scope.launch {
                            toast("正在同步腾讯云 NTP 与测量 RTT...")
                            val m = withContext(Dispatchers.IO) { TimeSyncEngine.measureFullMetrics(client.httpClient) }
                            SnipeState.updateMetrics(m)
                            SnipeState.appendLog(
                                "[手动测时] 钟差=${"%.2f".format(m.ntpOffsetMs)}ms, 保护垫=+${"%.2f".format(m.clockGuardMs)}ms, " +
                                    "RTT=${"%.2f".format(m.rttMedianMs)}ms"
                            )
                            toast("测时完成: 钟差 ${"%.2f".format(m.ntpOffsetMs)}ms")
                        }
                    }
                )

                1 -> TicketConfigTab(
                    config = config,
                    events = eventResults,
                    tickets = ticketResults,
                    purchasers = purchaserResults,
                    onEventsLoaded = { eventResults = it },
                    onTicketsLoaded = { ticketResults = it },
                    onPurchasersLoaded = { purchaserResults = it },
                    onUpdateConfig = ::updateConfig,
                    onGoToSnipe = { currentTab = 2 }
                )

                2 -> SnipeControlTab(
                    config = config,
                    uiStatus = uiStatus,
                    onUpdateConfig = ::updateConfig,
                    onStartSnipe = {
                        if (config.ticketId.isBlank() || config.selectedPurchaserIds.isEmpty()) {
                            toast("请先在「选票配置」页选择票种并勾选实名购票人")
                            currentTab = 1
                            return@SnipeControlTab
                        }
                        if (config.mode == "presale") {
                            val saleMs = SnipeForegroundService.parseBeijingDateTimeMs(config.customPresaleTime)
                                ?: config.sellStartTimeMs
                            if (saleMs <= 0L) {
                                toast("请填写有效的开抢时间 (YYYY-MM-DD HH:MM:SS)")
                                return@SnipeControlTab
                            }
                            if (saleMs <= System.currentTimeMillis()) {
                                showPastTimeConfirm = true
                                return@SnipeControlTab
                            }
                        }
                        SnipeForegroundService.startService(context, allowImmediate = false)
                        currentTab = 3
                    },
                    onStopSnipe = { SnipeForegroundService.stopService(context) },
                    onSingleTestOrder = {
                        if (config.ticketId.isBlank() || config.selectedPurchaserIds.isEmpty()) {
                            toast("请先选择票种并勾选购票人")
                            return@SnipeControlTab
                        }
                        scope.launch {
                            toast("正在发送单次测试下单...")
                            val pids = config.selectedPurchaserIds.joinToString(",")
                            val cnt = config.selectedPurchaserIds.size
                            val res = withContext(Dispatchers.IO) {
                                val off = uiStatus.lastMetrics?.ntpOffsetMs ?: 0.0
                                client.submitOrderBlocking(config.ticketId, pids, cnt, off)
                            }
                            SnipeState.appendLog("[单次测试] 票种=${config.ticketId} 人数=$cnt -> ${res.message}")
                            if (res.success) {
                                SnipeState.markSuccess(config.ticketName.ifBlank { config.ticketId }, 1, res.orderInfo, res.payUrl)
                            }
                            toast(res.message)
                            currentTab = 3
                        }
                    }
                )

                3 -> LogsTab(
                    logs = uiStatus.logs,
                    isRunning = uiStatus.isRunning,
                    onStop = { SnipeForegroundService.stopService(context) },
                    onClear = { SnipeState.clearLogs() }
                )
            }
        }
    }

    if (showPastTimeConfirm) {
        AlertDialog(
            onDismissRequest = { showPastTimeConfirm = false },
            title = { Text("⚠️ 开抢时间已过去") },
            text = {
                Text(
                    "当前设置的开抢时间 (${config.customPresaleTime}) 早于现在！\n\n" +
                        "若是等二开/补票，请点「取消」去修改为本次开抢时间；若确实要立即开始高频请求，再点「立即开抢」。"
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                    onClick = {
                        showPastTimeConfirm = false
                        SnipeForegroundService.startService(context, allowImmediate = true)
                        currentTab = 3
                    }
                ) { Text("立即开抢") }
            },
            dismissButton = {
                OutlinedButton(onClick = { showPastTimeConfirm = false }) { Text("取消去修改") }
            }
        )
    }

    if (showImportDialog) {
        ImportEnvDialog(
            initialJson = EnvStore.exportEnvJson(context),
            onDismiss = { showImportDialog = false },
            onImport = { text ->
                EnvStore.importEnvJson(context, text)
                    .onSuccess {
                        client.reloadFromStore()
                        envProfile = client.currentEnv()
                        showImportDialog = false
                        Toast.makeText(context, "环境导入成功！", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { e ->
                        Toast.makeText(context, "导入失败: ${e.message}", Toast.LENGTH_LONG).show()
                    }
            }
        )
    }
}

@Composable
fun SuccessPaymentCard(ticketName: String, payUrl: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("🎉 已成功锁单: $ticketName", color = Color(0xFF1B5E20), fontWeight = FontWeight.Bold)
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
            Text("请立即打开手机上的 ALLCPP App「我的订单 -> 待支付」完成付款！", fontSize = 12.sp, color = Color(0xFF2E7D32))
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                    onClick = {
                        val pm = context.packageManager
                        val launch = pm.getLaunchIntentForPackage("cn.allcpp.app")
                            ?: pm.getLaunchIntentForPackage("com.comicup.cpp")
                        if (launch != null) {
                            context.startActivity(launch)
                        } else {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://cp.allcpp.cn/")))
                        }
                    }
                ) { Text("打开 ALLCPP 付款") }

                if (!payUrl.isNullOrBlank()) {
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(payUrl)))
                        }.onFailure {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("pay_url", payUrl))
                            Toast.makeText(context, "已复制支付链接", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("跳转支付链接") }
                }
            }
        }
    }
}

@Composable
fun AccountEnvTab(
    envProfile: EnvProfile,
    metrics: TimeSyncMetrics?,
    onEnvUpdated: () -> Unit,
    onShowImport: () -> Unit,
    onMeasureTime: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { AllcppClient.getInstance(context) }

    var country by remember { mutableStateOf("86") }
    var phone by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. ALLCPP 短信验证码登录", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = country,
                        onValueChange = { country = it },
                        label = { Text("区号") },
                        modifier = Modifier.width(80.dp),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it },
                        label = { Text("手机号") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = smsCode,
                        onValueChange = { smsCode = it },
                        label = { Text("短信验证码") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    OutlinedButton(
                        enabled = !busy && phone.isNotBlank(),
                        onClick = {
                            busy = true
                            scope.launch {
                                val (_, msg) = client.sendLoginSms(country, phone)
                                busy = false
                                statusMsg = msg
                                onEnvUpdated()
                            }
                        }
                    ) { Text("发验证码") }
                }
                Button(
                    enabled = !busy && phone.isNotBlank() && smsCode.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        busy = true
                        scope.launch {
                            val (ok, msg) = client.loginWithSms(country, phone, smsCode)
                            busy = false
                            statusMsg = msg
                            if (ok) onEnvUpdated()
                        }
                    }
                ) { Text("登录并保存 Cookie") }

                if (statusMsg.isNotBlank()) {
                    Text(statusMsg, fontSize = 12.sp, color = Color(0xFF4F5BD5))
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. 虚拟设备环境 & 电脑环境导入", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "UA: ${envProfile.headers["User-Agent"] ?: "-"}\n" +
                        "Cookie 项: ${envProfile.cookies.keys.joinToString(", ").ifBlank { "空（未登录）" }}",
                    fontSize = 12.sp,
                    color = Color.DarkGray
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onShowImport) { Text("导入/导出 JSON") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                client.regenerateDeviceEnv(keepCookies = true)
                                busy = false
                                onEnvUpdated()
                                Toast.makeText(context, "已刷新设备指纹（保留登录态）", Toast.LENGTH_SHORT).show()
                            }
                        }
                    ) { Text("刷新设备指纹") }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("3. 手机时钟与 5G/Wi-Fi 延迟检测", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                if (metrics != null) {
                    Text(
                        "触发偏移: ${"%.2f".format(metrics.triggerOffsetMs)}ms (${if (metrics.triggerOffsetMs >= 0) "本地表偏慢需提前" else "本地表偏快需延后"})\n" +
                            "钟差(服务器-本机): ${"%.2f".format(metrics.ntpOffsetMs)}ms | NTP偏差: ${"%.2f".format(metrics.ntpSpreadMs)}ms | 保护垫: +${"%.2f".format(metrics.clockGuardMs)}ms\n" +
                            "TCP RTT中位数: ${"%.2f".format(metrics.rttMedianMs)}ms (波动: ${"%.2f".format(metrics.rttSpreadMs)}ms) | 调度P95: ${"%.2f".format(metrics.schedP95Ms)}ms",
                        fontSize = 12.sp,
                        color = Color(0xFF1B5E20)
                    )
                } else {
                    Text("预售启动时会自动完成初校，并在开抢前 8 秒自动二次复校。也可点击下方手动测试当前网络。", fontSize = 12.sp, color = Color.Gray)
                }
                OutlinedButton(onClick = onMeasureTime, modifier = Modifier.fillMaxWidth()) {
                    Text("立即测算时钟偏移 & 网络 RTT")
                }
            }
        }
    }
}

@Composable
fun TicketConfigTab(
    config: SavedSnipeConfig,
    events: List<EventItem>,
    tickets: List<TicketTypeItem>,
    purchasers: List<PurchaserItem>,
    onEventsLoaded: (List<EventItem>) -> Unit,
    onTicketsLoaded: (List<TicketTypeItem>) -> Unit,
    onPurchasersLoaded: (List<PurchaserItem>) -> Unit,
    onUpdateConfig: (SavedSnipeConfig) -> Unit,
    onGoToSnipe: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { AllcppClient.getInstance(context) }

    var keyword by remember { mutableStateOf("CP33") }
    var eventIdInput by remember(config.eventId) { mutableStateOf(config.eventId) }
    var loading by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. 搜索活动或直接填活动ID
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. 查找展会 & 查询票种", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        label = { Text("搜索关键词 (如 CP33)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    Button(
                        enabled = !loading && keyword.isNotBlank(),
                        onClick = {
                            loading = true
                            scope.launch {
                                client.searchEvents(keyword)
                                    .onSuccess { onEventsLoaded(it) }
                                    .onFailure { Toast.makeText(context, "搜索失败: ${it.message}", Toast.LENGTH_LONG).show() }
                                loading = false
                            }
                        }
                    ) { Text("搜索") }
                }

                events.forEach { ev ->
                    Surface(
                        color = if (config.eventId == ev.id) Color(0xFFE8EAF6) else Color(0xFFF8F9FA),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                eventIdInput = ev.id
                                onUpdateConfig(config.copy(eventId = ev.id, eventName = ev.name))
                                loading = true
                                scope.launch {
                                    client.getTicketTypes(ev.id)
                                        .onSuccess { (_, list) -> onTicketsLoaded(list) }
                                        .onFailure { Toast.makeText(context, "查票种失败: ${it.message}", Toast.LENGTH_LONG).show() }
                                    loading = false
                                }
                            }
                    ) {
                        Text(
                            "ID:${ev.id} · ${ev.name} (${ev.address})",
                            modifier = Modifier.padding(10.dp),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = eventIdInput,
                        onValueChange = { eventIdInput = it },
                        label = { Text("或直接输入活动 ID (如 7454)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    OutlinedButton(
                        enabled = !loading && eventIdInput.isNotBlank(),
                        onClick = {
                            loading = true
                            scope.launch {
                                client.getTicketTypes(eventIdInput)
                                    .onSuccess { (evName, list) ->
                                        onTicketsLoaded(list)
                                        onUpdateConfig(config.copy(eventId = eventIdInput.trim(), eventName = evName))
                                    }
                                    .onFailure { Toast.makeText(context, "查票种失败: ${it.message}", Toast.LENGTH_LONG).show() }
                                loading = false
                            }
                        }
                    ) { Text("查票种") }
                }
            }
        }

        // 2. 选择票种
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. 选择目标票种 (已选: ${config.ticketName.ifBlank { config.ticketId.ifBlank { "无" } }})", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                if (tickets.isEmpty()) {
                    Text("请先在上方搜索活动或输入活动 ID 点「查票种」", fontSize = 12.sp, color = Color.Gray)
                }
                tickets.forEach { t ->
                    val selected = config.ticketId == t.id
                    val startStr = if (t.sellStartTimeMs > 0) SnipeForegroundService.formatBeijingDateTime(t.sellStartTimeMs) else "未公布"
                    Surface(
                        color = if (selected) Color(0xFFE3F2FD) else Color(0xFFF8F9FA),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val autoTime = if (t.sellStartTimeMs > 0) {
                                    SnipeForegroundService.formatBeijingDateTime(t.sellStartTimeMs)
                                } else {
                                    config.customPresaleTime
                                }
                                onUpdateConfig(
                                    config.copy(
                                        ticketId = t.id,
                                        ticketName = t.name,
                                        sellStartTimeMs = t.sellStartTimeMs,
                                        customPresaleTime = autoTime
                                    )
                                )
                            }
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                "${if (selected) "✓ " else ""}${t.name} ${if (t.square.isNotBlank()) "[${t.square}]" else ""} · ¥${t.priceText}",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                color = if (selected) Color(0xFF1565C0) else Color.Black
                            )
                            Text(
                                "ID:${t.id} | 余票:${t.remainder} | 限购:${t.purchaseLimit} | ${if (t.isRealName) "实名" else "非实名"} | 开售:$startStr",
                                fontSize = 11.sp,
                                color = Color.DarkGray
                            )
                        }
                    }
                }
            }
        }

        // 3. 选择实名购票人（合并模式）
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("3. 勾选购票人 (已选 ${config.selectedPurchaserIds.size} 人合并下单)", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    OutlinedButton(
                        enabled = !loading,
                        onClick = {
                            loading = true
                            scope.launch {
                                client.getPurchasers()
                                    .onSuccess { onPurchasersLoaded(it) }
                                    .onFailure { Toast.makeText(context, "加载失败: ${it.message}", Toast.LENGTH_LONG).show() }
                                loading = false
                            }
                        }
                    ) { Text("加载购买人") }
                }

                purchasers.forEach { p ->
                    val checked = config.selectedPurchaserIds.contains(p.id)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val next = config.selectedPurchaserIds.toMutableSet()
                                if (checked) next.remove(p.id) else next.add(p.id)
                                onUpdateConfig(config.copy(selectedPurchaserIds = next))
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { isChecked ->
                                val next = config.selectedPurchaserIds.toMutableSet()
                                if (isChecked) next.add(p.id) else next.remove(p.id)
                                onUpdateConfig(config.copy(selectedPurchaserIds = next))
                            }
                        )
                        Column {
                            Text(
                                "${p.realname}  ${if (p.hasRealName) "[已实名]" else "[未填身份证]"}",
                                fontWeight = FontWeight.Medium,
                                color = if (p.hasRealName) Color(0xFF1B5E20) else Color(0xFFD32F2F)
                            )
                            Text("ID:${p.id} · ${p.maskedIdCard}", fontSize = 12.sp, color = Color.Gray)
                        }
                    }
                }

                Button(onClick = onGoToSnipe, modifier = Modifier.fillMaxWidth()) {
                    Text("下一步：前往抢票控制页")
                }
            }
        }
    }
}

@Composable
fun SnipeControlTab(
    config: SavedSnipeConfig,
    uiStatus: SnipeUiStatus,
    onUpdateConfig: (SavedSnipeConfig) -> Unit,
    onStartSnipe: () -> Unit,
    onStopSnipe: () -> Unit,
    onSingleTestOrder: () -> Unit
) {
    var timeText by remember(config.customPresaleTime) { mutableStateOf(config.customPresaleTime) }
    var burstText by remember(config.burstDelayMs) { mutableStateOf(config.burstDelayMs.toString()) }
    var normalText by remember(config.normalDelayMs) { mutableStateOf(config.normalDelayMs.toString()) }
    var resaleText by remember(config.resaleRefreshMs) { mutableStateOf(config.resaleRefreshMs.toString()) }
    var durationText by remember(config.maxDurationMin) { mutableStateOf(config.maxDurationMin.toString()) }

    val parsedSaleMs = SnipeForegroundService.parseBeijingDateTimeMs(timeText)
    val isStaleTime = parsedSaleMs != null && parsedSaleMs <= System.currentTimeMillis()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("当前目标摘要", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "活动 ID: ${config.eventId.ifBlank { "未选" }} (${config.eventName.ifBlank { "-" }})\n" +
                        "票种: ${config.ticketName.ifBlank { "未选" }} (ID: ${config.ticketId.ifBlank { "-" }})\n" +
                        "合并购票人数: ${config.selectedPurchaserIds.size} 人 (IDs: ${config.selectedPurchaserIds.joinToString(",").ifBlank { "未选" }})",
                    fontSize = 13.sp,
                    color = Color.DarkGray
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = config.mode == "presale",
                        onClick = { onUpdateConfig(config.copy(mode = "presale")) }
                    )
                    Text("预售定时冲刺", fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.width(16.dp))
                    RadioButton(
                        selected = config.mode == "resale",
                        onClick = { onUpdateConfig(config.copy(mode = "resale")) }
                    )
                    Text("回流监控捡漏", fontWeight = FontWeight.SemiBold)
                }

                HorizontalDivider()

                if (config.mode == "presale") {
                    OutlinedTextField(
                        value = timeText,
                        onValueChange = {
                            timeText = it
                            onUpdateConfig(config.copy(customPresaleTime = it.trim()))
                        },
                        label = { Text("开抢时间 (北京时间 YYYY-MM-DD HH:MM:SS)") },
                        placeholder = { Text("例如 2026-12-25 19:00:00") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    if (isStaleTime) {
                        Text(
                            "⚠️ 当前开抢时间已过去！若是等二开/补票，请务必改成即将开抢的时间，否则会立即发包！",
                            color = Color(0xFFE65100),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("开抢前自动二次校准 + TLS 预热", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text("创建进程立即初校，倒计时剩 8 秒自动复校钟差、剩 2.5 秒预热连接池", fontSize = 11.sp, color = Color.Gray)
                        }
                        Switch(
                            checked = config.autoRecalibrateBeforeStart,
                            onCheckedChange = { onUpdateConfig(config.copy(autoRecalibrateBeforeStart = it)) }
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = burstText,
                            onValueChange = {
                                burstText = it
                                it.toIntOrNull()?.let { v -> onUpdateConfig(config.copy(burstDelayMs = v.coerceAtLeast(20))) }
                            },
                            label = { Text("前2秒爆发(ms)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        OutlinedTextField(
                            value = normalText,
                            onValueChange = {
                                normalText = it
                                it.toIntOrNull()?.let { v -> onUpdateConfig(config.copy(normalDelayMs = v.coerceAtLeast(50))) }
                            },
                            label = { Text("常规延迟(ms)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                    Text("建议保持 70ms / 320ms（实测刚好避开阿里云边缘 10 秒 35 次 http_ratelimit 限速）", fontSize = 11.sp, color = Color.Gray)

                    OutlinedTextField(
                        value = durationText,
                        onValueChange = {
                            durationText = it
                            it.toDoubleOrNull()?.let { v -> onUpdateConfig(config.copy(maxDurationMin = v.coerceIn(0.5, 30.0))) }
                        },
                        label = { Text("最长冲刺时长 (分钟)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                } else {
                    OutlinedTextField(
                        value = resaleText,
                        onValueChange = {
                            resaleText = it
                            it.toIntOrNull()?.let { v -> onUpdateConfig(config.copy(resaleRefreshMs = v.coerceAtLeast(1000))) }
                        },
                        label = { Text("回流库存刷新间隔 (ms，单 IP 建议 2000~3000)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    if (!uiStatus.isRunning) {
                        Button(
                            onClick = onStartSnipe,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))
                        ) {
                            Text(if (config.mode == "presale") "启动预售前台进程" else "启动回流前台监控")
                        }
                    } else {
                        Button(
                            onClick = onStopSnipe,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
                        ) {
                            Text("停止运行中的进程")
                        }
                    }

                    OutlinedButton(enabled = !uiStatus.isRunning, onClick = onSingleTestOrder) {
                        Text("单次测试")
                    }
                }
            }
        }
    }
}

@Composable
fun LogsTab(logs: List<String>, isRunning: Boolean, onStop: () -> Unit, onClear: () -> Unit) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("实时日志 (${logs.size} 条)", fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (isRunning) {
                    TextButton(onClick = onStop) { Text("停止进程", color = Color(0xFFD32F2F)) }
                }
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ranarun_logs", logs.joinToString("\n")))
                    Toast.makeText(context, "日志已复制", Toast.LENGTH_SHORT).show()
                }) { Text("复制") }
                TextButton(onClick = onClear) { Text("清空") }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E2E)),
            modifier = Modifier.fillMaxSize()
        ) {
            if (logs.isEmpty()) {
                Text(
                    "暂无日志，启动预售或回流进程后将在此实时滚动显示校准与请求耗时...",
                    color = Color(0xFF9E9E9E),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(14.dp)
                )
            } else {
                LazyColumn(
                    reverseLayout = true,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    items(logs.asReversed()) { line ->
                        val color = when {
                            line.contains("成功") -> Color(0xFF69F0AE)
                            line.contains("拦截") || line.contains("警告") || line.contains("错误") -> Color(0xFFFFAB91)
                            line.contains("校准") || line.contains("预热") -> Color(0xFF80D8FF)
                            else -> Color(0xFFE0E0E0)
                        }
                        Text(line, color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
fun ImportEnvDialog(initialJson: String, onDismiss: () -> Unit, onImport: (String) -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf(initialJson) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入 / 导出 environment JSON") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("可直接粘贴电脑上的 environment_*.json 内容同步登录态，无需重发短信：", fontSize = 12.sp)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                )
            }
        },
        confirmButton = {
            Button(onClick = { onImport(text) }) { Text("保存并导入") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("env_json", text))
                    Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                }) { Text("复制当前") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
