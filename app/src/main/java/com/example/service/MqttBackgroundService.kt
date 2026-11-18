package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.data.MqttStorageRepository
import com.example.model.MqttLogPacket
import com.example.model.MqttServerConfig
import com.example.mqtt.MqttClientManager
import com.example.receiver.AlarmPulseReceiver
import com.example.util.AutoExportHelper
import com.example.util.MqttTopicUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 生产级 Android MQTT 前台保活服务：
 * 1. 启动为 Foreground Service (通知栏常驻)，防止系统在应用最小化或息屏时挂起进程；
 * 2. 组合持有 CPU WakeLock 与 Wi-Fi Lock，防止 Wi-Fi 芯片和 Socket 进入省电休眠；
 * 3. 动态监听息屏/亮屏事件，熄屏时触发预保活 Ping，亮屏时 0ms 探活自愈；
 * 4. 协同 AlarmPulseReceiver 穿透 Doze 低功耗模式进行定时精准脉冲唤醒。
 */
class MqttBackgroundService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private val storage by lazy { MqttStorageRepository(applicationContext) }
    private val lockSync = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var heartbeatJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null

    private fun decodeMqttPayload(bytes: ByteArray): Pair<String, Boolean> {
        if (bytes.isEmpty()) return "" to false
        return try {
            val decoded = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
            val hasBinaryControlChar = decoded.any { ch ->
                val code = ch.code
                (code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') || code == 0x7F
            }
            if (hasBinaryControlChar) {
                bytes.joinToString(" ") { "%02X".format(it) } to true
            } else {
                decoded to false
            }
        } catch (_: CharacterCodingException) {
            bytes.joinToString(" ") { "%02X".format(it) } to true
        }
    }

    private val backgroundMessageListener: (String, Int, ByteArray, Boolean) -> Unit = { topic, qos, payloadBytes, retain ->
        serviceScope.launch(Dispatchers.IO) {
            try {
                // 若前台 UI 处于活跃监听状态 (MqttClientManager.isUiActive == true)，
                // 报文已由 MqttAssistantViewModel 统一消费、匹配订阅颜色、执行 TSL 物模型解析入库并刷新通知栏。
                // 后台服务此时绝不能再次构造硬编码默认颜色的报文插入 MemoryPacketStore，彻底根除双份重复入库与颜色错乱！
                if (MqttClientManager.isUiActive) {
                    return@launch
                }

                val subs = storage.loadSubscriptions().filter { it.isEnabled }
                val cleanTopic = topic.trim()
                val matchingSub = subs.firstOrNull { MqttTopicUtil.matchesMqttTopic(it.topic.trim(), cleanTopic) }

                // 遵循 MQTT 5.0 保留消息策略 (若配置了 2: 不发保留，后台也严格执行丢弃过滤)
                if (retain && matchingSub?.retainHandling == 2) {
                    return@launch
                }

                val currentSeq = _totalPacketCount.incrementAndGet()
                latestMessageTopic = topic
                refreshNotification()

                // 后台无 UI 独立运行时，由服务代为自动将报文存入 MemoryPacketStore 并触发自动导出
                val timeStr = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())
                val (payloadString, _) = decodeMqttPayload(payloadBytes)

                val dotColor = matchingSub?.dotColorHex ?: 0xFF10B981
                val cat = matchingSub?.name?.ifBlank { null } ?: topic.substringBefore('/')

                val packet = MqttLogPacket(
                    id = UUID.randomUUID().toString(),
                    topic = topic,
                    qos = qos,
                    packetSeq = "#%04d".format(currentSeq),
                    timestamp = timeStr,
                    payload = payloadString,
                    devInfo = "SUB · ${payloadBytes.size}B" + if (retain) " · Retain" else "",
                    sizeText = "${payloadBytes.size}B",
                    category = cat,
                    dotColorHex = dotColor
                )
                val bufferTh = storage.loadBufferThreshold()
                com.example.data.MemoryPacketStore.addPacket(packet, bufferTh)

                if (storage.loadAutoExportExcel()) {
                    val activeBrokerId = storage.loadActiveBrokerId()
                    val activeClientId = storage.loadBrokerProfiles()
                        .find { it.id == activeBrokerId }
                        ?.clientId
                        .orEmpty()
                    AutoExportHelper.checkAndExportFromMemory(
                        context = applicationContext,
                        bufferThreshold = bufferTh,
                        clientId = activeClientId
                    ) { exportedCount, _ ->
                        updateNotification(
                            context = applicationContext,
                            brokerHost = currentBrokerHost,
                            count = _totalPacketCount.get(),
                            latestTopic = "已自动归档 $exportedCount 条报文至 Download 目录"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist background message", e)
            }
        }
    }

    companion object {
        private const val TAG = "MqttBgService"
        const val CHANNEL_ID = "mqtt_keepalive_channel"
        const val NOTIFICATION_ID = 10086
        const val ACTION_START = "com.example.service.ACTION_START"
        const val ACTION_STOP = "com.example.service.ACTION_STOP"
        const val ACTION_UPDATE_STATS = "com.example.service.ACTION_UPDATE_STATS"
        const val ACTION_SYNC_LOCKS = "com.example.service.ACTION_SYNC_LOCKS"
        const val EXTRA_BROKER = "EXTRA_BROKER"
        const val EXTRA_COUNT = "EXTRA_COUNT"
        const val EXTRA_TOPIC = "EXTRA_TOPIC"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var currentBrokerHost: String = ""

        private val _totalPacketCount = AtomicLong(0L)
        private var totalPacketCount: Long
            get() = _totalPacketCount.get()
            set(value) {
                _totalPacketCount.set(value)
            }

        @Volatile
        private var latestMessageTopic: String? = null

        fun formatCount(count: Long): String {
            return when {
                count < 10_000L -> "已收 ${count}条"
                count < 100_000_000L -> {
                    val wan = count / 10000.0
                    val formatted = if (count % 10000L == 0L) {
                        "${count / 10000L}万"
                    } else {
                        String.format(Locale.getDefault(), "%.1f万", wan)
                    }
                    "已收 ${formatted}条"
                }
                else -> {
                    val yi = count / 100_000_000.0
                    val formatted = if (count % 100_000_000L == 0L) {
                        "${count / 100_000_000L}亿"
                    } else {
                        String.format(Locale.getDefault(), "%.1f亿", yi)
                    }
                    "已收 ${formatted}条"
                }
            }
        }

        fun createNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "MQTT 助手长连接常驻服务",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "确保应用最小化或息屏时维持 MQTT 长连接与实时接收"
                    setShowBadge(false)
                }
                val manager = context.getSystemService(NotificationManager::class.java)
                manager?.createNotificationChannel(channel)
            }
        }

        fun buildForegroundNotification(context: Context): Notification {
            createNotificationChannel(context)

            // 严格遵循 Android 任务栈规范：通过 packageManager.getLaunchIntentForPackage 获取与桌面 Launcher 完全同源的入口 Intent
            // 并赋予 FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            // 彻底消除从 Service 上下文缺少 NEW_TASK 异常、CLEAR_TOP 销毁现有 Activity 以及 LauncherAlias 别名组件冲突导致的闪退！
            val pm = context.packageManager
            val launchIntent = pm.getLaunchIntentForPackage(context.packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            } ?: Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            }

            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val hostSnapshot = currentBrokerHost
            val topicSnapshot = latestMessageTopic
            val countSnapshot = _totalPacketCount.get()

            val title = if (hostSnapshot.isNotBlank()) {
                "MQTT 助手 · $hostSnapshot"
            } else {
                "MQTT 助手"
            }

            val contentText = if (!topicSnapshot.isNullOrBlank()) {
                val countText = formatCount(countSnapshot)
                "$countText · 主题：$topicSnapshot"
            } else if (countSnapshot > 0) {
                val countText = formatCount(countSnapshot)
                "$countText · 运行正常"
            } else {
                "● 连接正常 · 等待报文推送"
            }

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }

        fun startKeepAlive(context: Context, brokerHost: String = "MQTT Broker") {
            try {
                currentBrokerHost = brokerHost
                val intent = Intent(context, MqttBackgroundService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_BROKER, brokerHost)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Log.d(TAG, "Requested startKeepAlive for $brokerHost")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start keep alive service", e)
            }
        }

        /**
         * 生产级前台服务通知更新：
         * 直接通过系统 NotificationManager 进行原地刷新，严禁通过 startService 跨组件发 Intent！
         * 1. 消除 Android 8.0+ 后台禁止 startService 抛出的 IllegalStateException；
         * 2. 避免争抢 Service 的 onStartCommand 时序，防止引发 ForegroundServiceDidNotStartInTimeException 强杀。
         */
        fun updateNotification(
            context: Context,
            brokerHost: String? = null,
            count: Long? = null,
            latestTopic: String? = null
        ) {
            brokerHost?.let { currentBrokerHost = it }
            count?.let { totalPacketCount = it }
            latestTopic?.let { latestMessageTopic = it }

            if (!isRunning) return

            try {
                val notification = buildForegroundNotification(context)
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                manager?.notify(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to update notification stats", e)
            }
        }

        fun stopKeepAlive(context: Context) {
            try {
                context.stopService(Intent(context, MqttBackgroundService::class.java))
                Log.d(TAG, "Requested stopKeepAlive")
            } catch (_: Exception) {
            }
        }

        fun syncWakeLockPolicy(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context, MqttBackgroundService::class.java).apply {
                    action = ACTION_SYNC_LOCKS
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Log.d(TAG, "Requested syncWakeLockPolicy")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to sync wake lock policy", e)
            }
        }

        /**
         * 供外部（如 AlarmPulseReceiver、系统开机广播等）调用的静默重连与保活自愈方法
         */
        suspend fun ensureMqttConnected(context: Context): Result<Unit> {
            if (MqttClientManager.isConnected || MqttClientManager.isConnecting) {
                return Result.success(Unit)
            }

            // 1. 若内存中已有上一次连接配置，优先快速复用
            if (MqttClientManager.lastConfig != null) {
                return MqttClientManager.reconnectSilently()
            }

            // 2. 冷启动无 lastConfig（如系统开机或应用被杀自启动）：直接从本地存储加载激活 Broker 独立建连
            return withContext(Dispatchers.IO) {
                try {
                    val appContext = context.applicationContext ?: context
                    val storage = MqttStorageRepository(appContext)
                    val profiles = storage.loadBrokerProfiles()
                    val activeId = storage.loadActiveBrokerId()
                    val activeBroker = profiles.find { it.id == activeId } ?: profiles.firstOrNull()

                    if (activeBroker == null || activeBroker.host.isBlank()) {
                        Log.w(TAG, "No valid Broker profile configured in storage for background wake")
                        return@withContext Result.failure(IllegalStateException("未配置有效的 Broker 节点"))
                    }

                    val brokerLabel = "${activeBroker.host}:${activeBroker.port}"
                    currentBrokerHost = brokerLabel

                    val serverConfig = MqttServerConfig(
                        activeProfileId = activeBroker.id,
                        host = activeBroker.host,
                        port = activeBroker.port,
                        clientId = activeBroker.clientId,
                        username = activeBroker.username,
                        password = activeBroker.password,
                        protocol = activeBroker.protocol,
                        cleanSession = activeBroker.cleanSession,
                        tlsEnabled = activeBroker.tlsEnabled,
                        keepAlive = activeBroker.keepAlive,
                        autoReconnect = storage.loadAutoReconnect(),
                        bufferThreshold = storage.loadBufferThreshold(),
                        backgroundKeepAliveEnabled = true
                    )

                    Log.i(TAG, "Background Guardian: connecting independently to $brokerLabel...")
                    val connRes = MqttClientManager.connect(serverConfig)
                    if (connRes.isSuccess) {
                        Log.i(TAG, "Background Guardian: successfully connected! Restoring subscriptions...")
                        val subs = storage.loadSubscriptions().filter { it.isEnabled }
                        if (subs.isNotEmpty()) {
                            MqttClientManager.subscribeBatch(subs.map { it.topic to it.qos })
                        }
                    }
                    connRes
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect to Broker in background", e)
                    Result.failure(e)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel(this)
        MqttClientManager.addMessageListener(backgroundMessageListener)
        registerScreenStateReceiver()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            isRunning = false
            AlarmPulseReceiver.cancelPulse(this)
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }

        // 核心铁律：无论任何动作拉起服务，在 onStartCommand 第一行必须无条件完成 startForeground 绑定！
        // 彻底根除因任何 action 分支提前 return 导致系统 5 秒倒计时超时
        // 爆出 ForegroundServiceDidNotStartInTimeException 强杀闪退！
        if (!promoteToForeground()) {
            Log.e(TAG, "Failed to promote service to foreground, stopping service to prevent system kill")
            isRunning = false
            return START_NOT_STICKY
        }

        isRunning = true

        if (intent?.action == ACTION_SYNC_LOCKS) {
            if (storage.loadWakeLock()) {
                acquireWakeAndWifiLocks()
            } else {
                releaseWakeAndWifiLocks()
            }
            return START_STICKY
        }

        acquireWakeAndWifiLocks()

        val host = intent?.getStringExtra(EXTRA_BROKER)
        val count = intent?.getLongExtra(EXTRA_COUNT, -1L) ?: -1L
        val topic = intent?.getStringExtra(EXTRA_TOPIC)
        if (!host.isNullOrBlank()) currentBrokerHost = host
        if (count >= 0L) totalPacketCount = count
        if (topic != null) latestMessageTopic = topic

        refreshNotification()

        serviceScope.launch {
            ensureMqttConnected(applicationContext)
        }
        startHeartbeatLoop()
        AlarmPulseReceiver.scheduleNextPulse(this)

        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout(startId, fgsType)
    }

    private fun handleForegroundTimeout(startId: Int, fgsType: Int? = null) {
        Log.w(TAG, "Foreground service timeout reached (startId=$startId, fgsType=$fgsType), stopping foreground service")
        isRunning = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf(startId)
    }

    /**
     * 具备双重降级容灾的生产级前台晋升：
     * 1. Android 14+ (API 34+) 优先使用 FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING，失败时降级至 SPECIAL_USE；
     * 2. Android 13 及以下直接调用兼容模式 startForeground；
     * 3. 若所有尝试均被系统拒绝，立即调用 stopSelf() 杜绝 5 秒超时触发 ForegroundServiceDidNotStartInTimeException。
     */
    private fun promoteToForeground(): Boolean {
        createNotificationChannel(this)
        val notification = buildForegroundNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                )
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Failed startForeground with remoteMessaging type, falling back to specialUse", e)
            }
            return try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                true
            } catch (e: Exception) {
                Log.e(TAG, "Fatal: Unable to startForeground with remoteMessaging or specialUse", e)
                stopSelf()
                false
            }
        }
        return try {
            startForeground(NOTIFICATION_ID, notification)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Fatal: Unable to startForeground under legacy mode", e)
            stopSelf()
            false
        }
    }

    private fun acquireWakeAndWifiLocks() {
        if (!storage.loadWakeLock()) {
            releaseWakeAndWifiLocks()
            return
        }
        synchronized(lockSync) {
            try {
                if (wakeLock == null) {
                    val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                    wakeLock = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "MqttAssistant:KeepAliveLock"
                    ).apply {
                        setReferenceCounted(false)
                    }
                }
                wakeLock?.let {
                    if (!it.isHeld) {
                        it.acquire(24 * 60 * 60 * 1000L) // 24小时长期保活
                        Log.d(TAG, "Acquired PARTIAL_WAKE_LOCK")
                    }
                }

                if (wifiLock == null) {
                    val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    wifiLock = wifiManager?.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "MqttAssistant:WifiKeepAliveLock"
                    )?.apply {
                        setReferenceCounted(false)
                    }
                }
                wifiLock?.let {
                    if (!it.isHeld) {
                        it.acquire()
                        Log.d(TAG, "Acquired WIFI_MODE_FULL_HIGH_PERF Lock")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error acquiring wake/wifi locks", e)
            }
        }
    }

    private fun releaseWakeAndWifiLocks() {
        synchronized(lockSync) {
            try {
                wakeLock?.let {
                    if (it.isHeld) it.release()
                }
                wakeLock = null
                wifiLock?.let {
                    if (it.isHeld) it.release()
                }
                wifiLock = null
                Log.d(TAG, "Released wake and wifi locks")
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing locks", e)
            }
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(15_000L) // 每 15 秒检查并刷新一次活跃心跳
                try {
                    // 1. 遵循 WakeLock 开关策略：开启则确保持有，关闭则释放
                    if (storage.loadWakeLock()) {
                        acquireWakeAndWifiLocks()
                    } else {
                        releaseWakeAndWifiLocks()
                    }

                    // 2. 探活底层 Socket 心跳
                    MqttClientManager.pingOrKeepAlive()

                    // 3. 后台守护机制：若长连接在后台意外断开，立即独立自动拉起！
                    if (!MqttClientManager.isConnected && !MqttClientManager.isConnecting) {
                        Log.d(TAG, "Background Guardian: detected MQTT disconnected, attempting reconnect...")
                        val result = ensureMqttConnected(applicationContext)
                        if (result.isSuccess) {
                            Log.d(TAG, "Background Guardian: Reconnect succeeded!")
                        } else {
                            Log.w(TAG, "Background Guardian: Reconnect failed: ${result.exceptionOrNull()?.message}")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Heartbeat iteration failed", e)
                }
            }
        }
    }

    private fun refreshNotification() {
        try {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.notify(NOTIFICATION_ID, buildForegroundNotification(this))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh notification", e)
        }
    }

    /**
     * 动态监听屏幕状态变化：
     * 1. 息屏瞬间：立即主动发送探活 PINGREQ，并排期 15 秒精准心跳，确保进入休眠时链路表项处于最新活跃状态；
     * 2. 亮屏/解锁瞬间：0ms 探活并自愈重连，保障用户点亮手机瞬间即可收发消息。
     */
    private fun registerScreenStateReceiver() {
        if (screenReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        Log.d(TAG, "Screen OFF: proactive MQTT ping and scheduling pulse")
                        serviceScope.launch {
                            try {
                                if (MqttClientManager.isConnected) {
                                    MqttClientManager.pingOrKeepAlive()
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Screen OFF ping error", e)
                            }
                        }
                        AlarmPulseReceiver.scheduleNextPulse(this@MqttBackgroundService, 15_000L)
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        Log.d(TAG, "Screen ON / USER PRESENT: zero-delay active check and healing")
                        serviceScope.launch {
                            try {
                                if (!MqttClientManager.isConnected && !MqttClientManager.isConnecting) {
                                    ensureMqttConnected(applicationContext)
                                } else if (MqttClientManager.isConnected) {
                                    MqttClientManager.pingOrKeepAlive()
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Screen ON check error", e)
                            }
                        }
                    }
                }
            }
        }
        try {
            registerReceiver(screenReceiver, filter)
            Log.d(TAG, "Registered screen state receiver")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register screenReceiver", e)
        }
    }

    private fun unregisterScreenStateReceiver() {
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
                Log.d(TAG, "Unregistered screen state receiver")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister screenReceiver", e)
            }
            screenReceiver = null
        }
    }

    private var serviceNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastDefaultNetworkHandle: Long? = null
    @Volatile
    private var hadNetworkLost: Boolean = false
    @Volatile
    private var lastServiceSwitchTimestamp: Long = 0L

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val newHandle = network.networkHandle
                    val prevHandle = lastDefaultNetworkHandle
                    val networkLostPreviously = hadNetworkLost
                    lastDefaultNetworkHandle = newHandle
                    hadNetworkLost = false

                    val shouldReconnect = (prevHandle != null && prevHandle != newHandle) || networkLostPreviously
                    if (shouldReconnect && !MqttClientManager.isUiActive) {
                        val now = System.currentTimeMillis()
                        if (now - lastServiceSwitchTimestamp > 2000L) {
                            lastServiceSwitchTimestamp = now
                            Log.i(
                                TAG,
                                "Background Service: Default network available ($prevHandle -> $newHandle, lost=$networkLostPreviously). Reconnecting..."
                            )
                            serviceScope.launch {
                                try {
                                    MqttClientManager.disconnect()
                                } catch (_: Exception) {}
                                ensureMqttConnected(applicationContext)
                            }
                        }
                    }
                }

                override fun onLost(network: Network) {
                    if (network.networkHandle == lastDefaultNetworkHandle) {
                        hadNetworkLost = true
                    }
                }
            }
            serviceNetworkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
            Log.d(TAG, "Registered service default network callback")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback in service", e)
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            serviceNetworkCallback?.let { cm?.unregisterNetworkCallback(it) }
            serviceNetworkCallback = null
            lastDefaultNetworkHandle = null
            hadNetworkLost = false
            Log.d(TAG, "Unregistered service network callback")
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        AlarmPulseReceiver.cancelPulse(this)
        unregisterScreenStateReceiver()
        unregisterNetworkCallback()
        heartbeatJob?.cancel()
        serviceScope.cancel()
        MqttClientManager.removeMessageListener(backgroundMessageListener)
        releaseWakeAndWifiLocks()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
