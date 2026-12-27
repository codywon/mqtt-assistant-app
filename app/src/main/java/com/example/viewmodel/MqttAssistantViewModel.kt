package com.example.viewmodel

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PowerManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.util.Log
import com.example.util.AutoExportHelper
import com.example.util.ArchivedExcelReader
import com.example.util.AutoStartUtil
import com.example.util.BackupData
import com.example.util.ConfigBackupHelper
import com.example.util.AppUpdateManager
import com.example.util.UpdateCheckResult
import com.example.util.UpdateInfo
import java.io.File
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiAgentClient
import com.example.ai.SIAgentToolRegistry
import com.example.data.MqttStorageRepository
import com.example.model.AiAgentConfig
import com.example.model.AiChatMessage
import com.example.model.AiChatSession
import com.example.model.AppScreen
import com.example.model.BrokerProfile
import com.example.model.MqttConnectionState
import com.example.model.MqttLogPacket
import com.example.model.MqttServerConfig
import com.example.model.ProtocolKnowledge
import com.example.model.PublishHistoryItem
import com.example.model.PublishPreset
import com.example.model.SubscriptionItem
import com.example.mqtt.MqttClientManager
import com.example.service.MqttBackgroundService
import com.example.util.ExcelExportHelper
import com.example.util.ExportPacketItem
import com.example.util.MqttTopicUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.concurrent.atomic.AtomicLong
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 现场主动巡检与异常预警雷达数据模型
 */
data class LiveHealthWatchdogState(
    val activeGatewayCount: Int = 0,
    val packetRatePerMin: Int = 0,
    val anomalyCount: Int = 0,
    val anomalies: List<WatchdogAnomaly> = emptyList(),
    val isHealthy: Boolean = true
)

data class WatchdogAnomaly(
    val id: String,
    val topic: String,
    val reason: String,
    val timestamp: String,
    val rawPacket: MqttLogPacket
)

class MqttAssistantViewModel(application: Application) : AndroidViewModel(application) {

    private val storage = MqttStorageRepository(application)

    private val _currentScreen = MutableStateFlow(AppScreen.LiveLogs)
    val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()

    private val _toastEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val toastEvent: SharedFlow<String> = _toastEvent.asSharedFlow()

    // --- Multi-Broker Cluster Management ---
    val brokerProfiles = MutableStateFlow<List<BrokerProfile>>(storage.loadBrokerProfiles())
    val activeBrokerId = MutableStateFlow<String>(storage.loadActiveBrokerId())

    // --- Production Connection State & Auto-Reconnect ---
    val connectionState = MutableStateFlow(MqttConnectionState.DISCONNECTED)
    val reconnectAttempt = MutableStateFlow(0)
    val reconnectCountdown = MutableStateFlow(0)
    private var reconnectJob: Job? = null
    private val packetSeqCounter = AtomicLong(0L)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    val isForegroundKeepAliveRunning = MutableStateFlow(false)
    val isBatteryOptimizationIgnored = MutableStateFlow(false)
    val isAllFilesAccessGranted = MutableStateFlow(false)

    // --- Live Packet Log States (Backed by SQLite Database, Chronological Order: Newest at Bottom) ---
    val livePackets = MutableStateFlow<List<MqttLogPacket>>(emptyList())
    val packetOverflowCount = com.example.data.MemoryPacketStore.overflowCount
    val selectedTopicFilter = MutableStateFlow("全部主题")
    val selectedPacket = MutableStateFlow<MqttLogPacket?>(null)
    val searchQuery = MutableStateFlow("")
    val filterQos = MutableStateFlow<Int?>(null)
    val isRecordingPaused = MutableStateFlow(false)
    val payloadViewMode = MutableStateFlow("TEXT") // TEXT, HEX, JSON
    val logFilterQuery = MutableStateFlow("")
    val logSelectedCategory = MutableStateFlow("全部")
    val isJsonPrettyFormat = MutableStateFlow(true)
    val filterJsonOnly = MutableStateFlow(false)

    // --- TSL 物模型协议解析引擎状态 ---
    val tslProtocols = MutableStateFlow<List<com.example.model.TslProtocol>>(emptyList())
    val tslParseResults = MutableStateFlow<Map<String, com.example.model.TslParseResult>>(emptyMap()) // packetId -> result

    // --- PC-Grade Topic Filters (Persistent: Include / Exclude) ---
    val includeTopicFilters = MutableStateFlow<List<String>>(storage.loadIncludeTopicFilters())
    val excludeTopicFilters = MutableStateFlow<List<String>>(storage.loadExcludeTopicFilters())

    // --- AI 实时雷达动态哨兵布控状态 ---
    val activeRadarTrap = MutableStateFlow<com.example.model.DynamicRadarTrap?>(null)
    val isRadarFilterOnly = MutableStateFlow(false)

