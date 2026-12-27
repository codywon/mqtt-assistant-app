package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.data.db.MqttDatabaseHelper
import com.example.model.AiAgentConfig
import com.example.model.AiChatMessage
import com.example.model.AiChatSession
import com.example.model.BrokerProfile
import com.example.model.MqttLogPacket
import com.example.model.ProtocolKnowledge
import com.example.model.PublishPreset
import com.example.model.SubscriptionItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * High-performance Storage Repository for MQTT Assistant.
 * Fully backed by native SQLite database (mqtt_assistant.db).
 * Ensures all Broker profiles, Subscriptions, Publish presets, Topic filters,
 * and Live MQTT message packets persist permanently across app restarts and reboots.
 */
class MqttStorageRepository(context: Context) {

    private val dbHelper = MqttDatabaseHelper.getInstance(context)
    private val prefs: SharedPreferences =
        context.getSharedPreferences("mqtt_assistant_storage", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_ACTIVE_BROKER_ID = "key_active_broker_id"
        private const val KEY_INCLUDE_TOPIC_FILTERS = "key_include_topic_filters"
        private const val KEY_EXCLUDE_TOPIC_FILTERS = "key_exclude_topic_filters"
        private const val KEY_BG_KEEPALIVE = "key_background_keepalive_enabled"
        private const val KEY_WAKE_LOCK = "key_wake_lock_enabled"
        private const val KEY_AUTO_START = "key_auto_start_enabled"
        private const val KEY_PROCESS_GUARD = "key_process_guard_enabled"
        private const val KEY_LEGACY_MIGRATED = "key_legacy_migrated_to_sqlite"
    }

    init {
        migrateLegacyPreferencesIfNeeded()
    }

    /**
     * Seamlessly migrates existing user data from SharedPreferences to SQLite if present.
     */
    private fun migrateLegacyPreferencesIfNeeded() {
        if (!prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) {
            try {
                // 1. Migrate broker profiles
                val brokerJson = prefs.getString("key_broker_profiles", null)
                if (!brokerJson.isNullOrBlank()) {
                    val array = JSONArray(brokerJson)
                    val list = mutableListOf<BrokerProfile>()
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        list.add(
                            BrokerProfile(
                                id = obj.optString("id", "b$i"),
                                name = obj.optString("name", "Broker $i"),
                                host = obj.optString("host", "broker.emqx.io"),
                                port = obj.optInt("port", 1883),
                                clientId = obj.optString("clientId", "client_mobile_th0201"),
                                username = obj.optString("username", ""),
                                password = obj.optString("password", ""),
                                protocol = obj.optString("protocol", "MQTT 3.1.1"),
                                cleanSession = obj.optBoolean("cleanSession", true),
                                tlsEnabled = obj.optBoolean("tlsEnabled", false),
                                keepAlive = obj.optInt("keepAlive", 60)
                            )
                        )
                    }
                    if (list.isNotEmpty()) {
                        dbHelper.saveBrokerProfiles(list)
                    }
                }

                // 2. Migrate subscriptions
                val subJson = prefs.getString("key_subscriptions", null)
                if (!subJson.isNullOrBlank()) {
                    val array = JSONArray(subJson)
                    val list = mutableListOf<SubscriptionItem>()
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        list.add(
                            SubscriptionItem(
                                id = obj.optString("id", "s$i"),
                                topic = obj.optString("topic", ""),
                                qos = obj.optInt("qos", 0),
                                msgCount = obj.optInt("msgCount", 0),
                                lastTimeText = obj.optString("lastTimeText", "等待数据"),
                                isEnabled = obj.optBoolean("isEnabled", true),
                                dotColorHex = obj.optLong("dotColorHex", 0xFF10B981),
                                name = obj.optString("name", ""),
                                retainHandling = obj.optInt("retainHandling", 2)
                            )
                        )
                    }
                    if (list.isNotEmpty()) {
                        dbHelper.saveSubscriptions(list)
                    }
                }

                // 3. Migrate presets
                val presetJson = prefs.getString("key_publish_presets", null)
                if (!presetJson.isNullOrBlank()) {
                    val array = JSONArray(presetJson)
                    val list = mutableListOf<PublishPreset>()
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        list.add(
                            PublishPreset(
                                id = obj.optString("id", "p$i"),
                                name = obj.optString("name", "配置 $i"),
                                topic = obj.optString("topic", ""),
                                qos = obj.optInt("qos", 0),
                                retain = obj.optBoolean("retain", false),
                                payload = obj.optString("payload", "{}"),
                                isHex = obj.optBoolean("isHex", false)
                            )
                        )
                    }
                    if (list.isNotEmpty()) {
                        dbHelper.savePublishPresets(list)
                    }
                }

                prefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    // ==========================================
    // 1. Broker Profiles (SQLite Backed)
    // ==========================================

    fun loadBrokerProfiles(): List<BrokerProfile> {
        val list = dbHelper.loadBrokerProfiles()
        return list.ifEmpty { defaultBrokerProfiles() }
    }

    fun saveBrokerProfiles(profiles: List<BrokerProfile>) {
        dbHelper.saveBrokerProfiles(profiles)
    }

    fun loadActiveBrokerId(): String {
        return dbHelper.loadSetting(KEY_ACTIVE_BROKER_ID, "")
    }

    fun saveActiveBrokerId(id: String) {
        dbHelper.saveSetting(KEY_ACTIVE_BROKER_ID, id)
    }

    private fun defaultBrokerProfiles(): List<BrokerProfile> = emptyList()

    // ==========================================
    // 2. Subscriptions (SQLite Backed)
    // ==========================================

    fun loadSubscriptions(): List<SubscriptionItem> {
        val list = dbHelper.loadSubscriptions()
        return list.ifEmpty { defaultSubscriptions() }
    }

    fun saveSubscriptions(subscriptions: List<SubscriptionItem>) {
        dbHelper.saveSubscriptions(subscriptions)
    }

    private fun defaultSubscriptions(): List<SubscriptionItem> = emptyList()

    // ==========================================
    // 3. Publish Presets (SQLite Backed)
    // ==========================================

    fun loadPublishPresets(): List<PublishPreset> {
        val list = dbHelper.loadPublishPresets()
        return list.ifEmpty { defaultPublishPresets() }
    }

    fun savePublishPresets(presets: List<PublishPreset>) {
        dbHelper.savePublishPresets(presets)
    }

    private fun defaultPublishPresets(): List<PublishPreset> = emptyList()

    // ==========================================
    // 4. Topic Filter Rules (SQLite Backed)
    // ==========================================

    fun loadIncludeTopicFilters(): List<String> {
        val raw = dbHelper.loadSetting(KEY_INCLUDE_TOPIC_FILTERS, "")
        if (raw.isBlank()) return emptyList()
        return raw.split(";;;").filter { it.isNotBlank() }
    }

    fun saveIncludeTopicFilters(filters: List<String>) {
        val serialized = filters.filter { it.isNotBlank() }.joinToString(";;;")
        dbHelper.saveSetting(KEY_INCLUDE_TOPIC_FILTERS, serialized)
    }

    fun loadExcludeTopicFilters(): List<String> {
        val raw = dbHelper.loadSetting(KEY_EXCLUDE_TOPIC_FILTERS, "")
        if (raw.isBlank()) return emptyList()
        return raw.split(";;;").filter { it.isNotBlank() }
    }

    fun saveExcludeTopicFilters(filters: List<String>) {
        val serialized = filters.filter { it.isNotBlank() }.joinToString(";;;")
        dbHelper.saveSetting(KEY_EXCLUDE_TOPIC_FILTERS, serialized)
    }

    // ==========================================
    // 5. KeepAlive & Background Settings
    // ==========================================

    fun loadBackgroundKeepAlive(): Boolean {
        val v = dbHelper.loadSetting(KEY_BG_KEEPALIVE, "true")
        return v.toBooleanStrictOrNull() ?: true
    }

    fun saveBackgroundKeepAlive(enabled: Boolean) {
        dbHelper.saveSetting(KEY_BG_KEEPALIVE, enabled.toString())
    }

    fun loadWakeLock(): Boolean {
        val v = dbHelper.loadSetting(KEY_WAKE_LOCK, "true")
        return v.toBooleanStrictOrNull() ?: true
    }

    fun saveWakeLock(enabled: Boolean) {
        dbHelper.saveSetting(KEY_WAKE_LOCK, enabled.toString())
    }

    fun loadAutoStartEnabled(): Boolean {
        val v = dbHelper.loadSetting(KEY_AUTO_START, "false")
        return v.toBooleanStrictOrNull() ?: false
    }

    fun saveAutoStartEnabled(enabled: Boolean) {
        dbHelper.saveSetting(KEY_AUTO_START, enabled.toString())
    }

    fun loadProcessGuardEnabled(): Boolean {
        val v = dbHelper.loadSetting(KEY_PROCESS_GUARD, "true")
        return v.toBooleanStrictOrNull() ?: true
    }