    // --- Production Background Filter Pipeline (150ms Debounced, Zero Main-Thread Load, 120Hz Smoothness) ---
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val filteredLivePackets: StateFlow<List<MqttLogPacket>> = combine(
        livePackets,
        logFilterQuery.debounce(150L),
        includeTopicFilters,
        excludeTopicFilters,
        isRadarFilterOnly
    ) { packets, query, incFilters, excFilters, radarOnly ->
        val q = query.trim()
        val hasRules = incFilters.isNotEmpty() || excFilters.isNotEmpty()
        if (q.isEmpty() && !hasRules && !radarOnly) {
            packets
        } else {
            withContext(Dispatchers.Default) {
                packets.filter { packet ->
                    if (radarOnly && !packet.isRadarIntercepted) {
                        return@filter false
                    }
                    val matchesAllowed = !hasRules || MqttTopicUtil.isTopicAllowed(packet.topic, incFilters, excFilters)
                    val matchesQuery = q.isEmpty() ||
                            packet.topic.contains(q, ignoreCase = true) ||
                            packet.payload.contains(q, ignoreCase = true)
                    matchesAllowed && matchesQuery
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // --- Subscriptions State (Persistent) ---
    val subscriptions = MutableStateFlow<List<SubscriptionItem>>(storage.loadSubscriptions())
    val newSubTopic = MutableStateFlow("")
    val newSubQos = MutableStateFlow(0)
    val subSearchQuery = MutableStateFlow("")
    // 跟踪各订阅已接收过初始保留消息的订阅 ID（用于 retainHandling = 1 策略）
    private val receivedInitialRetainSubIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // --- Publish State (Persistent) ---
    val publishPresets = MutableStateFlow<List<PublishPreset>>(storage.loadPublishPresets())
    val activePresetId = MutableStateFlow<String?>("p0")
    val presetSearchQuery = MutableStateFlow("")

    val publishTopic = MutableStateFlow("college/breaker/control/THFC012CCCBDDC")
    val publishQos = MutableStateFlow(0)
    val publishRetain = MutableStateFlow(false)
    val publishFormat = MutableStateFlow("TEXT") // TEXT or HEX
    val publishPayload = MutableStateFlow("{\n  \"schema_version\": 1,\n  \"action\": \"set_config\",\n  \"config_reset\": false\n}")
    val isPublishing = MutableStateFlow(false)
    val publishFeedback = MutableStateFlow<String?>(null)
    val publishHistory = MutableStateFlow<List<PublishHistoryItem>>(emptyList())

    // --- Server & Node Configuration ---
    val serverConfig = MutableStateFlow(
        run {
            val initialActiveId = storage.loadActiveBrokerId()
            val initialProfiles = storage.loadBrokerProfiles()
            val initialBroker = initialProfiles.find { it.id == initialActiveId } ?: initialProfiles.firstOrNull()
            if (initialBroker != null) {
                MqttServerConfig(
                    activeProfileId = initialBroker.id,
                    host = initialBroker.host,
                    port = initialBroker.port,
                    clientId = initialBroker.clientId,
                    username = initialBroker.username,
                    password = initialBroker.password,
                    protocol = initialBroker.protocol,
                    cleanSession = initialBroker.cleanSession,
                    tlsEnabled = initialBroker.tlsEnabled,
                    keepAlive = initialBroker.keepAlive,
                    autoReconnect = storage.loadAutoReconnect(),
                    reconnectIntervalSeconds = storage.loadReconnectInterval(),
                    maxReconnectAttempts = storage.loadMaxReconnectAttempts(),
                    autoRotate = storage.loadAutoRotate(),
                    autoExportExcel = storage.loadAutoExportExcel(),
                    bufferThreshold = storage.loadBufferThreshold(),
                    backgroundKeepAliveEnabled = storage.loadBackgroundKeepAlive(),
                    wakeLockEnabled = storage.loadWakeLock(),
                    autoStartEnabled = storage.loadAutoStartEnabled(),
                    processGuardEnabled = storage.loadProcessGuardEnabled()
                )
            } else {
                MqttServerConfig(
                    activeProfileId = "",
                    host = "",
                    port = 1883,
                    clientId = "android_client_" + (1000..9999).random(),
                    username = "",
                    password = "",
                    protocol = "MQTT 3.1.1",
                    cleanSession = true,
                    tlsEnabled = false,
                    keepAlive = 60,
                    autoReconnect = storage.loadAutoReconnect(),
                    reconnectIntervalSeconds = storage.loadReconnectInterval(),
                    maxReconnectAttempts = storage.loadMaxReconnectAttempts(),
                    autoRotate = storage.loadAutoRotate(),
                    autoExportExcel = storage.loadAutoExportExcel(),
                    bufferThreshold = storage.loadBufferThreshold(),
                    backgroundKeepAliveEnabled = storage.loadBackgroundKeepAlive(),
                    wakeLockEnabled = storage.loadWakeLock(),
                    autoStartEnabled = storage.loadAutoStartEnabled(),
                    processGuardEnabled = storage.loadProcessGuardEnabled()
                )
            }
        }
    )
    val isPasswordVisible = MutableStateFlow(false)
    val isSavingSettings = MutableStateFlow(false)
    private var isManualDisconnecting = false
    private val incomingPacketChannel = Channel<MqttLogPacket>(capacity = Channel.UNLIMITED)

    // --- AI SI Agent & Protocol Clarification State ---
    private val toolRegistry = SIAgentToolRegistry(
        storage = storage,
        context = application,
        livePacketsProvider = { livePackets.value },
        tslParseResultsProvider = { tslParseResults.value },
        tslProtocolsProvider = { tslProtocols.value },
        onMessagePublished = { topic, qos, _, payload ->
            viewModelScope.launch(Dispatchers.Main) {
                val dotColor = when (qos) {
                    0 -> 0xFFF59E0B
                    1 -> 0xFF10B981
                    else -> 0xFF3980F4
                }
                val newHistory = PublishHistoryItem(
                    id = UUID.randomUUID().toString(),
                    topic = topic,
                    qos = qos,
                    timestamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()),
                    payload = payload,
                    dotColorHex = dotColor
                )
                publishHistory.update { listOf(newHistory) + it }
                showToast("Agent 已向 $topic 成功下发报文")
            }
        },
        onDeployRadarTrap = { trap ->
            viewModelScope.launch(Dispatchers.Main) {
                deployRadarTrap(trap)
                showToast("🤖 AI 哨兵已布控: ${trap.conditionDesc}")
            }
        },
        onClearRadarTrap = {
            viewModelScope.launch(Dispatchers.Main) {
                clearRadarTrap()
                showToast("已撤销 AI 雷达哨兵布控")
            }
        },
        activeRadarTrapProvider = { activeRadarTrap.value },
        onTslProtocolSaved = { protocol ->
            saveTslProtocol(protocol)
        },
        onSetTslKeyIndicator = { protocolQuery, fieldQuery ->
            setTslProtocolKeyIndicator(protocolQuery, fieldQuery)
        },
        onProtocolKnowledgeSaved = { item ->
            viewModelScope.launch(Dispatchers.IO) {
                tryExtractAndSaveEmbeddedTsl(item)
                val updatedKnowledge = storage.loadAllProtocolKnowledge()
                val updatedTsl = storage.loadEnabledTslProtocols()
                withContext(Dispatchers.Main) {
                    protocolKnowledgeList.value = updatedKnowledge
                    tslProtocols.value = updatedTsl
                    reparseAllLivePacketsWithTsl()
                }
            }
        }
    )
    private val aiAgentClient = AiAgentClient(toolRegistry)

    val aiConfig = MutableStateFlow<AiAgentConfig>(storage.loadAiConfig())
    val aiSessions = MutableStateFlow<List<AiChatSession>>(emptyList())
    val currentSessionId = MutableStateFlow<String>("default")
    val aiMessages = MutableStateFlow<List<AiChatMessage>>(emptyList())
    val protocolKnowledgeList = MutableStateFlow<List<ProtocolKnowledge>>(emptyList())
    val isAiResponding = MutableStateFlow(false)
    val currentAiThinkingText = MutableStateFlow("")
    val currentAiActionStatus = MutableStateFlow("")
    val pendingAiPromptQueue = MutableStateFlow<List<String>>(emptyList())
    private var aiJob: Job? = null
    private val aiRequestToken = AtomicLong(0L)

    // --- 场景 1: 单条报文 AI 结构化透视与逆向解码状态 ---
    val inspectingPacket = MutableStateFlow<MqttLogPacket?>(null)
    val packetInspectionResult = MutableStateFlow<String>("")
    val isPacketInspecting = MutableStateFlow(false)
    val packetInspectionThinking = MutableStateFlow("")
    private var packetInspectJob: Job? = null
    private val packetInspectToken = AtomicLong(0L)

    // --- 场景 3: 现场主动巡检与异常预警雷达状态 (深度联动 TSL 物模型越限报警) ---
    val liveHealthWatchdogState: StateFlow<LiveHealthWatchdogState> = combine(
        livePackets,
        tslParseResults
    ) { packets, parseResults ->
        computeHealthWatchdogState(packets, parseResults)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), LiveHealthWatchdogState())

    init {
        // 纯内存分层架构：启动时彻底清除旧版本遗留的 SQLite 实时报文，杜绝任何旧数据干扰
        viewModelScope.launch(Dispatchers.IO) {
            storage.clearAllPackets()

            var savedSessions = storage.loadAllAiSessions()
            if (savedSessions.isEmpty()) {
                val initialSession = AiChatSession(id = "default", title = "新会话")
                storage.saveAiSession(initialSession)
                savedSessions = listOf(initialSession)
            }
            val activeSessionId = savedSessions.first().id
            val savedAiMsgs = storage.loadAiMessages(activeSessionId, 100)
            val savedProtocols = storage.loadAllProtocolKnowledge()

            // 彻底遵从用户需求：绝不强制自动注入对不上的预置模板！
            // 从用户已保存的协议澄清知识库中，深度同步所有合法的 TSL 物模型规则到底层微秒级执行引擎
            savedProtocols.forEach { proto ->
                tryExtractAndSaveEmbeddedTsl(proto)
            }

            val enabledTslProtos = storage.loadEnabledTslProtocols()
            val finalProtocols = storage.loadAllProtocolKnowledge()

            // 保持内存单例为单一可信源
            val currentMemoryPackets = com.example.data.MemoryPacketStore.getAll()

            withContext(Dispatchers.Main) {
                livePackets.value = currentMemoryPackets
                aiSessions.value = savedSessions
                currentSessionId.value = activeSessionId
                aiMessages.value = savedAiMsgs
                protocolKnowledgeList.value = finalProtocols
                tslProtocols.value = enabledTslProtos
            }
            if (currentMemoryPackets.isNotEmpty() && enabledTslProtos.isNotEmpty()) {
                reparseAllLivePacketsWithTsl()
            }
        }
        startPacketBatchCollector()
        setupMqttCallbacks()
        registerNetworkCallback()
        refreshStorageStats()
        checkBatteryOptimizationStatus(application)
        checkAllFilesAccessStatus(application)

        // 严密校验：若 Broker 节点为 0 或主机为空，绝不发起连接和无限重连循环
        if (brokerProfiles.value.isNotEmpty() && serverConfig.value.host.isNotBlank()) {
            connectToBroker()
            if (serverConfig.value.backgroundKeepAliveEnabled) {
                val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
                MqttBackgroundService.startKeepAlive(application, brokerHost)
                isForegroundKeepAliveRunning.value = true
            }
        } else {
            connectionState.value = MqttConnectionState.DISCONNECTED
            serverConfig.update { it.copy(isConnected = false) }
        }
    }

    private var packetCollectorJob: Job? = null

    /**
     * 高性能报文聚合通道（40ms 窗口批处理）：
     * 无论瞬间并发冲刷多少条报文，聚合在 40ms 窗口（对应手机 60Hz/120Hz 丝滑刷新率）内合并更新：
     * 1. 批量触发一次 StateFlow 发射，彻底消除 Compose 重组雪崩和滚动条剧烈打断闪屏；
     * 2. 单次事务批量写入 SQLite 数据库，消除磁盘锁竞争与卡顿；
     * 3. 批量聚合订阅主题消息计数。
     */
    private fun startPacketBatchCollector() {
        packetCollectorJob?.cancel()
        packetCollectorJob = viewModelScope.launch(Dispatchers.Default) {
            val batch = mutableListOf<MqttLogPacket>()
            var lastEmitTime = 0L
            while (isActive) {
                try {
                    val firstPacket = incomingPacketChannel.receiveCatching().getOrNull() ?: break
                    batch.add(firstPacket)

                    // 抽干当前通道中已排队的消息
                    while (batch.size < 200) {
                        val next = incomingPacketChannel.tryReceive().getOrNull() ?: break
                        batch.add(next)
                    }

                    // 60Hz 帧率边界平滑对齐：
                    // 若空闲已久（距上次发射 >= 16ms），立即 0ms 发射，毫无迟滞感；
                    // 若处于高并发密集冲刷期（距上次发射 < 16ms），微让步对齐单帧渲染节拍并吸收新消息，
                    // 彻底杜绝主线程每秒上百次重组雪崩与滚动掉帧闪屏！
                    val now = System.currentTimeMillis()
                    val elapsed = now - lastEmitTime
                    if (elapsed < 16) {
                        val waitMs = 16 - elapsed
                        delay(waitMs)
                        while (batch.size < 200) {
                            val next = incomingPacketChannel.tryReceive().getOrNull() ?: break
                            batch.add(next)
                        }
                    }
                    lastEmitTime = System.currentTimeMillis()

                    val currentBatch = batch.toList()
                    batch.clear()
                    val maxBuffer = serverConfig.value.bufferThreshold

                    // 1. TSL 物模型与 AI 哨兵雷达拦截判定（在后台协程池中统一并行计算）
                    val protos = tslProtocols.value
                    val trap = activeRadarTrap.value
                    var newlyInterceptedCount = 0
                    val parsedTslBatchMap = mutableMapOf<String, com.example.model.TslParseResult>()

                    val processedBatch = currentBatch.map { pkt ->
                        val tslRes = if (protos.isNotEmpty()) {
                            try {
                                com.example.engine.TslParseEngine.tryParse(
                                    topic = pkt.topic,
                                    payload = pkt.payload,
                                    category = pkt.category,
                                    protocols = protos
                                )
                            } catch (e: Exception) {
                                Log.w("MqttAssistantViewModel", "TSL parse exception on packet ${pkt.id}", e)
                                null
                            }
                        } else null

                        if (tslRes != null) {
                            parsedTslBatchMap[pkt.id] = tslRes
                        }

                        val isHit = if (trap != null) {
                            try {
                                val hit = com.example.engine.TslParseEngine.evaluateTrap(pkt.topic, pkt.payload, tslRes, trap)
                                if (hit) newlyInterceptedCount++
                                hit
                            } catch (e: Exception) {
                                false
                            }
                        } else false

                        if (isHit) pkt.copy(isRadarIntercepted = true) else pkt
                    }

                    if (newlyInterceptedCount > 0 && trap != null) {
                        activeRadarTrap.update { it?.copy(capturedCount = it.capturedCount + newlyInterceptedCount) }
                    }

                    // 2. 纯内存高速环形存储 (零 SQLite 写入，零闪存磨损)
                    val allPackets = com.example.data.MemoryPacketStore.addPackets(processedBatch, maxBuffer)

                    // 3. 在后台线程预计算并合并 TSL 结果字典，彻底将主线程从解析循环与集合修剪中解放出来
                    val updatedTslResults: Map<String, com.example.model.TslParseResult>? = if (parsedTslBatchMap.isNotEmpty()) {
                        val currentMap = tslParseResults.value.toMutableMap()
                        currentMap.putAll(parsedTslBatchMap)
                        if (currentMap.size > maxBuffer * 2) {
                            val liveIds = allPackets.map { it.id }.toSet()
                            currentMap.keys.retainAll(liveIds)
                        }
                        currentMap
                    } else null

                    val topicCounts = processedBatch.groupBy { it.topic }

                    withContext(Dispatchers.Main) {
                        livePackets.value = allPackets
                        if (updatedTslResults != null) {
                            tslParseResults.value = updatedTslResults
                        }

                        subscriptions.update { list ->
                            list.map { sub ->
                                if (sub.isEnabled) {
                                    val matchedCount = topicCounts.entries.sumOf { (topic, packets) ->
                                        if (MqttTopicUtil.matchesMqttTopic(sub.topic, topic)) packets.size else 0
                                    }
                                    if (matchedCount > 0) {
                                        sub.copy(
                                            msgCount = sub.msgCount + matchedCount,
                                            lastTimeText = "刚刚"
                                        )
                                    } else sub
                                } else sub
                            }
                        }
                    }
                    refreshStorageStats()

                    // 4. 满额自动导出 Excel 归档检查 (受系统设置 autoExportExcel 开关管控)
                    if (serverConfig.value.autoExportExcel) {
                        try {
                            AutoExportHelper.checkAndExportFromMemory(
                                context = getApplication(),
                                bufferThreshold = maxBuffer,
                                clientId = serverConfig.value.clientId
                            ) { exportedCount, _ ->
                                packetSeqCounter.set(0L)
                                viewModelScope.launch(Dispatchers.Main) {
                                    livePackets.value = com.example.data.MemoryPacketStore.getAll()
                                    showToast("已自动将 $exportedCount 条报文归档为 Excel (存至 Download 目录)")
                                }
                                refreshStorageStats()
                            }
                        } catch (e: Exception) {
                            Log.w("MqttAssistantViewModel", "Auto export check failed", e)
                        }
                    }

                    // 5. 更新通知栏
                    if (MqttBackgroundService.isRunning) {
                        try {
                            val lastPacket = currentBatch.lastOrNull()
                            if (lastPacket != null) {
                                val host = serverConfig.value.host
                                val brokerLabel = if (host.isNotBlank()) "${host}:${serverConfig.value.port}" else ""
                                MqttBackgroundService.updateNotification(
                                    context = getApplication(),
                                    brokerHost = brokerLabel,
                                    count = packetSeqCounter.get(),
                                    latestTopic = lastPacket.topic
                                )
                            }
                        } catch (e: Exception) {
                            Log.w("MqttAssistantViewModel", "Notification update failed", e)
                        }
                    }
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e("MqttAssistantViewModel", "Packet batch collector encountered unexpected error, continuing stream", e)
                }
            }
        }
    }

    @Volatile private var lastDefaultNetworkHandle: Long? = null
    @Volatile private var hadNetworkLost: Boolean = false

    private fun registerNetworkCallback() {
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val handle = network.networkHandle
                    val prevHandle = lastDefaultNetworkHandle
                    val networkChanged = prevHandle != null && prevHandle != handle
                    val recoveredFromLoss = hadNetworkLost
                    lastDefaultNetworkHandle = handle
                    hadNetworkLost = false

                    if (!networkChanged && !recoveredFromLoss) {
                        return
                    }
                    val cfg = serverConfig.value
                    if (isManualDisconnecting || !cfg.autoReconnect || brokerProfiles.value.isEmpty() || cfg.host.isBlank()) {
                        return
                    }

                    if (networkChanged && cfg.isConnected) {
                        Log.i("MqttAssistantViewModel", "Default network switched ($prevHandle -> $handle). Reconnecting to heal TCP socket...")
                        viewModelScope.launch(Dispatchers.IO) {
                            try {
                                MqttClientManager.disconnect()
                            } catch (_: Exception) {}
                            withContext(Dispatchers.Main) {
                                startAutoReconnectLoop(isImmediate = true)
                            }
                        }
                    } else if (!cfg.isConnected) {
                        Log.d("MqttAssistantViewModel", "Default network available/recovered ($handle), triggering reconnect...")
                        viewModelScope.launch(Dispatchers.Main) {
                            startAutoReconnectLoop(isImmediate = true)
                        }
                    }
                }

                override fun onLost(network: Network) {
                    if (lastDefaultNetworkHandle == null || network.networkHandle == lastDefaultNetworkHandle) {
                        hadNetworkLost = true
                    }
                }
            }
            networkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w("MqttAssistantViewModel", "Failed to register NetworkCallback", e)
        }
    }

    private fun setupMqttCallbacks() {
        MqttClientManager.onMessageReceived = onMessage@ { topic, qos, payloadBytes, retain ->
            val timeStr = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())
            val payloadString = MqttTopicUtil.decodeMqttPayload(payloadBytes).first
            val seqNumber = packetSeqCounter.incrementAndGet()
            val seq = "#%04d".format(seqNumber)

            val matchingSubs = subscriptions.value.filter { sub ->
                sub.isEnabled && MqttTopicUtil.matchesMqttTopic(sub.topic.trim(), topic.trim())
            }
            val matchingSub = matchingSubs.firstOrNull()

            // MQTT Retain Handling 策略智能过滤 (在客户端实现 MQTT 5.0 保留消息过滤规范)
            if (retain) {
                // 只要命中任何一个明确配置了 "2: 不发保留" 的订阅，均优先予以丢弃过滤
                if (matchingSubs.any { it.retainHandling == 2 }) {
                    return@onMessage
                }

                if (matchingSub != null) {
                    when (matchingSub.retainHandling) {
                        2 -> {
                            // 策略 2: 不发送/不接收保留消息 (直接过滤丢弃历史保留消息，避免历史数据刷屏)
                            return@onMessage
                        }
                        1 -> {
                            // 策略 1: 仅初次发送 (每个订阅仅允许放行首条历史保留消息，后续过滤)
                            if (receivedInitialRetainSubIds.contains(matchingSub.id)) {
                                return@onMessage
                            }
                            receivedInitialRetainSubIds.add(matchingSub.id)
                        }
                        0 -> {
                            // 策略 0: 建立时发送保留消息 (全量接收放行)
                        }
                    }
                }
            }
            val dotColor = matchingSub?.dotColorHex ?: 0xFF10B981
            val cat = matchingSub?.name?.ifBlank { null } ?: topic.substringBefore('/')

            val packet = MqttLogPacket(
                id = UUID.randomUUID().toString(),
                topic = topic,
                qos = qos,
                packetSeq = seq,
                timestamp = timeStr,
                payload = payloadString,
                devInfo = "SUB · ${payloadBytes.size}B" + if (retain) " · Retain" else "",
                sizeText = "${payloadBytes.size}B",
                category = cat,
                dotColorHex = dotColor
            )

            // 发送到高性能聚合管道，无阻塞极速返回
            incomingPacketChannel.trySend(packet)
        }

        MqttClientManager.onConnectionStateChanged = { isConn, cause ->
            if (isConn) {
                isManualDisconnecting = false
                connectionState.value = MqttConnectionState.CONNECTED
                receivedInitialRetainSubIds.clear()
                serverConfig.update { it.copy(isConnected = true) }
                reconnectAttempt.value = 0
                reconnectCountdown.value = 0
                persistCurrentActiveBrokerProfile()
                // Auto-subscribe all enabled subscriptions on the connected broker using batch API
                viewModelScope.launch {
                    val activeSubs = subscriptions.value.filter { it.isEnabled }
                    MqttClientManager.subscribeBatch(activeSubs.map { it.topic to it.qos })
                }
                // Auto start foreground keepalive service for persistent background connection
                if (serverConfig.value.backgroundKeepAliveEnabled) {
                    val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
                    MqttBackgroundService.startKeepAlive(getApplication(), brokerHost)
                    MqttBackgroundService.updateNotification(
                        context = getApplication(),
                        brokerHost = brokerHost,
                        count = packetSeqCounter.get(),
                        latestTopic = null
                    )
                    isForegroundKeepAliveRunning.value = true
                }
            } else {
                connectionState.value = MqttConnectionState.DISCONNECTED
                serverConfig.update { it.copy(isConnected = false) }
                // 只要非用户主动断开且开启了自动重连，立即以 isImmediate = true 毫秒级自愈发起重连！
                if (!isManualDisconnecting && serverConfig.value.autoReconnect) {
                    startAutoReconnectLoop(isImmediate = true)
                }
            }
        }
    }

    fun connectToBroker() {
        isManualDisconnecting = false
        if (brokerProfiles.value.isEmpty() || serverConfig.value.host.isBlank()) {
            reconnectJob?.cancel()
            reconnectCountdown.value = 0
            connectionState.value = MqttConnectionState.DISCONNECTED
            serverConfig.update { it.copy(isConnected = false) }
            return
        }
        reconnectJob?.cancel()
        reconnectCountdown.value = 0
        viewModelScope.launch {
            connectionState.value = MqttConnectionState.CONNECTING
            val result = MqttClientManager.connect(serverConfig.value)
            if (result.isSuccess) {
                connectionState.value = MqttConnectionState.CONNECTED
                serverConfig.update { it.copy(isConnected = true) }
                reconnectAttempt.value = 0
                reconnectCountdown.value = 0
                val activeSubs = subscriptions.value.filter { it.isEnabled }
                if (activeSubs.isNotEmpty()) {
                    MqttClientManager.subscribeBatch(activeSubs.map { it.topic to it.qos })
                }
                if (serverConfig.value.backgroundKeepAliveEnabled) {
                    val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
                    MqttBackgroundService.startKeepAlive(getApplication(), brokerHost)
                    isForegroundKeepAliveRunning.value = true
                }
                showToast("已连接至 ${serverConfig.value.host}:${serverConfig.value.port} (已同步恢复 ${activeSubs.size} 个主题)")
            } else {
                connectionState.value = MqttConnectionState.DISCONNECTED
                serverConfig.update { it.copy(isConnected = false) }
                val errorMsg = MqttClientManager.getReadableErrorMessage(
                    result.exceptionOrNull() ?: Exception("连接失败"),
                    serverConfig.value.host,
                    serverConfig.value.port,
                    isTls = serverConfig.value.tlsEnabled
                )
                showToast("连接异常: $errorMsg")
                if (serverConfig.value.autoReconnect && brokerProfiles.value.isNotEmpty() && serverConfig.value.host.isNotBlank()) {
                    startAutoReconnectLoop()
                }
            }
        }
    }

    // Navigation
    fun navigateTo(screen: AppScreen) {
        _currentScreen.value = screen
    }

    fun showToast(message: String) {
        _toastEvent.tryEmit(message)
    }

    // ==========================================
    // Multi-Broker Management
    // ==========================================

    fun selectBroker(brokerId: String) {
        val broker = brokerProfiles.value.find { it.id == brokerId } ?: return
        activeBrokerId.value = broker.id
        storage.saveActiveBrokerId(broker.id)
        serverConfig.update {
            it.copy(
                activeProfileId = broker.id,
                host = broker.host,
                port = broker.port,
                clientId = broker.clientId,
                username = broker.username,
                password = broker.password,
                protocol = broker.protocol,
                cleanSession = broker.cleanSession,
                tlsEnabled = broker.tlsEnabled,
                keepAlive = broker.keepAlive
            )
        }
        showToast("已切换节点: ${broker.name} (${broker.host}:${broker.port})，正在连接...")
        reconnectJob?.cancel()
        reconnectAttempt.value = 0
        reconnectCountdown.value = 0
        connectToBroker()
    }

    fun switchToNextBroker() {
        val profiles = brokerProfiles.value
        if (profiles.isEmpty()) return
        if (profiles.size == 1) {
            showToast("当前节点: ${profiles.first().name} (${profiles.first().host})")
            return
        }
        val currentIndex = profiles.indexOfFirst { it.id == activeBrokerId.value }
        val nextIndex = (currentIndex + 1).coerceAtLeast(0) % profiles.size
        selectBroker(profiles[nextIndex].id)
    }

    fun persistCurrentActiveBrokerProfile() {
        val activeId = activeBrokerId.value
        storage.saveActiveBrokerId(activeId)
        val currentProfiles = brokerProfiles.value.toMutableList()
        val activeIndex = currentProfiles.indexOfFirst { it.id == activeId }
        if (activeIndex >= 0) {
            currentProfiles[activeIndex] = currentProfiles[activeIndex].copy(
                host = serverConfig.value.host,
                port = serverConfig.value.port,
                clientId = serverConfig.value.clientId,
                username = serverConfig.value.username,
                password = serverConfig.value.password,
                protocol = serverConfig.value.protocol,
                cleanSession = serverConfig.value.cleanSession,
                tlsEnabled = serverConfig.value.tlsEnabled,
                keepAlive = serverConfig.value.keepAlive
            )
            brokerProfiles.value = currentProfiles
            storage.saveBrokerProfiles(currentProfiles)
        }
    }

    fun saveOrUpdateBroker(broker: BrokerProfile) {
        brokerProfiles.update { currentList ->
            val index = currentList.indexOfFirst { it.id == broker.id }
            if (index >= 0) {
                currentList.toMutableList().apply { set(index, broker) }
            } else {
                currentList + broker
            }
        }
        storage.saveBrokerProfiles(brokerProfiles.value)

        // If this broker is currently active, sync serverConfig and reconnect
        if (broker.id == activeBrokerId.value) {
            serverConfig.update {
                it.copy(
                    host = broker.host,
                    port = broker.port,
                    clientId = broker.clientId,
                    username = broker.username,
                    password = broker.password,
                    protocol = broker.protocol,
                    cleanSession = broker.cleanSession,
                    tlsEnabled = broker.tlsEnabled,
                    keepAlive = broker.keepAlive
                )
            }
            triggerManualReconnect()
        }
        showToast("已保存 Broker 节点: ${broker.name}")
    }

    fun deleteBroker(brokerId: String) {
        val isDeletingActive = brokerId == activeBrokerId.value
        val remaining = brokerProfiles.value.filter { it.id != brokerId }
        brokerProfiles.value = remaining
        storage.saveBrokerProfiles(remaining)
        if (remaining.isEmpty()) {
            isManualDisconnecting = true
            activeBrokerId.value = ""
            storage.saveActiveBrokerId("")
            serverConfig.update {
                it.copy(
                    activeProfileId = "",
                    host = "",
                    port = 1883,
                    username = "",
                    password = "",
                    isConnected = false
                )
            }
            reconnectJob?.cancel()
            reconnectAttempt.value = 0
            reconnectCountdown.value = 0
            connectionState.value = MqttConnectionState.DISCONNECTED
            viewModelScope.launch {
                MqttClientManager.disconnect()
            }
            MqttBackgroundService.stopKeepAlive(getApplication())
            isForegroundKeepAliveRunning.value = false
            showToast("已清空所有 Broker 节点，连接引擎已停止")
        } else if (isDeletingActive) {
            selectBroker(remaining.first().id)
        } else {
            showToast("已删除 Broker 节点")
        }
    }

    // ==========================================
    // Publish Console & Presets Management
    // ==========================================

    fun selectPreset(preset: PublishPreset) {
        activePresetId.value = preset.id
        publishTopic.value = preset.topic
        publishQos.value = preset.qos
        publishRetain.value = preset.retain
        publishFormat.value = if (preset.isHex) "HEX" else "TEXT"
        publishPayload.value = preset.payload
        showToast("已载入预设: ${preset.name}")
    }

    /**
     * 解析并校验待发布的载荷内容（支持 TEXT/UTF-8 与 HEX 模式，带宏变量替换）
     * @return Pair(原始发送字节, 规范化展示文本)，若 HEX 格式非法则弹提示并返回 null
     */
    private fun parseAndValidatePublishPayload(rawPayload: String, isHexMode: Boolean): Pair<ByteArray, String>? {
        val resolved = resolvePayloadMacros(rawPayload)
        if (!isHexMode) {
            return resolved.toByteArray(Charsets.UTF_8) to resolved
        }
        val trimmed = resolved.trim()
        if (trimmed.isEmpty()) {
            showToast("HEX 载荷格式错误，请输入合法的偶数位十六进制字节")
            return null
        }
        val normalizedDelimiters = trimmed
            .replace("\r", " ")
            .replace("\n", " ")
            .replace("\t", " ")
            .replace(",", " ")
            .replace("-", " ")
        val tokens = normalizedDelimiters.split(" ").filter { it.isNotBlank() }
        if (tokens.isEmpty()) {
            showToast("HEX 载荷格式错误，请输入合法的偶数位十六进制字节")
            return null
        }
        val cleanHexTokens = tokens.map { token ->
            val stripped = if (token.startsWith("0x", ignoreCase = true)) token.substring(2) else token
            if (stripped.isEmpty() || stripped.length % 2 != 0 || !stripped.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                showToast("HEX 载荷格式错误，请输入合法的偶数位十六进制字节")
                return null
            }
            stripped
        }
        val joinedCleanHex = cleanHexTokens.joinToString("")
        val bytes = com.example.engine.TslParseEngine.hexStringToBytes(joinedCleanHex)
        if (bytes == null || bytes.isEmpty()) {
            showToast("HEX 载荷格式错误，请输入合法的偶数位十六进制字节")
            return null
        }
        val normalizedDisplay = bytes.joinToString(" ") { "%02X".format(it) }
        return bytes to normalizedDisplay
    }

    /**
     * 解析发布载荷中的动态宏占位符:
     * 1. ${timestamp} 或 ${time} -> 当前系统毫秒时间戳
     * 2. ${uuid} -> 8位唯一短随机码
     * 3. ${random(min, max)} -> 区间随机整数
     */
    fun resolvePayloadMacros(payload: String): String {
        var result = payload
        val now = System.currentTimeMillis()
        result = result.replace(Regex("""\$\{(timestamp|time)\}"""), now.toString())
        result = result.replace(Regex("""\$\{uuid\}""")) {
            UUID.randomUUID().toString().replace("-", "").take(8)
        }
        result = result.replace(Regex("""\$\{random\((\d+)\s*,\s*(\d+)\)\}""")) { match ->
            val min = match.groupValues[1].toIntOrNull() ?: 0
            val max = match.groupValues[2].toIntOrNull() ?: 100
            if (min <= max) {
                java.util.concurrent.ThreadLocalRandom.current().nextInt(min, max + 1).toString()
            } else {
                min.toString()
            }
        }
        return result
    }

    fun directPublishPreset(preset: PublishPreset) {
        val validation = MqttTopicUtil.validatePublishTopic(preset.topic)
        if (!validation.isValid) {
            showToast("发布失败: ${validation.errorMessage}")
            return
        }
        val (payloadBytes, displayPayload) = parseAndValidatePublishPayload(preset.payload, preset.isHex) ?: return

        viewModelScope.launch {
            val result = MqttClientManager.publish(
                topic = preset.topic,
                payload = payloadBytes,
                qos = preset.qos,
                retain = preset.retain
            )

            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val dotColor = when (preset.qos) {
                0 -> 0xFFF59E0B
                1 -> 0xFF10B981
                else -> 0xFF3980F4
            }
            val newHistory = PublishHistoryItem(
                id = UUID.randomUUID().toString(),
                topic = preset.topic,
                qos = preset.qos,
                timestamp = timeStr,
                payload = displayPayload,
                dotColorHex = dotColor
            )
            publishHistory.update { listOf(newHistory) + it }

            val seqNumber = packetSeqCounter.incrementAndGet()
            val packet = MqttLogPacket(
                id = UUID.randomUUID().toString(),
                topic = preset.topic,
                qos = preset.qos,
                packetSeq = "#%04d".format(seqNumber),
                timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date()),
                payload = displayPayload,
                devInfo = "PUB · ${payloadBytes.size}B" + if (result.isSuccess) " · 已送达" else " · 发送失败",
                sizeText = "${payloadBytes.size}B",
                category = preset.name.ifBlank { preset.topic.substringBefore('/') },
                dotColorHex = dotColor
            )
            val allPackets = com.example.data.MemoryPacketStore.addPacket(packet, serverConfig.value.bufferThreshold)
            livePackets.value = allPackets

            // Match against subscriptions
            subscriptions.update { list ->
                list.map { sub ->
                    if (sub.isEnabled && MqttTopicUtil.matchesMqttTopic(sub.topic, preset.topic)) {
                        sub.copy(
                            msgCount = sub.msgCount + 1,
                            lastTimeText = "刚刚"
                        )
                    } else sub
                }
            }

            if (result.isSuccess) {
                showToast("已发送: ${preset.name}")
            } else {
                showToast("发送异常: ${result.exceptionOrNull()?.message ?: "未连接 Broker"}")
            }
        }
    }

    fun saveOrUpdatePreset(preset: PublishPreset) {
        val validation = MqttTopicUtil.validatePublishTopic(preset.topic)
        if (!validation.isValid) {
            showToast("发布配置错误: ${validation.errorMessage}")
            return
        }
        publishPresets.update { currentList ->
            val existingIndex = currentList.indexOfFirst { it.id == preset.id }
            if (existingIndex >= 0) {
                currentList.toMutableList().apply { set(existingIndex, preset) }
            } else {
                listOf(preset) + currentList
            }
        }
        storage.savePublishPresets(publishPresets.value)
        showToast("已持久化保存配置: ${preset.name}")
    }

    fun deletePreset(presetId: String) {
        publishPresets.update { it.filter { p -> p.id != presetId } }
        storage.savePublishPresets(publishPresets.value)
        showToast("已删除发布配置")
    }

    fun addPreset(name: String) {
        val newPreset = PublishPreset(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "预设_${System.currentTimeMillis() % 1000}" },
            topic = publishTopic.value,
            qos = publishQos.value,
            retain = publishRetain.value,
            payload = publishPayload.value,
            isHex = publishFormat.value.equals("HEX", ignoreCase = true)
        )
        publishPresets.update { listOf(newPreset) + it }
        storage.savePublishPresets(publishPresets.value)
        activePresetId.value = newPreset.id
        showToast("已保存为新预设: ${newPreset.name}")
    }

    fun formatJson() {
        if (publishFormat.value.equals("HEX", ignoreCase = true)) {
            val (_, normalized) = parseAndValidatePublishPayload(publishPayload.value, isHexMode = true) ?: return
            publishPayload.value = normalized
            showToast("HEX 格式化成功")
            return
        }
        val current = publishPayload.value.trim()
        try {
            if (current.startsWith("{") && current.endsWith("}")) {
                val obj = JSONObject(current)
                publishPayload.value = obj.toString(2).replace("\\/", "/")
                showToast("JSON 格式化成功")
            } else if (current.startsWith("[") && current.endsWith("]")) {
                val array = JSONArray(current)
                publishPayload.value = array.toString(2).replace("\\/", "/")
                showToast("JSON 格式化成功")
            } else {
                showToast("当前载荷非 JSON 格式")
            }
        } catch (e: Exception) {
            showToast("JSON 格式错误，请检查语法")
        }
    }

    fun publishMessage() {
        val topic = publishTopic.value.trim()
        if (topic.isBlank()) {
            showToast("请输入有效发布主题")
            return
        }
        val validation = MqttTopicUtil.validatePublishTopic(topic)
        if (!validation.isValid) {
            showToast("发布主题格式错误: ${validation.errorMessage}")
            return
        }
        val isHexMode = publishFormat.value.equals("HEX", ignoreCase = true)
        val (payloadBytes, displayPayload) = parseAndValidatePublishPayload(publishPayload.value, isHexMode) ?: return

        viewModelScope.launch {
            isPublishing.value = true
            publishFeedback.value = "正在发送报文..."
            val result = MqttClientManager.publish(
                topic = topic,
                payload = payloadBytes,
                qos = publishQos.value,
                retain = publishRetain.value
            )

            // Add to history
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val dotColor = when (publishQos.value) {
                0 -> 0xFFF59E0B
                1 -> 0xFF10B981
                else -> 0xFF3980F4
            }
            val newHistory = PublishHistoryItem(
                id = UUID.randomUUID().toString(),
                topic = topic,
                qos = publishQos.value,
                timestamp = timeStr,
                payload = if (isHexMode) displayPayload else displayPayload.replace("\n", "").replace(" ", ""),
                dotColorHex = dotColor
            )
            publishHistory.update { listOf(newHistory) + it }

            // Also add to live logs
            val seqNumber = packetSeqCounter.incrementAndGet()
            val packet = MqttLogPacket(
                id = UUID.randomUUID().toString(),
                topic = topic,
                qos = publishQos.value,
                packetSeq = "#%04d".format(seqNumber),
                timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date()),
                payload = displayPayload,
                devInfo = "PUB · ${payloadBytes.size}B" + if (result.isSuccess) " · 已送达" else " · 发送失败",
                sizeText = "${payloadBytes.size}B",
                category = topic.substringBefore('/'),
                dotColorHex = dotColor
            )
            val allPackets = com.example.data.MemoryPacketStore.addPacket(packet, serverConfig.value.bufferThreshold)
            livePackets.value = allPackets

            if (result.isSuccess) {
                // If any enabled subscription matches the published topic, update stats immediately
                subscriptions.update { list ->
                    list.map { sub ->
                        if (sub.isEnabled && MqttTopicUtil.matchesMqttTopic(sub.topic, topic)) {
                            sub.copy(
                                msgCount = sub.msgCount + 1,
                                lastTimeText = "刚刚"
                            )
                        } else sub
                    }
                }
                publishFeedback.value = "已送达 Broker"
                showToast("发布成功: $topic")
            } else {
                publishFeedback.value = "发送失败"
                showToast("发布异常: ${result.exceptionOrNull()?.message ?: "连接未建立"}")
            }

            delay(1000)
            isPublishing.value = false
            publishFeedback.value = null
        }
    }

    fun clearPublishHistory() {
        publishHistory.value = emptyList()
        showToast("已清空近期发布记录")
    }

    fun resendFromHistory(item: PublishHistoryItem) {
        publishTopic.value = item.topic
        publishQos.value = item.qos
        publishPayload.value = item.payload
        showToast("已载入并准备重发: ${item.topic}")
    }

    // ==========================================
    // Subscriptions Management (Persistent & Real)
    // ==========================================

    fun toggleSubscription(id: String) {
        subscriptions.update { list ->
            list.map {
                if (it.id == id) {
                    val newState = !it.isEnabled
                    viewModelScope.launch {
                        if (newState) {
                            MqttClientManager.subscribe(it.topic, it.qos)
                        } else {
                            MqttClientManager.unsubscribe(it.topic)
                        }
                    }
                    showToast(if (newState) "已激活订阅: ${it.topic}" else "已暂停订阅: ${it.topic}")
                    it.copy(isEnabled = newState)
                } else it
            }
        }
        storage.saveSubscriptions(subscriptions.value)
    }

    fun removeSubscription(id: String) {
        val item = subscriptions.value.find { it.id == id }
        if (item != null) {
            viewModelScope.launch {
                MqttClientManager.unsubscribe(item.topic)
            }
            showToast("已删除订阅: ${item.topic}")
        }
        subscriptions.update { it.filter { sub -> sub.id != id } }
        storage.saveSubscriptions(subscriptions.value)
    }

    fun saveOrUpdateSubscription(item: SubscriptionItem, oldTopic: String? = null) {
        val validation = MqttTopicUtil.validateSubscriptionTopic(item.topic)
        if (!validation.isValid) {
            showToast("订阅配置错误: ${validation.errorMessage}")
            return
        }

        if (oldTopic != null && oldTopic != item.topic) {
            viewModelScope.launch {
                MqttClientManager.unsubscribe(oldTopic)
            }
        }

        subscriptions.update { currentList ->
            val existingIndex = currentList.indexOfFirst { it.id == item.id }
            if (existingIndex >= 0) {
                currentList.toMutableList().apply { set(existingIndex, item) }
            } else {
                listOf(item) + currentList
            }
        }
        storage.saveSubscriptions(subscriptions.value)

        viewModelScope.launch {
            if (item.isEnabled) {
                val res = MqttClientManager.subscribe(item.topic, item.qos)
                if (res.isSuccess) {
                    showToast("已持久化保存并在 Broker 激活订阅: ${item.topic} (QoS ${item.qos})")
                } else {
                    showToast("订阅失败: ${res.exceptionOrNull()?.message}")
                }
            } else {
                MqttClientManager.unsubscribe(item.topic)
                showToast("已保存订阅配置 (已暂停接收并退订)")
            }
        }
    }

    fun testPublishLoopback(targetSub: SubscriptionItem? = null) {
        if (!serverConfig.value.isConnected) {
            showToast("请先等待或点击顶部连接 Broker 再进行自测")
            return
        }
        val target = targetSub ?: subscriptions.value.firstOrNull { it.isEnabled }
        val targetTopic = if (target != null) {
            val raw = target.topic.trim()
            when {
                raw == "#" -> "testtopic/probe"
                raw.endsWith("/#") -> raw.removeSuffix("/#") + "/probe"
                raw.contains("/+/") -> raw.replace("/+/", "/probe/")
                raw.endsWith("/+") -> raw.removeSuffix("/+") + "/probe"
                else -> raw
            }
        } else {
            "testtopic/probe"
        }
        val timeNow = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())
        val testPayload = """{"event":"probe_test","target_topic":"$targetTopic","time":"$timeNow"}"""
        viewModelScope.launch {
            val result = MqttClientManager.publish(
                topic = targetTopic,
                payload = testPayload.toByteArray(Charsets.UTF_8),
                qos = target?.qos ?: 0,
                retain = false
            )
            if (result.isSuccess) {
                // Instantly register stats feedback on matching subscription
                subscriptions.update { list ->
                    list.map { sub ->
                        if (sub.isEnabled && MqttTopicUtil.matchesMqttTopic(sub.topic, targetTopic)) {
                            sub.copy(
                                msgCount = sub.msgCount + 1,
                                lastTimeText = "刚刚"
                            )
                        } else sub
                    }
                }
                showToast("自测报文已发送至 $targetTopic")
            } else {
                showToast("自测发送异常: ${result.exceptionOrNull()?.message}")
            }
        }
    }

    fun addSubscription(
        customTopic: String? = null,
        qos: Int? = null,
        dotColor: Long? = null,
        name: String = "",
        retainHandling: Int = 2
    ) {
        val topic = (customTopic ?: newSubTopic.value).trim()
        val targetQos = qos ?: newSubQos.value
        if (topic.isBlank()) {
            showToast("请输入订阅主题 (例如 testtopic/#)")
            return
        }
        val validation = MqttTopicUtil.validateSubscriptionTopic(topic)
        if (!validation.isValid) {
            showToast("订阅格式错误: ${validation.errorMessage}")
            return
        }
        val defaultColors = listOf(0xFF10B981, 0xFF2563EB, 0xFF8B5CF6, 0xFFF59E0B, 0xFF06B6D4)
        val color = dotColor ?: defaultColors[subscriptions.value.size % defaultColors.size]

        val newItem = SubscriptionItem(
            id = UUID.randomUUID().toString(),
            topic = topic,
            qos = targetQos,
            msgCount = 0,
            lastTimeText = "等待数据",
            isEnabled = true,
            dotColorHex = color,
            name = name.trim(),
            retainHandling = retainHandling
        )
        subscriptions.update { listOf(newItem) + it }
        storage.saveSubscriptions(subscriptions.value)
        newSubTopic.value = ""

        viewModelScope.launch {
            val res = MqttClientManager.subscribe(newItem.topic, newItem.qos)
            if (res.isSuccess) {
                showToast("已添加并在 Broker 激活订阅: $topic (QoS $targetQos)")
            } else {
                showToast("已保存订阅: $topic，待网络连接后自动生效")
            }
        }
    }

    // ==========================================
    // PC-Grade Include / Exclude Filter Rules
    // ==========================================

    fun addIncludeTopicFilter(pattern: String) {
        val trimmed = pattern.trim()
        if (trimmed.isBlank()) return
        val valid = MqttTopicUtil.validateSubscriptionTopic(trimmed)
        if (!valid.isValid) {
            showToast("包含主题格式错误: ${valid.errorMessage}")
            return
        }
        if (!includeTopicFilters.value.contains(trimmed)) {
            val next = includeTopicFilters.value + trimmed
            includeTopicFilters.value = next
            storage.saveIncludeTopicFilters(next)
            showToast("已添加包含条件: $trimmed")
        }
    }

    fun removeIncludeTopicFilter(index: Int) {
        val list = includeTopicFilters.value.toMutableList()
        if (index in list.indices) {
            val removed = list.removeAt(index)
            includeTopicFilters.value = list
            storage.saveIncludeTopicFilters(list)
            showToast("已移除包含条件: $removed")
        }
    }

    fun clearIncludeTopicFilters() {
        includeTopicFilters.value = emptyList()
        storage.saveIncludeTopicFilters(emptyList())
        showToast("已清空所有包含条件")
    }

    fun addExcludeTopicFilter(pattern: String) {
        val trimmed = pattern.trim()
        if (trimmed.isBlank()) return
        val valid = MqttTopicUtil.validateSubscriptionTopic(trimmed)
        if (!valid.isValid) {
            showToast("排除主题格式错误: ${valid.errorMessage}")
            return
        }
        if (!excludeTopicFilters.value.contains(trimmed)) {
            val next = excludeTopicFilters.value + trimmed
            excludeTopicFilters.value = next
            storage.saveExcludeTopicFilters(next)
            showToast("已添加排除条件: $trimmed")
        }
    }

    fun removeExcludeTopicFilter(index: Int) {
        val list = excludeTopicFilters.value.toMutableList()
        if (index in list.indices) {
            val removed = list.removeAt(index)
            excludeTopicFilters.value = list
            storage.saveExcludeTopicFilters(list)
            showToast("已移除排除条件: $removed")
        }
    }

    fun clearExcludeTopicFilters() {
        excludeTopicFilters.value = emptyList()
        storage.saveExcludeTopicFilters(emptyList())
        showToast("已清空所有排除条件")
    }

    // ==========================================
    // AI 实时雷达动态哨兵控制接口
    // ==========================================

    fun deployRadarTrap(trap: com.example.model.DynamicRadarTrap) {
        activeRadarTrap.value = trap
    }

    fun clearRadarTrap() {
        activeRadarTrap.value = null
        isRadarFilterOnly.value = false
        showToast("已撤销 AI 雷达哨兵布控")
    }

    fun toggleRadarFilterOnly() {
        isRadarFilterOnly.update { !it }
        val modeText = if (isRadarFilterOnly.value) "已切换为：仅展示 AI 雷达拦截报文" else "已恢复：全量报文流模式"
        showToast(modeText)
    }

    // ==========================================
    // Live Packets Log Management
    // ==========================================

    fun selectTopicFilter(topic: String) {
        selectedTopicFilter.value = topic
    }

    fun selectPacket(packet: MqttLogPacket) {
        selectedPacket.value = packet
    }

    fun closePacketDetail() {
        selectedPacket.value = null
    }

    fun clearPackets() {
        com.example.data.MemoryPacketStore.clear()
        // 彻底排空 Channel 管道中积压或正在并发流入的未处理报文，杜绝下一批次旧数据重新灌回
        while (incomingPacketChannel.tryReceive().isSuccess) {}
        livePackets.value = emptyList()
        selectedPacket.value = null
        tslParseResults.value = emptyMap()
        packetSeqCounter.set(0L)
        receivedInitialRetainSubIds.clear()
        viewModelScope.launch(Dispatchers.IO) {
            storage.clearAllPackets()
        }
        refreshStorageStats()
        if (MqttBackgroundService.isRunning) {
            val host = serverConfig.value.host
            val brokerLabel = if (host.isNotBlank()) "${host}:${serverConfig.value.port}" else ""
            MqttBackgroundService.updateNotification(
                context = getApplication(),
                brokerHost = brokerLabel,
                count = 0L,
                latestTopic = null
            )
        }
        showToast("已清空实时报文日志与内存缓存")
    }

    fun togglePauseRecording() {
        isRecordingPaused.value = !isRecordingPaused.value
        showToast(if (isRecordingPaused.value) "自动滚动已暂停 (可自由滑动浏览，后台正常接收)" else "已恢复自动向下滚动 (吸附最新)")
    }

    fun toggleStreamPause() {
        togglePauseRecording()
    }

    fun clearLogStream() {
        clearPackets()
    }

    fun toggleJsonPretty() {
        isJsonPrettyFormat.value = !isJsonPrettyFormat.value
    }

    fun toggleFilterJsonOnly() {
        filterJsonOnly.value = !filterJsonOnly.value
    }

    fun resendLogPacket(packet: MqttLogPacket) {
        publishTopic.value = packet.topic
        publishQos.value = packet.qos
        publishPayload.value = packet.payload
        _currentScreen.value = AppScreen.Publish
        showToast("已带入发布台并准备重发: ${packet.topic}")
    }

    fun togglePauseAllSubscriptions() {
        val anyActive = subscriptions.value.any { it.isEnabled }
        val targetState = !anyActive
        subscriptions.update { list ->
            list.map { sub ->
                viewModelScope.launch {
                    if (targetState) {
                        MqttClientManager.subscribe(sub.topic, sub.qos)
                    } else {
                        MqttClientManager.unsubscribe(sub.topic)
                    }
                }
                sub.copy(isEnabled = targetState)
            }
        }
        storage.saveSubscriptions(subscriptions.value)
        showToast(if (targetState) "已恢复全部订阅" else "已暂停全部订阅")
    }

    fun resetSubscriptionCounts() {
        subscriptions.update { list ->
            list.map { it.copy(msgCount = 0) }
        }
        storage.saveSubscriptions(subscriptions.value)
        showToast("已重置所有主题接收计数")
    }

    fun setFilterQos(qos: Int?) {
        filterQos.value = qos
    }

    fun setSearchQuery(query: String) {
        searchQuery.value = query
    }

    fun setPayloadViewMode(mode: String) {
        payloadViewMode.value = mode
    }

    // ==========================================
    // Server Config Controls
    // ==========================================

    fun updateHost(host: String) {
        serverConfig.update { it.copy(host = host) }
    }

    fun updatePort(portStr: String) {
        val p = portStr.toIntOrNull() ?: 1883
        serverConfig.update { it.copy(port = p) }
    }

    fun updateKeepAlive(kaStr: String) {
        val ka = kaStr.toIntOrNull() ?: 60
        serverConfig.update { it.copy(keepAlive = ka) }
    }

    fun updateClientId(id: String) {
        serverConfig.update { it.copy(clientId = id) }
    }

    fun generateRandomClientId() {
        val randomId = "client_mobile_" + UUID.randomUUID().toString().take(6)
        serverConfig.update { it.copy(clientId = randomId) }
        showToast("已生成客户端标识: $randomId")
    }

    fun updateUsername(u: String) {
        serverConfig.update { it.copy(username = u) }
    }

    fun updatePassword(p: String) {
        serverConfig.update { it.copy(password = p) }
    }

    fun updateProtocol(proto: String) {
        serverConfig.update { it.copy(protocol = proto) }
    }

    fun toggleCleanSession() {
        serverConfig.update { it.copy(cleanSession = !it.cleanSession) }
    }

    fun toggleAutoReconnect() {
        val next = !serverConfig.value.autoReconnect
        serverConfig.update { it.copy(autoReconnect = next) }
        storage.saveAutoReconnect(next)
    }

    fun toggleTls() {
        val next = !serverConfig.value.tlsEnabled
        val currentPort = serverConfig.value.port
        val newPort = if (next && currentPort == 1883) {
            8883
        } else if (!next && currentPort == 8883) {
            1883
        } else {
            currentPort
        }
        serverConfig.update { it.copy(tlsEnabled = next, port = newPort) }
        persistCurrentActiveBrokerProfile()
        if (next) {
            showToast("已启用 TLS 加密传输 (已智能联动安全端口 $newPort)")
        } else {
            showToast("已停用 TLS 加密传输 (已恢复普通端口 $newPort)")
        }
    }

    fun toggleAutoRotate() {
        val next = !serverConfig.value.autoRotate
        serverConfig.update { it.copy(autoRotate = next) }
        storage.saveAutoRotate(next)
    }

    fun toggleAutoExportExcel() {
        val next = !serverConfig.value.autoExportExcel
        serverConfig.update { it.copy(autoExportExcel = next) }
        storage.saveAutoExportExcel(next)
        if (next) {
            showToast("已开启满额自动导出 Excel (满 ${serverConfig.value.bufferThreshold} 条转储至 Download 目录)")
        } else {
            showToast("已关闭满额自动导出 Excel")
        }
    }

    fun updateBufferThreshold(thStr: String) {
        val th = thStr.toIntOrNull() ?: 10000
        serverConfig.update { it.copy(bufferThreshold = th) }
        storage.saveBufferThreshold(th)
    }

    fun refreshStorageStats() {
        val count = com.example.data.MemoryPacketStore.size()
        val mb = Math.round((count * 350.0 / (1024.0 * 1024.0)) * 100.0) / 100.0
        serverConfig.update { it.copy(usedSpaceMb = mb, packetCount = count) }
    }

    fun triggerManualReconnect() {
        isManualDisconnecting = false
        reconnectJob?.cancel()
        reconnectAttempt.value = 0
        reconnectCountdown.value = 0
        if (brokerProfiles.value.isEmpty() || serverConfig.value.host.isBlank()) {
            showToast("暂无可用的 Broker 节点，请先添加节点")
            connectionState.value = MqttConnectionState.DISCONNECTED
            serverConfig.update { it.copy(isConnected = false) }
            return
        }
        viewModelScope.launch {
            connectionState.value = MqttConnectionState.CONNECTING
            showToast("正在连接至 ${serverConfig.value.host}:${serverConfig.value.port}...")
            val result = MqttClientManager.connect(serverConfig.value, forceReconnect = true)
            if (result.isSuccess) {
                connectionState.value = MqttConnectionState.CONNECTED
                serverConfig.update { it.copy(isConnected = true) }
                reconnectAttempt.value = 0
                reconnectCountdown.value = 0
                val activeSubs = subscriptions.value.filter { it.isEnabled }
                if (activeSubs.isNotEmpty()) {
                    MqttClientManager.subscribeBatch(activeSubs.map { it.topic to it.qos })
                }
                if (serverConfig.value.backgroundKeepAliveEnabled) {
                    val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
                    MqttBackgroundService.startKeepAlive(getApplication(), brokerHost)
                    isForegroundKeepAliveRunning.value = true
                }
                if (packetCollectorJob?.isActive != true) {
                    startPacketBatchCollector()
                }
                if (livePackets.value.isNotEmpty() && tslParseResults.value.isEmpty() && tslProtocols.value.isNotEmpty()) {
                    reparseAllLivePacketsWithTsl()
                }
                showToast("已连接 Broker，已同步恢复 ${activeSubs.size} 个主题订阅")
            } else {
                connectionState.value = MqttConnectionState.DISCONNECTED
                serverConfig.update { it.copy(isConnected = false) }
                val errorMsg = MqttClientManager.getReadableErrorMessage(
                    result.exceptionOrNull() ?: Exception("连接失败"),
                    serverConfig.value.host,
                    serverConfig.value.port,
                    isTls = serverConfig.value.tlsEnabled
                )
                showToast("连接失败: $errorMsg")
                if (serverConfig.value.autoReconnect && !isManualDisconnecting && brokerProfiles.value.isNotEmpty() && serverConfig.value.host.isNotBlank()) {
                    startAutoReconnectLoop(isImmediate = false)
                }
            }
        }
    }

    /**
     * 自适应自动重连自愈引擎：
     * 1. 首次掉线或外部网络恢复/切回前台时，isImmediate=true 则 0 秒立即发起重连；
     * 2. 遵循用户配置的 reconnectIntervalSeconds 与 maxReconnectAttempts（0 表示不限次数）。
     */
    fun startAutoReconnectLoop(isImmediate: Boolean = false) {
        val cfg = serverConfig.value
        if (!cfg.autoReconnect || isManualDisconnecting || brokerProfiles.value.isEmpty() || cfg.host.isBlank()) {
            reconnectJob?.cancel()
            reconnectCountdown.value = 0
            connectionState.value = MqttConnectionState.DISCONNECTED
            return
        }
        val maxAttempts = cfg.maxReconnectAttempts
        if (maxAttempts > 0 && reconnectAttempt.value >= maxAttempts) {
            reconnectJob?.cancel()
            reconnectCountdown.value = 0
            connectionState.value = MqttConnectionState.DISCONNECTED
            showToast("已达到最大重连次数 ($maxAttempts 次)，请检查网络或配置后手动重连")
            return
        }

        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            connectionState.value = MqttConnectionState.RECONNECTING
            val currentAttempt = reconnectAttempt.value + 1
            reconnectAttempt.value = currentAttempt

            val baseInterval = serverConfig.value.reconnectIntervalSeconds.coerceAtLeast(1)
            val waitSec = if (isImmediate && currentAttempt <= 1) {
                0
            } else if (currentAttempt <= 1) {
                (baseInterval / 2).coerceAtLeast(1)
            } else {
                baseInterval
            }

            if (waitSec > 0) {
                for (sec in waitSec downTo 1) {
                    reconnectCountdown.value = sec
                    delay(1000)
                }
            }
            reconnectCountdown.value = 0
            connectionState.value = MqttConnectionState.CONNECTING
            val result = MqttClientManager.connect(serverConfig.value)
            if (result.isSuccess) {
                connectionState.value = MqttConnectionState.CONNECTED
                serverConfig.update { it.copy(isConnected = true) }
                reconnectAttempt.value = 0
                reconnectCountdown.value = 0
                val activeSubs = subscriptions.value.filter { it.isEnabled }
                if (activeSubs.isNotEmpty()) {
                    MqttClientManager.subscribeBatch(activeSubs.map { it.topic to it.qos })
                }
                if (serverConfig.value.backgroundKeepAliveEnabled) {
                    val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
                    MqttBackgroundService.startKeepAlive(getApplication(), brokerHost)
                    isForegroundKeepAliveRunning.value = true
                }
                if (packetCollectorJob?.isActive != true) {
                    startPacketBatchCollector()
                }
                if (livePackets.value.isNotEmpty() && tslParseResults.value.isEmpty() && tslProtocols.value.isNotEmpty()) {
                    reparseAllLivePacketsWithTsl()
                }
                showToast("连接已恢复，已同步 ${activeSubs.size} 个主题订阅")
            } else {
                connectionState.value = MqttConnectionState.DISCONNECTED
                serverConfig.update { it.copy(isConnected = false) }
                val latestCfg = serverConfig.value
                val limit = latestCfg.maxReconnectAttempts
                if (latestCfg.autoReconnect && !isManualDisconnecting && brokerProfiles.value.isNotEmpty() && latestCfg.host.isNotBlank()) {
                    if (limit > 0 && reconnectAttempt.value >= limit) {
                        reconnectCountdown.value = 0
                        showToast("已达到最大重连次数 ($limit 次)，自动重连已停止")
                    } else {
                        startAutoReconnectLoop(isImmediate = false)
                    }
                }
            }
        }
    }

    private var lastResumeTimestamp = 0L

    /**
     * 应用切回前台时即刻探活自愈与状态对齐：
     * 1. 1500ms 时间戳防抖：消除通知栏点击拉起时 onResume 与 onWindowFocusChanged 快速连续回调的资源竞态；
     * 2. 报文消费管道自愈：确保消费协程始终存活，新消息绝不假死积压；
     * 3. 历史报文 TSL 胶囊自愈：若有报文但胶囊为空，立即恢复解析点亮小药丸；
     * 4. 通知栏常驻前台保活服务自愈：若设置中开启了后台常驻但服务掉了，立即拉起通知栏；
     * 5. MQTT 长连接与半开僵尸 Socket 探活自愈：物理检测底层长连接真实存活，假死时 0ms 瞬间自愈重连。
     */
    fun onAppResume() {
        val now = System.currentTimeMillis()
        if (now - lastResumeTimestamp < 1500L) {
            Log.d("MqttAssistantViewModel", "onAppResume: debounced (< 1500ms)")
            return
        }
        lastResumeTimestamp = now

        checkBatteryOptimizationStatus(getApplication())
        checkAllFilesAccessStatus(getApplication())

        // 1. 报文消费管道自愈：防止后台异常导致协程退出断流
        if (packetCollectorJob?.isActive != true) {
            Log.w("MqttAssistantViewModel", "onAppResume: packetCollectorJob inactive, reviving...")
            startPacketBatchCollector()
        }

        // 2. 历史报文 TSL 胶囊自愈：若有报文但胶囊字典为空，立即恢复解析
        if (livePackets.value.isNotEmpty() && tslParseResults.value.isEmpty() && tslProtocols.value.isNotEmpty()) {
            Log.d("MqttAssistantViewModel", "onAppResume: reviving tsl capsules for existing packets")
            reparseAllLivePacketsWithTsl()
        }

        // 3. 通知栏常驻前台保活服务自愈：若设置开启但前台服务停止，自动拉起
        if (serverConfig.value.backgroundKeepAliveEnabled && serverConfig.value.host.isNotBlank() && brokerProfiles.value.isNotEmpty()) {
            if (!MqttBackgroundService.isRunning) {
                Log.d("MqttAssistantViewModel", "onAppResume: reviving foreground keepalive notification")
                val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
                try {
                    MqttBackgroundService.startKeepAlive(getApplication(), brokerHost)
                    isForegroundKeepAliveRunning.value = true
                } catch (e: Exception) {
                    Log.w("MqttAssistantViewModel", "Failed to start keep alive in onAppResume", e)
                }
            }
        }

        // 4. MQTT 长连接与半开僵尸 Socket 探活自愈
        val isSocketConnected = MqttClientManager.isConnected
        if (isSocketConnected) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val isAlive = MqttClientManager.checkSocketAlive()
                    if (isAlive) {
                        withContext(Dispatchers.Main) {
                            if (connectionState.value != MqttConnectionState.CONNECTED || !serverConfig.value.isConnected) {
                                connectionState.value = MqttConnectionState.CONNECTED
                                serverConfig.update { it.copy(isConnected = true) }
                                reconnectAttempt.value = 0
                                reconnectCountdown.value = 0
                            }
                        }
                    } else {
                        Log.w("MqttAssistantViewModel", "onAppResume: zombie socket detected, reviving with fresh reconnect")
                        withContext(Dispatchers.Main) {
                            connectionState.value = MqttConnectionState.DISCONNECTED
                            serverConfig.update { it.copy(isConnected = false) }
                            if (!isManualDisconnecting && serverConfig.value.autoReconnect && brokerProfiles.value.isNotEmpty() && serverConfig.value.host.isNotBlank()) {
                                startAutoReconnectLoop(isImmediate = true)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w("MqttAssistantViewModel", "Socket alive check error in onAppResume", e)
                }
            }
        } else {
            if (!isManualDisconnecting && serverConfig.value.autoReconnect && brokerProfiles.value.isNotEmpty() && serverConfig.value.host.isNotBlank()) {
                Log.d("MqttAssistantViewModel", "onAppResume: app returned to foreground, probing immediate reconnect")
                startAutoReconnectLoop(isImmediate = true)
            } else if (!isManualDisconnecting) {
                if (connectionState.value != MqttConnectionState.DISCONNECTED || serverConfig.value.isConnected) {
                    connectionState.value = MqttConnectionState.DISCONNECTED
                    serverConfig.update { it.copy(isConnected = false) }
                }
            }
        }
    }

    private var allFilesProbeJob: Job? = null

    fun checkAllFilesAccessStatus(context: Context) {
        try {
            isAllFilesAccessGranted.value = ArchivedExcelReader.hasAllFilesAccess(context)
        } catch (e: Exception) {
            Log.w("MqttAssistantViewModel", "Failed to check all files access status", e)
        }
    }

    fun startAllFilesAccessProbe(context: Context) {
        allFilesProbeJob?.cancel()
        allFilesProbeJob = viewModelScope.launch {
            val delays = listOf(300L, 500L, 800L, 1200L, 2000L, 3000L)
            for (d in delays) {
                delay(d)
                val isGranted = ArchivedExcelReader.hasAllFilesAccess(context)
                if (isGranted) {
                    if (!isAllFilesAccessGranted.value) {
                        isAllFilesAccessGranted.value = true
                        showToast("已获取所有文件访问权限")
                    }
                    break
                }
            }
            checkAllFilesAccessStatus(context)
        }
    }

    private var batteryProbeJob: Job? = null

    fun checkBatteryOptimizationStatus(context: Context) {
        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val isIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
            isBatteryOptimizationIgnored.value = isIgnored
        } catch (e: Exception) {
            Log.w("MqttAssistantViewModel", "Failed to check battery optimization status", e)
        }
    }

    fun requestIgnoreBatteryOptimization(context: Context) {
        try {
            val intent = android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            try {
                val intent = android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                context.startActivity(intent)
            } catch (_: Exception) {
                try {
                    val intent = android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
                    context.startActivity(intent)
                } catch (_: Exception) {
                    showToast("无法打开系统电池优化设置")
                }
            }
        }
        startBatteryOptimizationProbe(context)
    }

    private fun startBatteryOptimizationProbe(context: Context) {
        batteryProbeJob?.cancel()
        batteryProbeJob = viewModelScope.launch {
            val delays = listOf(300L, 500L, 800L, 1200L, 2000L, 3000L)
            for (d in delays) {
                delay(d)
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                val isIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
                if (isIgnored) {
                    if (!isBatteryOptimizationIgnored.value) {
                        isBatteryOptimizationIgnored.value = true
                        showToast("已开启忽略电池优化")
                    }
                    break
                }
            }
            checkBatteryOptimizationStatus(context)
        }
    }

    fun toggleAutoStart(context: Context) {
        val next = !serverConfig.value.autoStartEnabled
        serverConfig.update { it.copy(autoStartEnabled = next) }
        storage.saveAutoStartEnabled(next)
        if (next) {
            showToast("已开启开机自启动")
            AutoStartUtil.openAutoStartSettings(context)
        } else {
            showToast("已关闭开机自启动")
        }
    }

    fun toggleProcessGuard() {
        val next = !serverConfig.value.processGuardEnabled
        serverConfig.update { it.copy(processGuardEnabled = next) }
        storage.saveProcessGuardEnabled(next)
        if (next) {
            showToast("已开启进程守护 (防杀自愈恢复)")
        } else {
            showToast("已关闭进程守护")
        }
    }

    fun disconnectBroker(isManual: Boolean = true) {
        if (isManual) {
            isManualDisconnecting = true
        }
        reconnectJob?.cancel()
        reconnectCountdown.value = 0
        viewModelScope.launch {
            MqttClientManager.disconnect()
        }
        connectionState.value = MqttConnectionState.DISCONNECTED
        serverConfig.update { it.copy(isConnected = false) }
        if (!isManual && serverConfig.value.autoReconnect) {
            startAutoReconnectLoop(isImmediate = true)
        } else {
            MqttBackgroundService.stopKeepAlive(getApplication())
            isForegroundKeepAliveRunning.value = false
            showToast("已断开与 Broker 的连接")
        }
    }

    fun toggleConnection() {
        if (connectionState.value == MqttConnectionState.CONNECTED) {
            disconnectBroker(isManual = true)
        } else {
            triggerManualReconnect()
        }
    }

    fun updateReconnectInterval(secStr: String) {
        val s = secStr.toIntOrNull() ?: 5
        updateReconnectInterval(s)
    }

    fun updateReconnectInterval(seconds: Int) {
        val s = seconds.coerceIn(1, 60)
        serverConfig.update { it.copy(reconnectIntervalSeconds = s) }
        storage.saveReconnectInterval(s)
    }

    fun toggleBackgroundKeepAlive(context: Context) {
        val next = !serverConfig.value.backgroundKeepAliveEnabled
        serverConfig.update { it.copy(backgroundKeepAliveEnabled = next) }
        storage.saveBackgroundKeepAlive(next)
        if (next) {
            val brokerHost = "${serverConfig.value.host}:${serverConfig.value.port}"
            MqttBackgroundService.startKeepAlive(context, brokerHost)
            isForegroundKeepAliveRunning.value = true
            showToast("已启用后台常驻保活服务 (Foreground Service)")
        } else {
            MqttBackgroundService.stopKeepAlive(context)
            isForegroundKeepAliveRunning.value = false
            showToast("已停用后台常驻保活服务")
        }
    }

    fun toggleWakeLock() {
        val next = !serverConfig.value.wakeLockEnabled
        serverConfig.update { it.copy(wakeLockEnabled = next) }
        storage.saveWakeLock(next)
        if (MqttBackgroundService.isRunning) {
            MqttBackgroundService.syncWakeLockPolicy(getApplication())
        }
        showToast(if (next) "已启用 CPU 唤醒锁 (WakeLock)" else "已停用 CPU 唤醒锁")
    }

    fun clearPacketLogs() {
        clearPackets()
    }

    fun clearAllData() {
        clearPacketLogs()
    }

    val isExporting = MutableStateFlow(false)

    /**
     * 导出全量报文为 Excel (.xlsx) 表格并调用系统能力打开/分享
     * 格式：序号、主题、设备ID、消息内容、时间 (yyyy-M-d HH:mm:ss)
     */
    fun exportPacketsToExcel(context: Context) {
        if (isExporting.value) return
        isExporting.value = true
        showToast("正在导出 Excel 报文，请稍候...")

        viewModelScope.launch(Dispatchers.IO) {
            try {
                var exportedCount = 0
                val clientId = serverConfig.value.clientId
                val memPackets = com.example.data.MemoryPacketStore.getAll()

                if (memPackets.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        isExporting.value = false
                        showToast("当前暂无报文记录可导出")
                    }
                    return@launch
                }

                val file = ExcelExportHelper.exportStreamToXlsx(context) { rowWriter ->
                    for (packet in memPackets) {
                        val devId = ExcelExportHelper.extractDeviceId(
                            packet.payload,
                            packet.topic,
                            clientId
                        )
                        rowWriter.writeRow(packet.topic, devId, packet.payload, packet.timestamp)
                        exportedCount++
                    }
                }

                if (exportedCount == 0) {
                    withContext(Dispatchers.Main) {
                        isExporting.value = false
                        showToast("当前暂无报文记录可导出")
                    }
                    return@launch
                }

                // 同步备份一份至系统公共 Download 目录，确保媒体库与文件管理器立即可见
                ExcelExportHelper.saveExportFileToPublicDownloads(context, file)

                withContext(Dispatchers.Main) {
                    isExporting.value = false
                    showToast("已生成 Excel 表格 (共 $exportedCount 条记录)")
                    ExcelExportHelper.shareExportedFile(context, file)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    isExporting.value = false
                    showToast("导出失败: ${e.localizedMessage}")
                }
            }
        }
    }

    fun saveAndApplySettings() {
        viewModelScope.launch {
            try {
                isSavingSettings.value = true

                // 1. 本地数据库瞬间持久化落盘 (SQLite)
                val activeId = activeBrokerId.value
                val currentProfiles = brokerProfiles.value.toMutableList()
                val activeIndex = currentProfiles.indexOfFirst { it.id == activeId }
                if (activeIndex >= 0) {
                    val current = currentProfiles[activeIndex]
                    currentProfiles[activeIndex] = current.copy(
                        host = serverConfig.value.host,
                        port = serverConfig.value.port,
                        clientId = serverConfig.value.clientId,
                        username = serverConfig.value.username,
                        password = serverConfig.value.password,
                        protocol = serverConfig.value.protocol,
                        cleanSession = serverConfig.value.cleanSession,
                        tlsEnabled = serverConfig.value.tlsEnabled,
                        keepAlive = serverConfig.value.keepAlive
                    )
                    brokerProfiles.value = currentProfiles
                    storage.saveBrokerProfiles(currentProfiles)
                }

                // 2. 本地保存完成，立即解除按钮 loading 状态，绝不卡住界面
                isSavingSettings.value = false
                showToast("配置已成功保存并立即生效")

                // 3. 异步应用连接：平滑重启长连接，不阻碍主界面交互
                isManualDisconnecting = false
                reconnectJob?.cancel()
                reconnectCountdown.value = 0
                connectionState.value = MqttConnectionState.CONNECTING

                val result = withContext(Dispatchers.IO) {
                    MqttClientManager.disconnect()
                    MqttClientManager.connect(serverConfig.value)
                }

                if (result.isSuccess) {
                    connectionState.value = MqttConnectionState.CONNECTED
                    serverConfig.update { it.copy(isConnected = true) }
                    val activeSubs = subscriptions.value.filter { it.isEnabled }
                    activeSubs.forEach { sub ->
                        MqttClientManager.subscribe(sub.topic, sub.qos)
                    }
                    showToast("已连接 Broker: ${serverConfig.value.host}:${serverConfig.value.port}")
                } else {
                    connectionState.value = MqttConnectionState.DISCONNECTED
                    serverConfig.update { it.copy(isConnected = false) }
                    val errorMsg = MqttClientManager.getReadableErrorMessage(
                        result.exceptionOrNull() ?: Exception("连接失败"),
                        serverConfig.value.host,
                        serverConfig.value.port,
                        isTls = serverConfig.value.tlsEnabled
                    )
                    showToast("连接未成功: $errorMsg")
                    if (serverConfig.value.autoReconnect) {
                        startAutoReconnectLoop(isImmediate = false)
                    }
                }
            } catch (e: Exception) {
                Log.e("MqttAssistantViewModel", "Error saving settings", e)
                showToast("保存异常: ${e.localizedMessage}")
            } finally {
                isSavingSettings.value = false
            }
        }
    }

    val isExportingConfig = MutableStateFlow(false)
    val isImportingConfig = MutableStateFlow(false)

    /**
     * 全量导出配置为标准 JSON 格式并调起系统分享 / 另存为
     * 包含：全部 Broker 节点、发布预设、订阅规则、高级参数及主题过滤规则
     */
    fun exportConfiguration(context: Context) {
        if (isExportingConfig.value) return
        isExportingConfig.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val allTsl = storage.loadAllTslProtocols()
                val file = ConfigBackupHelper.exportConfigToJson(
                    context = context,
                    profiles = brokerProfiles.value,
                    activeId = activeBrokerId.value,
                    presets = publishPresets.value,
                    subs = subscriptions.value,
                    serverConfig = serverConfig.value,
                    includeFilters = includeTopicFilters.value,
                    excludeFilters = excludeTopicFilters.value,
                    aiConfig = aiConfig.value,
                    protocols = protocolKnowledgeList.value,
                    tslProtocols = allTsl
                )
                withContext(Dispatchers.Main) {
                    isExportingConfig.value = false
                    showToast("配置已成功导出为 JSON 文件 (含 AI 与协议规则)")
                    ConfigBackupHelper.shareBackupFile(context, file)
                }
            } catch (e: Exception) {
                Log.e("MqttAssistantViewModel", "Failed to export config", e)
                withContext(Dispatchers.Main) {
                    isExportingConfig.value = false
                    showToast("导出配置失败: ${e.localizedMessage}")
                }
            }
        }
    }

    /**
     * 生成配置口令并复制到系统剪贴板 (免找 JSON 文件，适合即时分享/换机克隆，含 AI 配置与协议库)
     */
    fun copyConfigToken(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val allTsl = storage.loadAllTslProtocols()
                val token = ConfigBackupHelper.exportConfigToToken(
                    profiles = brokerProfiles.value,
                    activeId = activeBrokerId.value,
                    presets = publishPresets.value,
                    subs = subscriptions.value,
                    serverConfig = serverConfig.value,
                    includeFilters = includeTopicFilters.value,
                    excludeFilters = excludeTopicFilters.value,
                    aiConfig = aiConfig.value,
                    protocols = protocolKnowledgeList.value,
                    tslProtocols = allTsl
                )
                withContext(Dispatchers.Main) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("MQTT-Config-Token", token))
                    showToast("已复制全量配置口令！(含 AI 模型与协议知识库)")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    showToast("生成口令失败: ${e.localizedMessage}")
                }
            }
        }
    }

    /**
     * 从剪贴板读取口令并一键导入恢复配置
     */
    fun importConfigFromClipboard(context: Context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
        if (clipText.isBlank()) {
            showToast("剪贴板中无内容，请先复制配置口令")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val backup = ConfigBackupHelper.parseConfigFromToken(clipText)
                applyBackupData(backup)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    showToast("口令导入失败: 剪贴板内容不是有效配置口令")
                }
            }
        }
    }

    /**
     * 从外部选择的 JSON 文件中全量解析并恢复配置
     */
    fun importConfiguration(context: Context, uri: Uri) {
        if (isImportingConfig.value) return
        isImportingConfig.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val jsonString = context.contentResolver.openInputStream(uri)?.use { stream ->
                    stream.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw IllegalArgumentException("无法读取文件内容")

                val backup = ConfigBackupHelper.parseBackupJson(jsonString)
                applyBackupData(backup)
            } catch (e: Exception) {
                Log.e("MqttAssistantViewModel", "Failed to import config", e)
                withContext(Dispatchers.Main) {
                    isImportingConfig.value = false
                    showToast("导入失败: ${e.localizedMessage ?: "备份文件解析异常"}")
                }
            }
        }
    }

    private suspend fun applyBackupData(backup: BackupData) {
        val previousActiveTopics = subscriptions.value
            .filter { it.isEnabled }
            .map { it.topic.trim() }
            .filter { it.isNotBlank() }
            .toSet()

        // 1. 恢复 Broker 节点
        if (backup.hasBrokerProfiles || backup.brokerProfiles.isNotEmpty()) {
            storage.saveBrokerProfiles(backup.brokerProfiles)
            brokerProfiles.value = backup.brokerProfiles
        }

        // 2. 恢复激活 Broker
        val currentProfiles = brokerProfiles.value
        val activeId = if (backup.activeBrokerId.isNotBlank() && currentProfiles.any { it.id == backup.activeBrokerId }) {
            backup.activeBrokerId
        } else {
            currentProfiles.firstOrNull()?.id ?: ""
        }
        if (activeId.isNotBlank()) {
            storage.saveActiveBrokerId(activeId)
            activeBrokerId.value = activeId
            val activeBroker = currentProfiles.find { it.id == activeId }
            if (activeBroker != null) {
                serverConfig.update {
                    it.copy(
                        activeProfileId = activeBroker.id,
                        host = activeBroker.host,
                        port = activeBroker.port,
                        clientId = activeBroker.clientId,
                        username = activeBroker.username,
                        password = activeBroker.password,
                        protocol = activeBroker.protocol,
                        cleanSession = activeBroker.cleanSession,
                        tlsEnabled = activeBroker.tlsEnabled,
                        keepAlive = activeBroker.keepAlive
                    )
                }
            }
        } else if (backup.hasBrokerProfiles && backup.brokerProfiles.isEmpty()) {
            isManualDisconnecting = true
            storage.saveActiveBrokerId("")
            activeBrokerId.value = ""
            serverConfig.update {
                it.copy(
                    activeProfileId = "",
                    host = "",
                    port = 1883,
                    username = "",
                    password = "",
                    isConnected = false
                )
            }
            reconnectJob?.cancel()
            reconnectAttempt.value = 0
            reconnectCountdown.value = 0
            connectionState.value = MqttConnectionState.DISCONNECTED
            MqttClientManager.disconnect()
            MqttBackgroundService.stopKeepAlive(getApplication())
            isForegroundKeepAliveRunning.value = false
        }

        // 3. 恢复发布预设
        if (backup.hasPublishPresets || backup.publishPresets.isNotEmpty()) {
            storage.savePublishPresets(backup.publishPresets)
            publishPresets.value = backup.publishPresets
        }

        // 4. 恢复订阅条目并在已连接状态下清理已移除的旧订阅
        var subscriptionsUpdated = false
        if (backup.hasSubscriptions || backup.subscriptions.isNotEmpty()) {
            storage.saveSubscriptions(backup.subscriptions)
            subscriptions.value = backup.subscriptions
            subscriptionsUpdated = true
        }
        if (subscriptionsUpdated && MqttClientManager.isConnected) {
            val newActiveSubs = backup.subscriptions.filter { it.isEnabled && it.topic.isNotBlank() }
            val newActiveTopics = newActiveSubs.map { it.topic.trim() }.toSet()
            val removedTopics = previousActiveTopics - newActiveTopics
            for (removedTopic in removedTopics) {
                MqttClientManager.unsubscribe(removedTopic)
            }
            if (newActiveSubs.isNotEmpty()) {
                MqttClientManager.subscribeBatch(newActiveSubs.map { it.topic to it.qos })
            }
        }

        // 5. 恢复全局设置与过滤规则
        storage.saveAutoReconnect(backup.autoReconnect)
        storage.saveReconnectInterval(backup.reconnectIntervalSeconds)
        storage.saveMaxReconnectAttempts(backup.maxReconnectAttempts)
        storage.saveAutoRotate(backup.autoRotate)
        storage.saveAutoExportExcel(backup.autoExportExcel)
        storage.saveBufferThreshold(backup.bufferThreshold)
        storage.saveBackgroundKeepAlive(backup.backgroundKeepAlive)
        storage.saveWakeLock(backup.wakeLockEnabled)
        storage.saveAutoStartEnabled(backup.autoStartEnabled)
        storage.saveProcessGuardEnabled(backup.processGuardEnabled)
        storage.saveIncludeTopicFilters(backup.includeFilters)
        storage.saveExcludeTopicFilters(backup.excludeFilters)
        includeTopicFilters.value = backup.includeFilters
        excludeTopicFilters.value = backup.excludeFilters

        serverConfig.update {
            it.copy(
                autoReconnect = backup.autoReconnect,
                reconnectIntervalSeconds = backup.reconnectIntervalSeconds,
                maxReconnectAttempts = backup.maxReconnectAttempts,
                autoRotate = backup.autoRotate,
                autoExportExcel = backup.autoExportExcel,
                bufferThreshold = backup.bufferThreshold,
                backgroundKeepAliveEnabled = backup.backgroundKeepAlive,
                wakeLockEnabled = backup.wakeLockEnabled,
                autoStartEnabled = backup.autoStartEnabled,
                processGuardEnabled = backup.processGuardEnabled
            )
        }

        // 6. 恢复 AI 智能体与大模型配置
        if (backup.aiConfig != null) {
            storage.saveAiConfig(backup.aiConfig)
            aiConfig.value = backup.aiConfig
        }

        // 7. 恢复硬件私有协议知识库与 TSL 物模型规则
        if (backup.hasProtocolKnowledgeList) {
            storage.loadAllProtocolKnowledge().forEach { storage.deleteProtocolKnowledge(it.id) }
            backup.protocolKnowledgeList.forEach { p ->
                storage.saveProtocolKnowledge(p)
            }
        } else if (backup.protocolKnowledgeList.isNotEmpty()) {
            backup.protocolKnowledgeList.forEach { p ->
                storage.saveProtocolKnowledge(p)
            }
        }

        if (backup.hasTslProtocols) {
            storage.loadAllTslProtocols().forEach { storage.deleteTslProtocol(it.id) }
            if (backup.tslProtocols.isNotEmpty()) {
                storage.saveTslProtocols(backup.tslProtocols)
            }
        } else if (backup.protocolKnowledgeList.isNotEmpty()) {
            backup.protocolKnowledgeList.forEach { p ->
                tryExtractAndSaveEmbeddedTsl(p)
            }
        }

        val refreshedKnowledge = storage.loadAllProtocolKnowledge()
        val refreshedTsl = storage.loadEnabledTslProtocols()
        protocolKnowledgeList.value = refreshedKnowledge
        tslProtocols.value = refreshedTsl
        reparseAllLivePacketsWithTsl()

        refreshStorageStats()

        withContext(Dispatchers.Main) {
            isImportingConfig.value = false
            val extraInfo = buildString {
                if (backup.aiConfig != null) append("、AI大模型配置")
                if (backup.protocolKnowledgeList.isNotEmpty()) append("、${backup.protocolKnowledgeList.size} 条硬件协议")
                if (backup.tslProtocols.isNotEmpty()) append("、${backup.tslProtocols.size} 条 TSL 物模型")
            }
            showToast("配置恢复成功：已恢复 ${backup.brokerProfiles.size} 个节点、${backup.publishPresets.size} 条预设、${backup.subscriptions.size} 条订阅$extraInfo")
            if (brokerProfiles.value.isNotEmpty() && serverConfig.value.host.isNotBlank() &&
                (serverConfig.value.autoReconnect || serverConfig.value.isConnected)
            ) {
                connectToBroker()
            }
        }
    }

    // ==========================================
    // 硬件私有协议知识澄清库专属导入导出操作
    // ==========================================

    /**
     * 导出协议澄清库与 TSL 物模型为独立 JSON 文件并弹出系统分享
     */
    fun exportProtocolsToJson(context: Context) {
        val protocols = protocolKnowledgeList.value
        val tsl = tslProtocols.value
        if (protocols.isEmpty() && tsl.isEmpty()) {
            showToast("当前协议库与物模型均为空，暂无规则可导出")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = ConfigBackupHelper.exportProtocolsToJson(context, protocols, tsl)
                withContext(Dispatchers.Main) {
                    val countDesc = buildString {
                        if (protocols.isNotEmpty()) append("${protocols.size} 条协议 ")
                        if (tsl.isNotEmpty()) append("${tsl.size} 条物模型")
                    }.trim()
                    showToast("已成功导出 $countDesc 为 JSON 文件")
                    ConfigBackupHelper.shareBackupFile(context, file, "分享/保存硬件协议与TSL物模型")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    showToast("导出协议库失败: ${e.localizedMessage}")
                }
            }
        }
    }

    /**
     * 复制协议澄清库与 TSL 物模型口令到系统剪贴板 (极速跨手机微信互传)
     */
    fun copyProtocolsToken(context: Context) {
        val protocols = protocolKnowledgeList.value
        val tsl = tslProtocols.value
        if (protocols.isEmpty() && tsl.isEmpty()) {
            showToast("当前协议库与物模型均为空，暂无可生成的口令")
            return
        }
        try {
            val token = ConfigBackupHelper.exportProtocolsToToken(protocols, tsl)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("MQTT-Protocols-Token", token))
            showToast("已复制协议库口令！可直接在微信发送并在另一台手机一键导入")
        } catch (e: Exception) {
            showToast("生成协议口令失败: ${e.localizedMessage}")
        }
    }

    /**
     * 从剪贴板口令或 JSON 导入协议规则与 TSL 物模型
     */
    fun importProtocolsFromClipboard(context: Context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
        if (clipText.isBlank()) {
            showToast("剪贴板中无内容，请先复制协议口令或JSON")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = ConfigBackupHelper.parseProtocolsAndTslFromJsonOrToken(clipText)
                if (result.protocols.isEmpty() && result.tslProtocols.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        showToast("未在剪贴板中识别到有效协议或物模型规则")
                    }
                    return@launch
                }
                if (result.protocols.isNotEmpty()) {
                    result.protocols.forEach { storage.saveProtocolKnowledge(it) }
                    val updated = storage.loadAllProtocolKnowledge()
                    withContext(Dispatchers.Main) {
                        protocolKnowledgeList.value = updated
                    }
                }
                if (result.tslProtocols.isNotEmpty()) {
                    result.tslProtocols.forEach { tsl ->
                        storage.saveTslProtocol(tsl)
                        val mirrorKnowledge = ProtocolKnowledge(
                            id = tsl.id,
                            name = tsl.name,
                            topicFilter = tsl.matchTopic,
                            description = tsl.toJson().toString(2),
                            sampleHex = "",
                            createdAt = System.currentTimeMillis()
                        )
                        storage.saveProtocolKnowledge(mirrorKnowledge)
                    }
                    val updatedTsl = storage.loadEnabledTslProtocols()
                    withContext(Dispatchers.Main) {
                        tslProtocols.value = updatedTsl
                        reparseAllLivePacketsWithTsl()
                    }
                }
                val updatedKnowledge = storage.loadAllProtocolKnowledge()
                withContext(Dispatchers.Main) {
                    protocolKnowledgeList.value = updatedKnowledge
                    val countDesc = buildString {
                        if (result.protocols.isNotEmpty()) append("${result.protocols.size} 条协议规则 ")
                        if (result.tslProtocols.isNotEmpty()) append("${result.tslProtocols.size} 条 TSL 物模型")
                    }.trim()
                    showToast("成功导入 $countDesc！")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    showToast("口令导入失败: 剪贴板内容不是有效协议规则")
                }
            }
        }
    }

    /**
     * 从外部文件 Uri 导入协议规则与 TSL 物模型 (支持原生点选 .json 文件一键导入)
     */
    fun importProtocolsFromUri(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val jsonString = context.contentResolver.openInputStream(uri)?.use { stream ->
                    stream.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw IllegalArgumentException("无法读取文件内容")

                val result = ConfigBackupHelper.parseProtocolsAndTslFromJsonOrToken(jsonString)
                if (result.protocols.isEmpty() && result.tslProtocols.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        showToast("所选文件中未解析到有效协议或物模型规则")
                    }
                    return@launch
                }
                if (result.protocols.isNotEmpty()) {
                    result.protocols.forEach { storage.saveProtocolKnowledge(it) }
                }
                if (result.tslProtocols.isNotEmpty()) {
                    result.tslProtocols.forEach { tsl ->
                        storage.saveTslProtocol(tsl)
                        val mirrorKnowledge = ProtocolKnowledge(
                            id = tsl.id,
                            name = tsl.name,
                            topicFilter = tsl.matchTopic,
                            description = tsl.toJson().toString(2),
                            sampleHex = "",
                            createdAt = System.currentTimeMillis()
                        )
                        storage.saveProtocolKnowledge(mirrorKnowledge)
                    }
                    val updatedTsl = storage.loadEnabledTslProtocols()
                    withContext(Dispatchers.Main) {
                        tslProtocols.value = updatedTsl
                        reparseAllLivePacketsWithTsl()
                    }
                }
                val updatedKnowledge = storage.loadAllProtocolKnowledge()
                withContext(Dispatchers.Main) {
                    protocolKnowledgeList.value = updatedKnowledge
                    val countDesc = buildString {
                        if (result.protocols.isNotEmpty()) append("${result.protocols.size} 条协议规则 ")
                        if (result.tslProtocols.isNotEmpty()) append("${result.tslProtocols.size} 条 TSL 物模型")
                    }.trim()
                    showToast("成功从文件恢复 $countDesc！")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    showToast("导入失败: ${e.localizedMessage ?: "文件解析异常"}")
                }
            }
        }
    }

    // ==========================================
    // AI SI Agent & Protocol Clarification Actions
    // ==========================================

    fun createNewAiSession() {
        stopAiResponse()
        val newSession = AiChatSession(
            id = java.util.UUID.randomUUID().toString(),
            title = "新会话"
        )
        aiSessions.update { listOf(newSession) + it }
        currentSessionId.value = newSession.id
        aiMessages.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            storage.saveAiSession(newSession)
        }
    }

    fun switchAiSession(sessionId: String) {
        if (currentSessionId.value == sessionId) return
        stopAiResponse()
        currentSessionId.value = sessionId
        aiMessages.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            val msgs = storage.loadAiMessages(sessionId, 100)
            withContext(Dispatchers.Main) {
                if (currentSessionId.value == sessionId) {
                    aiMessages.value = msgs
                }
            }
        }
    }

    fun deleteAiSession(sessionId: String) {
        val isDeletingCurrent = currentSessionId.value == sessionId
        if (isDeletingCurrent) {
            stopAiResponse()
        }
        viewModelScope.launch(Dispatchers.IO) {
            storage.deleteAiSession(sessionId)
            var remaining = storage.loadAllAiSessions()
            if (remaining.isEmpty()) {
                val fresh = AiChatSession(id = "default", title = "新会话")
                storage.saveAiSession(fresh)
                remaining = listOf(fresh)
            }
            if (isDeletingCurrent) {
                val targetActiveId = remaining.first().id
                val msgs = storage.loadAiMessages(targetActiveId, 100)
                withContext(Dispatchers.Main) {
                    aiSessions.value = remaining
                    currentSessionId.value = targetActiveId
                    aiMessages.value = msgs
                    showToast("已删除该会话")
                }
            } else {
                withContext(Dispatchers.Main) {
                    aiSessions.value = remaining
                    showToast("已删除该会话")
                }
            }
        }
    }

    fun renameAiSession(sessionId: String, newTitle: String) {
        val trimmed = newTitle.trim().ifBlank { "会话" }
        aiSessions.update { list ->
            list.map { if (it.id == sessionId) it.copy(title = trimmed) else it }
        }
        viewModelScope.launch(Dispatchers.IO) {
            storage.updateAiSessionTitle(sessionId, trimmed)
        }
    }

    fun sendAiMessage(promptText: String) {
        val trimmed = promptText.trim()
        if (trimmed.isBlank()) return

        if (isAiResponding.value) {
            pendingAiPromptQueue.update { it + trimmed }
            showToast("追问已加入排队，将在当前回答完成后自动执行")
            return
        }

        executeAiMessage(trimmed, isRetry = false)
    }

    fun clearPendingAiQueue() {
        pendingAiPromptQueue.value = emptyList()
        showToast("已清空追问队列")
    }

    fun retryAiMessage(errorMessageId: String) {
        if (isAiResponding.value) {
            showToast("请等待当前任务完成")
            return
        }
        val msgs = aiMessages.value
        val errorIndex = msgs.indexOfFirst { it.id == errorMessageId }
        if (errorIndex < 0) return
        val userMsg = msgs.subList(0, errorIndex).lastOrNull { it.role == "user" }
        if (userMsg == null) {
            showToast("未找到可重试的问题")
            return
        }
        aiMessages.update { list -> list.filter { it.id != errorMessageId } }
        viewModelScope.launch(Dispatchers.IO) {
            storage.deleteAiMessage(errorMessageId)
        }
        executeAiMessage(userMsg.content, isRetry = true)
    }

    private fun executeAiMessage(promptText: String, isRetry: Boolean = false) {
        val activeSessionId = currentSessionId.value
        if (!isRetry) {
            val userMsg = AiChatMessage(
                sessionId = activeSessionId,
                role = "user",
                content = promptText
            )
            aiMessages.update { it + userMsg }
            viewModelScope.launch(Dispatchers.IO) {
                storage.saveAiMessage(userMsg)
            }

            // 若当前会话是默认名称且首条消息，自动根据首问提炼会话标题
            val currentSession = aiSessions.value.find { it.id == activeSessionId }
            if (currentSession != null && (currentSession.title == "新会话" || currentSession.title.isBlank())) {
                val newTitle = promptText.take(12)
                renameAiSession(activeSessionId, newTitle)
            }
        }

        val assistantMsgId = java.util.UUID.randomUUID().toString()
        val initialAssistantMsg = AiChatMessage(
            id = assistantMsgId,
            sessionId = activeSessionId,
            role = "assistant",
            content = "",
            isThinking = true
        )
        aiMessages.update { it + initialAssistantMsg }
        val historySnapshot = aiMessages.value.dropLast(1)
        isAiResponding.value = true
        currentAiThinkingText.value = ""
        currentAiActionStatus.value = "🤖 正在理解意图..."

        val token = aiRequestToken.incrementAndGet()
        val targetSessionId = activeSessionId
        aiJob?.cancel()
        aiJob = viewModelScope.launch(Dispatchers.IO) {
            val contentAccumulator = StringBuilder()
            val reasoningAccumulator = StringBuilder()
            var lastCheckpointTime = 0L

            // 1. 申请后台任务临时 WakeLock，防止手机熄屏或切出应用时 CPU 深度休眠冻结导致网络 SocketTimeout
            var aiWakeLock: PowerManager.WakeLock? = null
            try {
                val pm = getApplication<Application>().getSystemService(Context.POWER_SERVICE) as? PowerManager
                aiWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MqttAssistant:AiTaskWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire(5 * 60 * 1000L) // 5 分钟安全超时，防止任务异常导致漏释放耗电
                }
            } catch (e: Exception) {
                Log.w("MqttAssistantViewModel", "Failed to acquire aiWakeLock", e)
            }

            try {
                aiAgentClient.chatStream(
                    config = aiConfig.value,
                    conversationHistory = historySnapshot,
                    onChunk = onChunk@{ delta, isThinking ->
                        if (token != aiRequestToken.get() || targetSessionId != currentSessionId.value) return@onChunk
                        if (isThinking) {
                            reasoningAccumulator.append(delta)
                            currentAiThinkingText.value = reasoningAccumulator.toString()
                        } else {
                            contentAccumulator.append(delta)
                            val currText = contentAccumulator.toString()
                            aiMessages.update { list ->
                                list.map { if (it.id == assistantMsgId) it.copy(content = currText, isThinking = false) else it }
                            }

                            // 2. 检查点定期暂存 (Checkpointing)：每 2.5 秒异步持久化一次草稿，防止切出被杀导致内容彻底丢失
                            val now = System.currentTimeMillis()
                            if (now - lastCheckpointTime > 2500L && currText.isNotBlank()) {
                                lastCheckpointTime = now
                                val draftMsg = AiChatMessage(
                                    id = assistantMsgId,
                                    sessionId = activeSessionId,
                                    role = "assistant",
                                    content = currText,
                                    reasoningContent = reasoningAccumulator.toString(),
                                    isThinking = false,
                                    isError = false
                                )
                                storage.saveAiMessage(draftMsg)
                            }
                        }
                    },
                    onToolAction = onToolAction@{ actionText ->
                        if (token != aiRequestToken.get() || targetSessionId != currentSessionId.value) return@onToolAction
                        currentAiActionStatus.value = actionText
                    },
                    onError = onError@{ errorText ->
                        if (token != aiRequestToken.get() || targetSessionId != currentSessionId.value) return@onError
                        val finalError = if (contentAccumulator.isNotEmpty()) "${contentAccumulator}\n\n⚠️ $errorText" else "⚠️ $errorText"
                        val errorMsg = AiChatMessage(
                            id = assistantMsgId,
                            sessionId = activeSessionId,
                            role = "assistant",
                            content = finalError,
                            reasoningContent = reasoningAccumulator.toString(),
                            isError = true,
                            isThinking = false
                        )
                        aiMessages.update { list ->
                            list.map { if (it.id == assistantMsgId) errorMsg else it }
                        }
                        storage.saveAiMessage(errorMsg)
                        isAiResponding.value = false
                        currentAiActionStatus.value = ""
                        currentAiThinkingText.value = ""
                        checkAndTriggerNextPendingAiMessage()
                    },
                    onComplete = onComplete@{ fullContent, reasoningContent ->
                        if (token != aiRequestToken.get() || targetSessionId != currentSessionId.value) return@onComplete
                        val finalMsg = AiChatMessage(
                            id = assistantMsgId,
                            sessionId = activeSessionId,
                            role = "assistant",
                            content = fullContent.ifBlank {
                                "已完成数据检索，当前暂未发现匹配记录。请告诉我您想查询的特定设备、网关或报文主题，以便为您精准排查。"
                            },
                            reasoningContent = reasoningContent,
                            isThinking = false,
                            isError = false
                        )
                        aiMessages.update { list ->
                            list.map { if (it.id == assistantMsgId) finalMsg else it }
                        }
                        storage.saveAiMessage(finalMsg)
                        isAiResponding.value = false
                        currentAiActionStatus.value = ""
                        currentAiThinkingText.value = ""
                        checkAndTriggerNextPendingAiMessage()
                    },
                    onStepStreamReset = onStepStreamReset@{
                        if (token != aiRequestToken.get() || targetSessionId != currentSessionId.value) return@onStepStreamReset
                        contentAccumulator.setLength(0)
                        reasoningAccumulator.setLength(0)
                        currentAiThinkingText.value = ""
                        aiMessages.update { list ->
                            list.map {
                                if (it.id == assistantMsgId) {
                                    it.copy(content = "", reasoningContent = "", isThinking = true)
                                } else it
                            }
                        }
                    }
                )
            } finally {
                // 安全释放后台 WakeLock
                try {
                    if (aiWakeLock?.isHeld == true) {
                        aiWakeLock.release()
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun checkAndTriggerNextPendingAiMessage() {
        val queue = pendingAiPromptQueue.value
        if (queue.isNotEmpty()) {
            val nextPrompt = queue.first()
            val scheduledSessionId = currentSessionId.value
            pendingAiPromptQueue.update { it.drop(1) }
            viewModelScope.launch(Dispatchers.Main) {
                delay(300)
                if (currentSessionId.value == scheduledSessionId && !isAiResponding.value) {
                    executeAiMessage(nextPrompt, isRetry = false)
                }
            }
        }
    }

    fun stopAiResponse() {
        aiRequestToken.incrementAndGet()
        aiJob?.cancel()
        aiJob = null
        // 若当前有正在生成的草稿消息，将其标记为完成并异步落库保存已生成部分
        val lastMsg = aiMessages.value.lastOrNull()
        if (lastMsg != null && lastMsg.role == "assistant" && (lastMsg.isThinking || isAiResponding.value)) {
            val stoppedContent = if (lastMsg.content.isNotBlank()) lastMsg.content else "（已手动停止生成）"
            val stoppedReasoning = lastMsg.reasoningContent.ifBlank { currentAiThinkingText.value }
            val stoppedMsg = lastMsg.copy(
                content = stoppedContent,
                reasoningContent = stoppedReasoning,
                isThinking = false
            )
            aiMessages.update { list ->
                list.map { if (it.id == lastMsg.id) stoppedMsg else it }
            }
            viewModelScope.launch(Dispatchers.IO) {
                storage.saveAiMessage(stoppedMsg)
            }
        }
        isAiResponding.value = false
        currentAiActionStatus.value = ""
        currentAiThinkingText.value = ""
        if (pendingAiPromptQueue.value.isNotEmpty()) {
            pendingAiPromptQueue.value = emptyList()
            showToast("已停止响应并清空排队追问")
        }
    }

    fun copyToClipboard(text: String, label: String = "文本") {
        if (text.isBlank()) return
        try {
            val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            cm?.setPrimaryClip(clip)
            showToast("已复制到剪贴板")
        } catch (e: Exception) {
            showToast("复制失败: ${e.localizedMessage}")
        }
    }

    fun clearAiMessages() {
        aiRequestToken.incrementAndGet()
        aiJob?.cancel()
        aiJob = null
        isAiResponding.value = false
        currentAiActionStatus.value = ""
        currentAiThinkingText.value = ""
        pendingAiPromptQueue.value = emptyList()
        aiMessages.value = emptyList()
        val activeSessionId = currentSessionId.value
        viewModelScope.launch(Dispatchers.IO) {
            storage.clearAiMessages(activeSessionId)
        }
        showToast("已清空当前会话记录")
    }

    fun updateAiConfig(config: AiAgentConfig) {
        aiConfig.value = config
        viewModelScope.launch(Dispatchers.IO) {
            storage.saveAiConfig(config)
        }
        showToast("AI 模型配置已保存")
    }

    /**
     * 若 ProtocolKnowledge 的描述中包含合法 TSL 物模型 JSON，将其提取并持久化至 TSL 引擎库
     */
    private fun tryExtractAndSaveEmbeddedTsl(proto: ProtocolKnowledge): Boolean {
        val descStr = proto.description.trim()
        if (!descStr.startsWith("{")) return false
        return try {
            val json = JSONObject(descStr)
            if (json.has("fields")) {
                val parsed = com.example.model.TslProtocol.fromJson(json)
                val finalTopic = proto.topicFilter.ifBlank { parsed.matchTopic }
                val finalName = proto.name.ifBlank { parsed.name }
                val tslToSave = parsed.copy(
                    id = proto.id.ifBlank { parsed.id },
                    name = finalName,
                    matchTopic = finalTopic
                )
                storage.saveTslProtocol(tslToSave)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun saveProtocolKnowledge(item: ProtocolKnowledge) {
        val updated = item.copy(createdAt = System.currentTimeMillis())
        val currentList = protocolKnowledgeList.value.toMutableList()
        val index = currentList.indexOfFirst { it.id == item.id }
        if (index >= 0) {
            currentList[index] = updated
        } else {
            currentList.add(0, updated)
        }
        protocolKnowledgeList.value = currentList
        viewModelScope.launch(Dispatchers.IO) {
            storage.saveProtocolKnowledge(updated)
            // 如果用户编辑或录入的内容是合法 TSL 物模型 JSON，深度联动同步到底层微秒级解析引擎
            if (tryExtractAndSaveEmbeddedTsl(updated)) {
                val updatedTsl = storage.loadEnabledTslProtocols()
                withContext(Dispatchers.Main) {
                    tslProtocols.value = updatedTsl
                    reparseAllLivePacketsWithTsl()
                }
            }
        }
        showToast("协议规则已保存至知识库")
    }

    fun importBatchProtocols(rawText: String) {
        if (rawText.isBlank()) return

        // 1. 优先智能尝试结构化 JSON 或协议口令解析 (兼容复制的导出 JSON、物模型、口令等)
        val jsonResult = ConfigBackupHelper.parseProtocolsAndTslFromJsonOrToken(rawText)
        if (jsonResult.protocols.isNotEmpty() || jsonResult.tslProtocols.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                if (jsonResult.protocols.isNotEmpty()) {
                    jsonResult.protocols.forEach { p ->
                        storage.saveProtocolKnowledge(p)
                        // 双重保障：若某条 ProtocolKnowledge 含有合法 TSL 物模型，同步写入 tsl_protocols
                        tryExtractAndSaveEmbeddedTsl(p)
                    }
                }
                if (jsonResult.tslProtocols.isNotEmpty()) {
                    jsonResult.tslProtocols.forEach { tsl ->
                        storage.saveTslProtocol(tsl)
                        val mirrorKnowledge = ProtocolKnowledge(
                            id = tsl.id,
                            name = tsl.name,
                            topicFilter = tsl.matchTopic,
                            description = tsl.toJson().toString(2),
                            sampleHex = "",
                            createdAt = System.currentTimeMillis()
                        )
                        storage.saveProtocolKnowledge(mirrorKnowledge)
                    }
                }
                val updatedTsl = storage.loadEnabledTslProtocols()
                val updatedKnowledge = storage.loadAllProtocolKnowledge()
                withContext(Dispatchers.Main) {
                    tslProtocols.value = updatedTsl
                    protocolKnowledgeList.value = updatedKnowledge
                    reparseAllLivePacketsWithTsl()
                    val countDesc = buildString {
                        if (jsonResult.protocols.isNotEmpty()) append("${jsonResult.protocols.size} 条协议规则 ")
                        if (updatedTsl.isNotEmpty()) append("(${updatedTsl.size} 条可用 TSL 物模型)")
                    }.trim()
                    showToast("成功导入 $countDesc！")
                }
            }
            return
        }

        // 2. 纯文本/Markdown 规则文本切块提取 (回退模式)
        val blocks = rawText.split(Regex("(?:\\r?\\n){2,}(?:[-=]{3,}|---|===)(?:\\r?\\n)*|(?:\\r?\\n){3,}"))
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val newProtocols = mutableListOf<ProtocolKnowledge>()
        val currentTime = System.currentTimeMillis()
        blocks.forEachIndexed { index, block ->
            val lines = block.lines().map { it.trim() }.filter { it.isNotBlank() }
            if (lines.isNotEmpty()) {
                val firstLine = lines.first().removePrefix("#").removePrefix("【").removeSuffix("】").trim()
                val topicLine = lines.find { it.contains("topic:", ignoreCase = true) || it.contains("主题:", ignoreCase = true) }
                val topic = topicLine?.substringAfter(":")?.trim()?.ifBlank { "#" } ?: "#"
                val proto = ProtocolKnowledge(
                    id = java.util.UUID.randomUUID().toString(),
                    name = if (firstLine.length in 1..25) firstLine else "导入协议 ${index + 1}",
                    topicFilter = topic,
                    description = block,
                    createdAt = currentTime + index
                )
                newProtocols.add(proto)
            }
        }

        if (newProtocols.isEmpty()) {
            val single = ProtocolKnowledge(
                name = "设备协议规则",
                topicFilter = "#",
                description = rawText.trim(),
                createdAt = currentTime
            )
            newProtocols.add(single)
        }

        val updatedList = newProtocols + protocolKnowledgeList.value
        protocolKnowledgeList.value = updatedList
        viewModelScope.launch(Dispatchers.IO) {
            newProtocols.forEach { storage.saveProtocolKnowledge(it) }
        }
        showToast("已成功导入 ${newProtocols.size} 条硬件协议规则")
    }

    fun deleteProtocolKnowledge(id: String) {
        protocolKnowledgeList.update { list -> list.filter { it.id != id } }
        viewModelScope.launch(Dispatchers.IO) {
            storage.deleteProtocolKnowledge(id)
            storage.deleteTslProtocol(id)
            val updatedTsl = storage.loadEnabledTslProtocols()
            withContext(Dispatchers.Main) {
                tslProtocols.value = updatedTsl
                reparseAllLivePacketsWithTsl()
            }
        }
        showToast("已删除该协议规则")
    }

    // --- 现场主动巡检与异常预警雷达 (深度融合 TSL 声明式物模型协议库) ---
    private fun computeHealthWatchdogState(
        packets: List<MqttLogPacket>,
        tslResults: Map<String, com.example.model.TslParseResult>
    ): LiveHealthWatchdogState {
        if (packets.isEmpty()) {
            return LiveHealthWatchdogState(
                activeGatewayCount = 0,
                packetRatePerMin = 0,
                anomalyCount = 0,
                anomalies = emptyList(),
                isHealthy = true
            )
        }

        // 提取去重活跃网关 (取前两级路径作为网关标识)
        val gateways = packets.map { p ->
            val parts = p.topic.split('/')
            if (parts.size >= 2) "${parts[0]}/${parts[1]}" else parts.firstOrNull() ?: p.topic
        }.distinct()

        val recentPackets = packets.takeLast(100)
        val anomalies = mutableListOf<WatchdogAnomaly>()
        val errorKeywords = listOf("error", "alarm", "fault", "fail", "crc_err", "offline", "timeout")

        for (p in recentPackets) {
            // 1. 【首要核心】优先识别 TSL 声明式物模型真实物理指标越限 (如高压超标、体温超温、Modbus 超温等)
            val tsl = tslResults[p.id]
            if (tsl != null && tsl.hasWarnings) {
                val warnDetails = tsl.values.filter { it.isWarning }
                    .mapNotNull { it.warningMessage }
                    .joinToString("; ")
                val reason = "【${tsl.protocolName}】$warnDetails"
                anomalies.add(
                    WatchdogAnomaly(
                        id = p.id,
                        topic = p.topic,
                        reason = reason,
                        timestamp = p.timestamp,
                        rawPacket = p
                    )
                )
                continue
            }

            // 2. 辅助兜底：智能工业故障与异常检测（杜绝 "alarm": 0 / false 等正常遥测误报）
            if (p.category.equals("ERROR", ignoreCase = true)) {
                anomalies.add(
                    WatchdogAnomaly(
                        id = p.id,
                        topic = p.topic,
                        reason = "链路通信标记异常 (ERROR)",
                        timestamp = p.timestamp,
                        rawPacket = p
                    )
                )
                continue
            }

            val (isError, errorReason) = isIndustrialPayloadError(p.payload)
            if (isError) {
                anomalies.add(
                    WatchdogAnomaly(
                        id = p.id,
                        topic = p.topic,
                        reason = errorReason,
                        timestamp = p.timestamp,
                        rawPacket = p
                    )
                )
            }
        }

        val rate = (packets.size.coerceAtMost(60) * 1.2).toInt()
        return LiveHealthWatchdogState(
            activeGatewayCount = gateways.size,
            packetRatePerMin = rate,
            anomalyCount = anomalies.size,
            anomalies = anomalies.take(15),
            isHealthy = anomalies.isEmpty()
        )
    }

    /**
     * 智能工业故障与异常载荷检测（精确辨识 "alarm": 0 / false 等常规零故障遥测，杜绝工业断路器/电表误报）
     */
    private fun isIndustrialPayloadError(payload: String): Pair<Boolean, String> {
        val trimmed = payload.trim()
        if (trimmed.isBlank()) return false to ""

        // 1. JSON 格式深度探测：解析真实数值，严格排除 0、false、"none"、"normal"
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                val json = org.json.JSONObject(trimmed)
                // 检查断路器跳闸报警 (trip)
                if (json.has("trip")) {
                    val tVal = json.opt("trip")
                    if (tVal is Boolean && tVal) return true to "断路器跳闸动作报警 (trip=true)"
                    if (tVal is Number && tVal.toInt() > 0) return true to "断路器跳闸动作报警 (trip=${tVal})"
                }
                // 检查告警标志 (alarm)
                if (json.has("alarm")) {
                    val aVal = json.opt("alarm")
                    if (aVal is Number && aVal.toInt() > 0) return true to "设备上报主动告警 (alarm=${aVal})"
                    if (aVal is Boolean && aVal) return true to "设备上报告警标志 (alarm=true)"
                    if (aVal is String && aVal.isNotBlank() && !aVal.equals("0", true) && !aVal.equals("none", true) && !aVal.equals("normal", true) && !aVal.equals("false", true) && !aVal.equals("ok", true)) {
                        return true to "设备上报告警状态: $aVal"
                    }
                }
                // 检查故障标志 (fault)
                if (json.has("fault")) {
                    val fVal = json.opt("fault")
                    if (fVal is Number && fVal.toInt() > 0) return true to "硬件故障代码 (fault=${fVal})"
                    if (fVal is Boolean && fVal) return true to "硬件故障标志 (fault=true)"
                }
                if (json.has("error_code")) {
                    val eVal = json.opt("error_code")
                    if (eVal is Number && eVal.toInt() > 0) return true to "错误代码 (error_code=${eVal})"
                }
                // 能被标准 JSON 解析且没有任何非零告警位，说明是一切正常的遥测数据（如断路器常规电压电流）！
                return false to ""
            } catch (_: Exception) {
                // 非合法 JSON，继续进行文本特征探测
            }
        }

        // 2. 文本特征探测
        val lower = trimmed.lowercase()
        return when {
            lower.contains("crc_err") || lower.contains("crc error") -> true to "CRC 校验失败特征"
            lower.contains("\"status\":\"error\"") || lower.contains("\"status\":\"fault\"") -> true to "设备状态报错"
            lower.contains("trip:true") || lower.contains("trip: true") -> true to "断路器跳闸报警"
            lower.contains("offline") -> true to "设备上报离线状态"
            lower.contains("timeout") -> true to "通信超时标志"
            else -> false to ""
        }
    }

    // --- 场景 1: 单条报文 AI 结构化透视与逆向反推 ---
    fun inspectPacketWithAi(packet: MqttLogPacket) {
        val inspectToken = packetInspectToken.incrementAndGet()
        inspectingPacket.value = packet
        isPacketInspecting.value = true
        packetInspectionResult.value = ""
        packetInspectionThinking.value = ""
        packetInspectJob?.cancel()

        packetInspectJob = viewModelScope.launch(Dispatchers.IO) {
            val cfg = aiConfig.value
            if (cfg.apiKey.isBlank()) {
                withContext(Dispatchers.Main) {
                    if (inspectToken == packetInspectToken.get()) {
                        packetInspectionResult.value = "⚠️ 未配置 AI 模型 API Key。请在「设置 - AI 大模型设置」中配置 API Key 后再使用 AI 分析功能。"
                        isPacketInspecting.value = false
                    }
                }
                return@launch
            }

            val matchedProtocols = protocolKnowledgeList.value.filter {
                it.topicFilter.isNotBlank() && (
                    MqttTopicUtil.matchesMqttTopic(it.topicFilter, packet.topic) ||
                    packet.topic.contains(it.topicFilter, ignoreCase = true)
                )
            }
            val protocolContext = if (matchedProtocols.isNotEmpty()) {
                "【本地已命中私有协议规则】:\n" + matchedProtocols.joinToString("\n---\n") {
                    "协议名称: ${it.name}\n规则描述: ${it.description}\n样例 Hex: ${it.sampleHex}"
                }
            } else {
                "【本地暂无该主题规则】: 请基于工业物联网私有协议通用规范（帧头AA 55/EB 90/Modbus/TLV/定长帧/心跳包等）进行逆向反推与字节切片分析。"
            }

            val inspectionPrompt = """
                请作为资深工业物联网协议逆向与排查专家，深度透视并解码以下捕获到的 MQTT 报文：
                
                【报文主题 Topic】: ${packet.topic}
                【报文序号】: ${packet.packetSeq}
                【接收时间】: ${packet.timestamp}
                【QoS 等级】: ${packet.qos}
                【数据载荷 Payload】:
                ```
                ${packet.payload}
                ```
                
                $protocolContext
                
                【排版与文本规范（严禁使用 LaTeX）】
                - ⚠️ 严禁使用任何 LaTeX 数学格式（严禁使用 '$'、'$$'、'\times'、'\text{}'、'\approx'、'^\circ' 等）呈现公式或工程单位！
                - 所有电工计算、数值及物理单位必须直接使用纯文本和标准 Unicode 符号（如直接写 ×, ÷, ≈, ±, ℃, V, A, W, Hz, 100% 等）输出，保障移动端清晰可读；
                
                【透视解析要求】
                请严格输出以下结构化内容：
                1. ### 1. 协议特征与类型推断
                   - 判定报文类型（心跳包/设备体征数据/控制应答/物模型JSON/私有Hex定长帧等）
                   - 识别报文格式（HEX 十六进制、UTF-8 文本或 JSON）
                2. ### 2. 字段字节切片对照表 (核心)
                   输出 Markdown 表格，列名包含: | 偏移量(Offset) | 字段名称 | 原始十六进制/原始值 | 物理量解析值 | 工程单位 | 详细说明 |
                   (若为 Hex 报文，逐字节切片拆解帧头、设备号、功能码、数据区各指标、校验码；若为 JSON，拆解各 key 含义)
                3. ### 3. 校验码审计与数值健康度
                   - CRC/LRC/累加和校验判定（推算校验算法与是否匹配）
                   - 关键指标阈值判断（是否有超标、异常体征或故障报警标志位）
                4. ### 4. 建议与协议沉淀
                   - 给出 SI 现场排查建议或一键存入协议知识库的建议说明
            """.trimIndent()

            val tempHistory = listOf(
                AiChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = "user",
                    content = inspectionPrompt,
                    timestamp = System.currentTimeMillis()
                )
            )

            try {
                aiAgentClient.chatStream(
                    config = cfg,
                    conversationHistory = tempHistory,
                    onChunk = onChunk@{ delta, isThinking ->
                        if (inspectToken != packetInspectToken.get()) return@onChunk
                        if (isThinking) {
                            packetInspectionThinking.value += delta
                        } else {
                            packetInspectionResult.value += delta
                        }
                    },
                    onToolAction = { _ -> },
                    onError = onError@{ err ->
                        if (inspectToken != packetInspectToken.get()) return@onError
                        packetInspectionResult.value = "AI 分析失败: $err"
                        isPacketInspecting.value = false
                    },
                    onComplete = onComplete@{ finalAnswer, finalReasoning ->
                        if (inspectToken != packetInspectToken.get()) return@onComplete
                        if (packetInspectionResult.value.isBlank() && finalAnswer.isNotBlank()) {
                            val cleaned = finalAnswer.trim()
                            if (cleaned != "null") {
                                packetInspectionResult.value = cleaned
                            }
                        }
                        if (packetInspectionThinking.value.isBlank() && finalReasoning.isNotBlank()) {
                            val cleanedReasoning = finalReasoning.trim()
                            if (cleanedReasoning != "null") {
                                packetInspectionThinking.value = cleanedReasoning
                            }
                        }
                        // 兑底：绝不允许弹窗以“一片空白”收尾
                        if (packetInspectionResult.value.isBlank()) {
                            val thinkingLen = packetInspectionThinking.value.trim().length
                            packetInspectionResult.value = if (thinkingLen > 0) {
                                "⚠️ 模型只输出了思考过程（$thinkingLen 字），未产出正文内容。通常是因为 max_tokens 被思考过程耗尽或被网关截断，请重试。"
                            } else {
                                "⚠️ 模型未返回任何内容（空响应），请检查网关日志或稍后重试。"
                            }
                        }
                        isPacketInspecting.value = false
                    },
                    onStepStreamReset = onStepStreamReset@{
                        if (inspectToken != packetInspectToken.get()) return@onStepStreamReset
                        packetInspectionResult.value = ""
                        packetInspectionThinking.value = ""
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 协程内任何意外异常都必须收敛状态，否则弹窗会永久卡在 loading
                if (inspectToken == packetInspectToken.get()) {
                    if (packetInspectionResult.value.isBlank()) {
                        packetInspectionResult.value = "⚠️ AI 分析异常：${e.message ?: e.javaClass.simpleName}"
                    }
                    isPacketInspecting.value = false
                }
            }
        }
    }

    fun dismissPacketInspection() {
        packetInspectToken.incrementAndGet()
        packetInspectJob?.cancel()
        packetInspectJob = null
        inspectingPacket.value = null
        isPacketInspecting.value = false
        packetInspectionResult.value = ""
        packetInspectionThinking.value = ""
    }

    fun continueInspectionInChat(packet: MqttLogPacket) {
        val analysis = packetInspectionResult.value
        dismissPacketInspection()
        navigateTo(AppScreen.AiChat)
        val followUpPrompt = "关于报文 [${packet.topic}] (Payload: ${packet.payload.take(60)}...) 的 AI 分析结果，我想深入追问："
        sendAiMessage(followUpPrompt)
    }

    fun saveInspectionAsProtocolKnowledge(packet: MqttLogPacket, ruleName: String, description: String) {
        val proto = ProtocolKnowledge(
            id = UUID.randomUUID().toString(),
            name = ruleName.ifBlank { packet.topic.substringAfterLast('/') + " 协议规则" },
            topicFilter = packet.topic,
            description = description.ifBlank { packetInspectionResult.value },
            sampleHex = packet.payload,
            createdAt = System.currentTimeMillis()
        )
        saveProtocolKnowledge(proto)
        showToast("已成功保存为新协议规则！")
    }

    // --- 场景 4: 一键生成“SI 现场验收与排查工程报告” ---
    fun generateFieldAcceptanceReport() {
        navigateTo(AppScreen.AiChat)
        val prompt = "请全面盘点当前 MQTT Broker 采集到的所有网关数据、内存实时流与通信质量，生成一份标准的《MQTT 工业物联网现场验收与排查工程报告》。请调用工具查询真实数据，报告必须包含：1. 现场工程概况；2. 网关与设备在线清单及吞吐；3. 通信质量与连通性评估；4. 业务指标与私有协议解码审计；5. 整改建议与交付验收结论。"
        sendAiMessage(prompt)
    }

    // --- 场景 5: 外部 Excel 日志免权限导入与权限自愈 ---

    fun openAllFilesAccessSettings(context: Context) {
        ArchivedExcelReader.openAllFilesAccessSettings(context)
        startAllFilesAccessProbe(context)
    }

    fun importExternalExcel(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = ArchivedExcelReader.importExcelFromUri(context, uri)
            result.onSuccess { file ->
                val summary = ArchivedExcelReader.analyzeExcelSummary(context, file.name)
                val rows = summary?.totalRows ?: 0
                val hint = if (rows > 0) {
                    "📂 已成功导入外部归档日志「${file.name}」（经原生流式引擎预检共包含 $rows 条报文，时间跨度: ${summary?.startTime ?: "-"} ~ ${summary?.endTime ?: "-"}）。我已为您建立分析就绪态，请告诉我您想了解什么？（例如：分析异常体征、统计热门主题、排查网关掉线等）"
                } else {
                    "📂 已成功导入外部 Excel 日志「${file.name}」，已存入应用内部安全目录。您可以直接向我提问分析该文件！"
                }
                withContext(Dispatchers.Main) {
                    showToast("成功导入: ${file.name}")
                    val session = currentSessionId.value
                    val welcomeMsg = AiChatMessage(
                        id = UUID.randomUUID().toString(),
                        sessionId = session,
                        role = "assistant",
                        content = hint,
                        timestamp = System.currentTimeMillis()
                    )
                    aiMessages.update { it + welcomeMsg }
                    storage.saveAiMessage(welcomeMsg)
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    showToast("导入失败: ${err.message}")
                }
            }
        }
    }

    /**
     * 效仿 ChatGPT / Codex 体验：支持输入框左侧 [+] 号选择 PDF 硬件协议、Excel 日志、JSON 或文本文件，随提问一并解析分析
     */
    fun sendAiMessageWithAttachment(
        context: Context,
        uri: Uri,
        fileName: String,
        extension: String,
        userPrompt: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val ext = extension.lowercase()
            // 若为归档导出的 MQTT 日志 (文件名含 export/log/mqtt)，走多维日志宏观画像分析
            val isMqttLogArchive = (ext == "xlsx" || ext == "xls") &&
                (fileName.contains("export", ignoreCase = true) || fileName.contains("mqtt", ignoreCase = true) || fileName.contains("log", ignoreCase = true))

            if (isMqttLogArchive) {
                val result = ArchivedExcelReader.importExcelFromUri(context, uri)
                result.onSuccess { file ->
                    val summary = ArchivedExcelReader.analyzeExcelSummary(context, file.name)
                    val rows = summary?.totalRows ?: 0
                    val prompt = if (userPrompt.isNotBlank()) {
                        "【已附加现场数据日志】: ${file.name} (共 $rows 条报文，时间范围: ${summary?.startTime ?: "-"} ~ ${summary?.endTime ?: "-"})\n\n用户提问与排查要求:\n$userPrompt"
                    } else {
                        "【已附加现场数据日志】: ${file.name} (共 $rows 条报文，时间范围: ${summary?.startTime ?: "-"} ~ ${summary?.endTime ?: "-"})\n请流式分析此日志的报文概况、各网关通信健康度与潜在异常指标。"
                    }
                    withContext(Dispatchers.Main) {
                        sendAiMessage(prompt)
                    }
                }.onFailure { err ->
                    withContext(Dispatchers.Main) {
                        showToast("日志导入失败: ${err.message}")
                    }
                }
            } else {
                // 统一调用全能协议文档解析引擎 (支持 PDF / Word docx+doc / Excel xlsx+xls / 纯文本规约)
                val docText = com.example.util.ProtocolDocumentParser.extractTextFromUri(context, uri, fileName, ext)
                val prompt = if (userPrompt.isNotBlank()) {
                    "【已附加硬件协议文档】: $fileName\n$docText\n\n用户提问与逆向要求:\n$userPrompt"
                } else {
                    "【已附加硬件协议文档】: $fileName\n$docText\n\n请帮我深入分析该协议手册，梳理出通信报文的数据帧结构、各字段偏移量、数据类型、缩放系数与告警阈值，并直接调用 save_tsl_protocol 工具为我创建并激活 TSL 物模型！"
                }
                withContext(Dispatchers.Main) {
                    sendAiMessage(prompt)
                }
            }
        }
    }

    // =========================================================================
    // TSL 物模型协议库管理方法
    // =========================================================================

    /**
     * 动态设置指定协议在消息卡片胶囊小药丸上展示的核心关键指标（AI 对话联动设定）
     */
    fun setTslProtocolKeyIndicator(protocolQuery: String, fieldQuery: String): String {
        val protocols = storage.loadAllTslProtocols()
        val targetProto = protocols.find { p ->
            p.id.equals(protocolQuery, ignoreCase = true) ||
            p.name.contains(protocolQuery, ignoreCase = true) ||
            protocolQuery.contains(p.name, ignoreCase = true) ||
            p.matchTopic.equals(protocolQuery, ignoreCase = true)
        } ?: return "未找到名称或主题匹配【$protocolQuery】的 TSL 物模型协议。当前已加载协议包括: ${protocols.joinToString { it.name }}"

        val targetField = targetProto.fields.find { f ->
            f.identifier.equals(fieldQuery, ignoreCase = true) ||
            f.name.contains(fieldQuery, ignoreCase = true) ||
            fieldQuery.contains(f.name, ignoreCase = true)
        } ?: return "在协议【${targetProto.name}】中未匹配到字段【$fieldQuery】。支持的字段包括: ${targetProto.fields.joinToString(", ") { "${it.name}(${it.identifier})" }}"

        val updatedFields = targetProto.fields.map { f ->
            f.copy(isKeyIndicator = (f.identifier == targetField.identifier))
        }
        val updatedProto = targetProto.copy(fields = updatedFields)

        saveTslProtocol(updatedProto)
        return "【核心指标设定成功】\n协议: ${targetProto.name}\n指定胶囊核心指标: ${targetField.name} (${targetField.identifier})\n物理单位: ${targetField.unit.ifBlank { "无" }}\n\n现场报文卡片的小药丸已即时联动刷新，无告警时将优先呈现该指标！"
    }

    fun saveTslProtocol(protocol: com.example.model.TslProtocol) {
        viewModelScope.launch(Dispatchers.IO) {
            storage.saveTslProtocol(protocol)

            // 自动同步一条 ProtocolKnowledge 镜像，以标准格式化 JSON 存储，确保工作台立即可见且可编辑原 JSON
            val mirrorKnowledge = ProtocolKnowledge(
                id = protocol.id,
                name = protocol.name,
                topicFilter = protocol.matchTopic,
                description = protocol.toJson().toString(2),
                sampleHex = "",
                createdAt = System.currentTimeMillis()
            )
            storage.saveProtocolKnowledge(mirrorKnowledge)

            val updatedTsl = storage.loadEnabledTslProtocols()
            val updatedKnowledge = storage.loadAllProtocolKnowledge()
            withContext(Dispatchers.Main) {
                tslProtocols.value = updatedTsl
                protocolKnowledgeList.value = updatedKnowledge
                reparseAllLivePacketsWithTsl()
                showToast("TSL 协议【${protocol.name}】已保存并生效！")
            }
        }
    }

    fun deleteTslProtocol(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            storage.deleteTslProtocol(id)
            storage.deleteProtocolKnowledge(id)
            val updatedTsl = storage.loadEnabledTslProtocols()
            val updatedKnowledge = storage.loadAllProtocolKnowledge()
            withContext(Dispatchers.Main) {
                tslProtocols.value = updatedTsl
                protocolKnowledgeList.value = updatedKnowledge
                reparseAllLivePacketsWithTsl()
                showToast("协议已删除")
            }
        }
    }

    fun toggleTslProtocol(id: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            storage.toggleTslProtocolEnabled(id, enabled)
            val updated = storage.loadEnabledTslProtocols()
            withContext(Dispatchers.Main) {
                tslProtocols.value = updated
                reparseAllLivePacketsWithTsl()
                showToast(if (enabled) "协议已启用并实时生效" else "协议已停用")
            }
        }
    }

    fun importTslProtocolFromJson(jsonStr: String): Boolean {
        return try {
            val json = org.json.JSONObject(jsonStr.trim())
            val protocol = com.example.model.TslProtocol.fromJson(json)
            saveTslProtocol(protocol)
            true
        } catch (e: Exception) {
            showToast("TSL 协议导入失败: ${e.message}")
            false
        }
    }

    fun reparseAllLivePacketsWithTsl() {
        val protos = tslProtocols.value
        val packets = livePackets.value
        if (protos.isEmpty() || packets.isEmpty()) {
            tslParseResults.value = emptyMap()
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            val map = mutableMapOf<String, com.example.model.TslParseResult>()
            for (pkt in packets) {
                try {
                    val res = com.example.engine.TslParseEngine.tryParse(
                        topic = pkt.topic,
                        payload = pkt.payload,
                        category = pkt.category,
                        protocols = protos
                    )
                    if (res != null) {
                        map[pkt.id] = res
                    }
                } catch (e: Exception) {
                    Log.w("MqttAssistantViewModel", "Reparse failed for packet ${pkt.id}", e)
                }
            }
            withContext(Dispatchers.Main) {
                tslParseResults.value = map
            }
        }
    }

    // ==========================================
    // 应用自动检测与全自动在线更新状态机
    // ==========================================
    val updateUiState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    private var downloadedApkFile: File? = null

    fun checkForUpdate(context: Context, isManual: Boolean = false) {
        viewModelScope.launch {
            if (isManual) {
                updateUiState.value = UpdateUiState.Checking
            }
            when (val result = AppUpdateManager.checkUpdate(context, isManual)) {
                is UpdateCheckResult.HasUpdate -> {
                    updateUiState.value = UpdateUiState.UpdateAvailable(result.info)
                }
                is UpdateCheckResult.NoUpdate -> {
                    if (isManual) {
                        updateUiState.value = UpdateUiState.Idle
                        showToast("当前已是最新版本 (v${result.currentVersion})")
                    } else {
                        updateUiState.value = UpdateUiState.Idle
                    }
                }
                is UpdateCheckResult.Ignored -> {
                    updateUiState.value = UpdateUiState.Idle
                }
                is UpdateCheckResult.Error -> {
                    if (isManual) {
                        updateUiState.value = UpdateUiState.Idle
                        showToast("检查更新失败: ${result.message}")
                    } else {
                        updateUiState.value = UpdateUiState.Idle
                    }
                }
            }
        }
    }

    fun startDownloadUpdate(context: Context, info: UpdateInfo) {
        viewModelScope.launch {
            updateUiState.value = UpdateUiState.Downloading(info, 0f, 0L, info.fileSize, "正在优选测速...", "智能路由探测")
            val downloadRes = AppUpdateManager.downloadApk(context, info) { progress, downloaded, total, speedText, channelName ->
                updateUiState.value = UpdateUiState.Downloading(info, progress, downloaded, total, speedText, channelName)
            }
            downloadRes.onSuccess { apkFile ->
                downloadedApkFile = apkFile
                if (!AppUpdateManager.canInstallPackages(context)) {
                    updateUiState.value = UpdateUiState.PermissionRequired(info, apkFile)
                } else {
                    updateUiState.value = UpdateUiState.ReadyToInstall(info, apkFile)
                    // 自动尝试直接调起系统安装器
                    AppUpdateManager.installApk(context, apkFile)
                }
            }.onFailure { err ->
                updateUiState.value = UpdateUiState.Error(err.localizedMessage ?: "下载安装包失败")
            }
        }
    }

    fun openBrowserDownload(context: Context, url: String) {
        AppUpdateManager.openInBrowser(context, url)
    }

    fun installDownloadedApk(context: Context, apkFile: File) {
        if (!AppUpdateManager.canInstallPackages(context)) {
            val state = updateUiState.value
            val info = if (state is UpdateUiState.ReadyToInstall) state.info 
                       else if (state is UpdateUiState.PermissionRequired) state.info 
                       else null
            if (info != null) {
                updateUiState.value = UpdateUiState.PermissionRequired(info, apkFile)
            }
            context.startActivity(AppUpdateManager.createInstallPermissionIntent(context))
        } else {
            val res = AppUpdateManager.installApk(context, apkFile)
            if (res.isFailure) {
                showToast("调起安装失败: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    fun ignoreCurrentUpdate(context: Context, tagName: String) {
        AppUpdateManager.ignoreVersion(context, tagName)
        updateUiState.value = UpdateUiState.Idle
        showToast("已忽略版本 $tagName，后续启动不再提示")
    }

    fun dismissUpdateDialog() {
        updateUiState.value = UpdateUiState.Idle
    }

    override fun onCleared() {
        super.onCleared()
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        MqttClientManager.onMessageReceived = null
        MqttClientManager.onConnectionStateChanged = null
        reconnectJob?.cancel()
    }
}

/**
 * 应用全自动在线升级 UI 交互状态
 */
sealed class UpdateUiState {
    object Idle : UpdateUiState()
    object Checking : UpdateUiState()
    data class UpdateAvailable(val info: UpdateInfo) : UpdateUiState()
    data class Downloading(
        val info: UpdateInfo,
        val progress: Float,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedText: String = "",
        val currentChannel: String = ""
    ) : UpdateUiState()
    data class ReadyToInstall(val info: UpdateInfo, val apkFile: File) : UpdateUiState()
    data class PermissionRequired(val info: UpdateInfo, val apkFile: File) : UpdateUiState()
    data class Error(val message: String) : UpdateUiState()
}