    fun saveProcessGuardEnabled(enabled: Boolean) {
        dbHelper.saveSetting(KEY_PROCESS_GUARD, enabled.toString())
    }

    fun loadAutoReconnect(): Boolean {
        val v = dbHelper.loadSetting("key_auto_reconnect", "true")
        return v.toBooleanStrictOrNull() ?: true
    }

    fun saveAutoReconnect(enabled: Boolean) {
        dbHelper.saveSetting("key_auto_reconnect", enabled.toString())
    }

    fun loadReconnectInterval(): Int {
        val v = dbHelper.loadSetting("key_reconnect_interval", "5")
        return v.toIntOrNull() ?: 5
    }

    fun saveReconnectInterval(sec: Int) {
        dbHelper.saveSetting("key_reconnect_interval", sec.toString())
    }

    fun loadMaxReconnectAttempts(): Int {
        val v = dbHelper.loadSetting("key_max_reconnect_attempts", "3")
        return v.toIntOrNull() ?: 3
    }

    fun saveMaxReconnectAttempts(attempts: Int) {
        dbHelper.saveSetting("key_max_reconnect_attempts", attempts.toString())
    }

    fun loadAutoRotate(): Boolean {
        val v = dbHelper.loadSetting("key_auto_rotate", "true")
        return v.toBooleanStrictOrNull() ?: true
    }

    fun saveAutoRotate(enabled: Boolean) {
        dbHelper.saveSetting("key_auto_rotate", enabled.toString())
    }

    fun loadAutoExportExcel(): Boolean {
        val v = dbHelper.loadSetting("key_auto_export_excel", "false")
        return v.toBooleanStrictOrNull() ?: false
    }

    fun saveAutoExportExcel(enabled: Boolean) {
        dbHelper.saveSetting("key_auto_export_excel", enabled.toString())
    }

    fun loadBufferThreshold(): Int {
        val v = dbHelper.loadSetting("key_buffer_threshold", "10000")
        return v.toIntOrNull() ?: 10000
    }

    fun saveBufferThreshold(threshold: Int) {
        dbHelper.saveSetting("key_buffer_threshold", threshold.toString())
    }

    // ==========================================
    // 6. MQTT Live & Historical Packets (SQLite)
    // ==========================================

    fun savePacket(packet: MqttLogPacket, maxBuffer: Int = 10000) {
        dbHelper.insertPacket(packet, maxBuffer)
    }

    fun savePackets(packets: List<MqttLogPacket>, maxBuffer: Int = 10000) {
        dbHelper.insertPackets(packets, maxBuffer)
    }

    fun loadRecentPackets(limit: Int = 300): List<MqttLogPacket> {
        return dbHelper.loadRecentPackets(limit)
    }

    fun loadAllPacketsForExport(limit: Int = 10000): List<Pair<MqttLogPacket, Long>> {
        return dbHelper.loadAllPacketsForExport(limit)
    }

    fun exportPacketsStream(
        limit: Int = 10000,
        maxCreatedAt: Long = Long.MAX_VALUE,
        consumer: (packet: MqttLogPacket, createdAt: Long) -> Unit
    ): Int {
        return dbHelper.exportPacketsStream(limit, maxCreatedAt, consumer)
    }

    fun deletePacketsBefore(maxCreatedAt: Long): Int {
        return dbHelper.deletePacketsBefore(maxCreatedAt)
    }

    fun clearAllPackets() {
        dbHelper.clearAllPackets()
    }

    fun vacuumDatabase() {
        dbHelper.vacuumDatabase()
    }

    fun getPacketCount(): Long {
        return dbHelper.getPacketCount()
    }

    fun getDatabaseSizeBytes(context: Context): Long {
        return dbHelper.getDatabaseSizeBytes(context)
    }

    // ==========================================
    // 7. AI Agent & Protocol Knowledge
    // ==========================================

    fun executeReadOnlyQuery(sql: String): List<Map<String, String>> {
        return dbHelper.executeReadOnlyQuery(sql)
    }

    fun saveProtocolKnowledge(item: ProtocolKnowledge) {
        dbHelper.saveProtocolKnowledge(item)
    }

    fun loadAllProtocolKnowledge(): List<ProtocolKnowledge> {
        return dbHelper.loadAllProtocolKnowledge()
    }

    fun deleteProtocolKnowledge(id: String) {
        dbHelper.deleteProtocolKnowledge(id)
    }

    fun saveAiSession(session: AiChatSession) {
        dbHelper.saveAiSession(session)
    }

    fun loadAllAiSessions(): List<AiChatSession> {
        return dbHelper.loadAllAiSessions()
    }

    fun updateAiSessionTitle(sessionId: String, title: String) {
        dbHelper.updateAiSessionTitle(sessionId, title)
    }

    fun deleteAiSession(sessionId: String) {
        dbHelper.deleteAiSession(sessionId)
    }

    fun saveAiMessage(msg: AiChatMessage) {
        dbHelper.saveAiMessage(msg)
    }

    fun loadAiMessages(sessionId: String = "default", limit: Int = 100): List<AiChatMessage> {
        return dbHelper.loadAiMessages(sessionId, limit)
    }

    fun clearAiMessages(sessionId: String? = null) {
        dbHelper.clearAiMessages(sessionId)
    }

    fun deleteAiMessage(id: String) {
        dbHelper.deleteAiMessage(id)
    }

    fun loadAiConfig(): AiAgentConfig {
        val apiKey = dbHelper.loadSetting("ai_api_key", "")
        val baseUrl = dbHelper.loadSetting("ai_base_url", "https://api.deepseek.com")
        var modelName = dbHelper.loadSetting("ai_model_name", "deepseek-v4-flash")
        if (modelName.isBlank() || modelName == "deepseek-chat") {
            modelName = "deepseek-v4-flash"
        }
        val customPrompt = dbHelper.loadSetting("ai_custom_prompt", "")
        val tempStr = dbHelper.loadSetting("ai_temperature", "0.3")
        val maxTokensStr = dbHelper.loadSetting("ai_max_tokens", "8192")
        var maxTokensVal = maxTokensStr.toIntOrNull() ?: 8192
        // 思考模型(reasoning)会先消耗大量 token，max_tokens 过小会导致正文 content 为空
        if (maxTokensVal < 4096) {
            maxTokensVal = 8192
        }
        val contextWindowStr = dbHelper.loadSetting("ai_context_window", "1048576")
        var contextWindowVal = contextWindowStr.toIntOrNull() ?: 1048576
        if (contextWindowVal <= 32768) {
            contextWindowVal = 1048576
        }
        val thresholdStr = dbHelper.loadSetting("ai_compaction_threshold", "0.7")
        return AiAgentConfig(
            apiKey = apiKey,
            baseUrl = baseUrl.ifBlank { "https://api.deepseek.com" },
            modelName = modelName,
            customPrompt = customPrompt,
            temperature = tempStr.toDoubleOrNull() ?: 0.3,
            maxTokens = maxTokensVal,
            contextWindow = contextWindowVal,
            compactionThreshold = thresholdStr.toDoubleOrNull() ?: 0.7
        )
    }

    fun saveAiConfig(config: AiAgentConfig) {
        dbHelper.saveSetting("ai_api_key", config.apiKey)
        dbHelper.saveSetting("ai_base_url", config.baseUrl)
        dbHelper.saveSetting("ai_model_name", config.modelName)
        dbHelper.saveSetting("ai_custom_prompt", config.customPrompt)
        dbHelper.saveSetting("ai_temperature", config.temperature.toString())
        dbHelper.saveSetting("ai_max_tokens", config.maxTokens.toString())
        dbHelper.saveSetting("ai_context_window", config.contextWindow.toString())
        dbHelper.saveSetting("ai_compaction_threshold", config.compactionThreshold.toString())
    }

    // =========================================================================
    // TSL 物模型协议库 (委托至 MqttDatabaseHelper)
    // =========================================================================

    fun saveTslProtocol(protocol: com.example.model.TslProtocol) = dbHelper.saveTslProtocol(protocol)
    fun saveTslProtocols(protocols: List<com.example.model.TslProtocol>) = dbHelper.saveTslProtocols(protocols)
    fun loadAllTslProtocols(): List<com.example.model.TslProtocol> = dbHelper.loadAllTslProtocols()
    fun loadEnabledTslProtocols(): List<com.example.model.TslProtocol> = dbHelper.loadEnabledTslProtocols()
    fun toggleTslProtocolEnabled(id: String, enabled: Boolean) = dbHelper.toggleTslProtocolEnabled(id, enabled)
    fun deleteTslProtocol(id: String) = dbHelper.deleteTslProtocol(id)
    fun hasTslProtocol(id: String): Boolean = dbHelper.hasTslProtocol(id)

    /**
     * 初始化内置 TSL 协议模板（仅首次安装时执行，已存在则跳过）
     */
    fun initBuiltinTslProtocols() {
        val builtins = com.example.engine.TslBuiltinTemplates.getAll()
        for (proto in builtins) {
            if (!hasTslProtocol(proto.id)) {
                saveTslProtocol(proto)
            }
        }
    }
}
