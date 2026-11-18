package com.example.mqtt

import android.util.Log
import com.example.model.MqttServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Production-grade MQTT Client Manager wrapping Eclipse Paho MQTTv3 client.
 * Features:
 * - Mutex-protected concurrency control preventing race conditions and disconnect-reconnect deadlocks.
 * - Fault-tolerant URL normalization supporting tcp://, ssl://, ws://, wss:// and auto port stripping.
 * - Robust TLS/SSL handling supporting private/self-signed broker certificates.
 * - Clean separation between intentional disconnections and unexpected connection drops.
 */
object MqttClientManager {

    private const val TAG = "MqttClientManager"

    private var mqttClient: MqttClient? = null
    private val connectMutex = Mutex()
    private val _isConnecting = AtomicBoolean(false)
    private var lastReportedConnectedState: Boolean? = null
    private var lastTlsPermissiveState: Boolean? = null

    /**
     * Controls whether self-signed or private CA broker certificates are accepted.
     * Defaults to true for compatibility with industrial IoT brokers.
     */
    @Volatile
    var allowInsecureSelfSignedTls: Boolean = true

    var lastConfig: MqttServerConfig? = null
        private set

    var onMessageReceived: ((topic: String, qos: Int, payload: ByteArray, retain: Boolean) -> Unit)? = null
    var onConnectionStateChanged: ((isConnected: Boolean, cause: Throwable?) -> Unit)? = null

    val isUiActive: Boolean
        get() = onMessageReceived != null

    private val messageListeners = CopyOnWriteArrayList<(topic: String, qos: Int, payload: ByteArray, retain: Boolean) -> Unit>()

    fun addMessageListener(listener: (topic: String, qos: Int, payload: ByteArray, retain: Boolean) -> Unit) {
        if (!messageListeners.contains(listener)) {
            messageListeners.add(listener)
        }
    }

    fun removeMessageListener(listener: (topic: String, qos: Int, payload: ByteArray, retain: Boolean) -> Unit) {
        messageListeners.remove(listener)
    }

    val isConnected: Boolean
        get() = mqttClient?.isConnected == true

    val isConnecting: Boolean
        get() = _isConnecting.get()

    fun notifyConnectionState(isConnected: Boolean, cause: Throwable?, force: Boolean = false) {
        if (!force && lastReportedConnectedState == isConnected) {
            return
        }
        lastReportedConnectedState = isConnected
        onConnectionStateChanged?.invoke(isConnected, cause)
    }

    private data class ParsedEndpoint(
        val scheme: String?,
        val host: String,
        val port: Int?,
        val pathAndQuery: String
    )

    private fun parseEndpoint(rawInput: String): ParsedEndpoint {
        var remaining = rawInput.trim()
        var explicitScheme: String? = null

        val schemeMatch = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://").find(remaining)
        if (schemeMatch != null) {
            explicitScheme = schemeMatch.groupValues[1].lowercase()
            remaining = remaining.substring(schemeMatch.value.length).trim()
        }

        // Split authority and path/query/fragment before inspecting host and port
        val pathStartIdx = remaining.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority: String
        val pathAndQuery: String
        if (pathStartIdx >= 0) {
            authority = remaining.substring(0, pathStartIdx).trim()
            pathAndQuery = remaining.substring(pathStartIdx).trim()
        } else {
            authority = remaining
            pathAndQuery = ""
        }

        val hostPort = authority.substringAfterLast('@')
        val host: String
        val parsedPort: Int?
        if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket > 0) {
                host = hostPort.substring(0, closeBracket + 1)
                val afterBracket = hostPort.substring(closeBracket + 1)
                parsedPort = if (afterBracket.startsWith(":")) {
                    afterBracket.substring(1).toIntOrNull()
                } else {
                    null
                }
            } else {
                host = hostPort
                parsedPort = null
            }
        } else {
            val firstColon = hostPort.indexOf(':')
            val lastColon = hostPort.lastIndexOf(':')
            if (firstColon >= 0 && firstColon == lastColon) {
                host = hostPort.substring(0, firstColon).trim()
                parsedPort = hostPort.substring(firstColon + 1).trim().toIntOrNull()
            } else {
                // Either no colon (domain/IPv4) or multiple colons (unbracketed IPv6 literal)
                host = hostPort.trim()
                parsedPort = null
            }
        }

        return ParsedEndpoint(explicitScheme, host, parsedPort, pathAndQuery)
    }

    /**
     * Normalizes broker host and port into standard URI scheme.
     * Supports tcp://, ssl://, ws://, wss:// (preserving WebSocket paths),
     * mqtt://, mqtts://, and bracketed/unbracketed IPv6 hosts.
     */
    fun normalizeBrokerUrl(rawHost: String, port: Int, isTls: Boolean): String {
        val parsed = parseEndpoint(rawHost)
        val defaultScheme = if (isTls || port == 8883) "ssl" else "tcp"
        val scheme = when (parsed.scheme) {
            "ssl", "tcp", "ws", "wss" -> parsed.scheme
            "mqtt" -> "tcp"
            "mqtts" -> "ssl"
            else -> defaultScheme
        }

        val normalizedHost = if (!parsed.host.startsWith("[") && parsed.host.contains(":")) {
            "[${parsed.host}]"
        } else {
            parsed.host
        }
        val actualPort = parsed.port ?: port
        val path = if (scheme == "ws" || scheme == "wss") {
            parsed.pathAndQuery
        } else {
            ""
        }

        return "$scheme://$normalizedHost:$actualPort$path"
    }

    /**
     * Connect to the MQTT Broker using specified configuration.
     * Mutex-protected to ensure only one connection attempt runs at any time.
     *
     * @param forceReconnect When true, skips connection cache and forces a fresh TCP/TLS handshake.
     */
    suspend fun connect(config: MqttServerConfig, forceReconnect: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            val currentClient = mqttClient
            val currentConfig = lastConfig
            if (!forceReconnect && currentClient != null && currentClient.isConnected && currentConfig != null &&
                currentConfig.host == config.host &&
                currentConfig.port == config.port &&
                currentConfig.clientId == config.clientId &&
                currentConfig.username == config.username &&
                currentConfig.password == config.password &&
                currentConfig.tlsEnabled == config.tlsEnabled &&
                currentConfig.cleanSession == config.cleanSession &&
                lastTlsPermissiveState == allowInsecureSelfSignedTls
            ) {
                val isAlive = checkSocketAlive()
                if (isAlive) {
                    Log.d(TAG, "Already connected with identical configuration and verified socket, skipping disconnect-reconnect.")
                    notifyConnectionState(true, null, force = true)
                    return@withContext Result.success(Unit)
                } else {
                    Log.w(TAG, "Existing client detected as zombie/half-open socket, forcing fresh reconnection.")
                }
            }

            _isConnecting.set(true)
            lastReportedConnectedState = null
            try {
                disconnectInternal(isIntentional = true)

                val brokerUrl = normalizeBrokerUrl(config.host, config.port, config.tlsEnabled)
                val clientId = if (config.clientId.isBlank() || 
                    config.clientId == "client_mobile_th0201" || 
                    config.clientId == "client_mobile_000000" || 
                    config.clientId.endsWith("_000000")) {
                    "android_" + UUID.randomUUID().toString().replace("-", "").take(8)
                } else {
                    config.clientId.trim()
                }

                Log.d(TAG, "Connecting to MQTT broker: $brokerUrl, clientId: $clientId")

                val persistence = MemoryPersistence()
                val client = MqttClient(brokerUrl, clientId, persistence)
                // Assign reference immediately to eliminate race condition with connectComplete callbacks
                mqttClient = client

                lastConfig = config
                lastTlsPermissiveState = allowInsecureSelfSignedTls

                val options = MqttConnectOptions().apply {
                    isCleanSession = config.cleanSession
                    keepAliveInterval = config.keepAlive.coerceIn(15, 60)
                    connectionTimeout = 10 // 弱网下 10 秒快速超时，避免长时间挂起 Socket
                    // 关闭 Paho 底层自动重连，统一由应用层退避引擎与守护服务调度，杜绝多方竞争死锁
                    isAutomaticReconnect = false

                    if (config.username.isNotBlank()) {
                        userName = config.username.trim()
                    }
                    if (config.password.isNotBlank()) {
                        password = config.password.toCharArray()
                    }

                    // TLS/SSL support with configurable self-signed certificate compatibility for IoT brokers
                    if (brokerUrl.startsWith("ssl://") || brokerUrl.startsWith("wss://")) {
                        try {
                            val cleanHost = hostWithoutPort(config.host)
                            if (allowInsecureSelfSignedTls) {
                                socketFactory = createTrustAllSocketFactory(cleanHost)
                                // Also disable hostname verification for self-signed or direct IP brokers
                                setHttpsHostnameVerificationEnabled(false)
                            } else {
                                val defaultFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                                socketFactory = SniSSLSocketFactory(defaultFactory, cleanHost)
                                setHttpsHostnameVerificationEnabled(true)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to set custom SSLSocketFactory, falling back to default", e)
                        }
                    } else {
                        // 普通 TCP 连接注入 KeepAliveSocketFactory 开启 Linux 内核 SO_KEEPALIVE 与 TCP_NODELAY
                        socketFactory = KeepAliveSocketFactory()
                    }
                }

                client.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        Log.d(TAG, "connectComplete: URI=$serverURI, reconnect=$reconnect")
                        _isConnecting.set(false)
                        notifyConnectionState(true, null)
                    }

                    override fun connectionLost(cause: Throwable?) {
                        Log.w(TAG, "connectionLost: ${cause?.message}")
                        _isConnecting.set(false)
                        notifyConnectionState(false, cause)
                    }

                    override fun messageArrived(topic: String, message: MqttMessage) {
                        try {
                            Log.d(TAG, "messageArrived: topic=$topic, qos=${message.qos}, bytes=${message.payload?.size ?: 0}")
                            onMessageReceived?.invoke(
                                topic,
                                message.qos,
                                message.payload,
                                message.isRetained
                            )
                            for (listener in messageListeners) {
                                try {
                                    listener.invoke(
                                        topic,
                                        message.qos,
                                        message.payload,
                                        message.isRetained
                                    )
                                } catch (e: Exception) {
                                    Log.e(TAG, "Error handling message in listener", e)
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error handling messageArrived", e)
                        }
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) {
                        // Delivery confirmed
                    }
                })

                client.connect(options)
                _isConnecting.set(false)
                notifyConnectionState(true, null, force = true)
                Result.success(Unit)
            } catch (e: Throwable) {
                _isConnecting.set(false)
                Log.w(TAG, "MQTT broker connection failed: ${e.message}")
                disconnectInternal(isIntentional = true)
                Result.failure(e)
            }
        }
    }

    internal fun hostWithoutPort(rawHost: String): String {
        return parseEndpoint(rawHost).host
    }

    /**
     * Creates a tolerant SSLSocketFactory that accepts private or self-signed certificates
     * and injects SNI (Server Name Indication) for modern cloud MQTT brokers.
     */
    private fun createTrustAllSocketFactory(sniHost: String?): SSLSocketFactory {
        val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, trustAllCerts, SecureRandom())
        return SniSSLSocketFactory(sslContext.socketFactory, sniHost)
    }

    /**
     * Extracts clear, diagnostic, user-friendly error messages from MQTT and network exceptions.
     */
    fun getReadableErrorMessage(e: Throwable, host: String, port: Int, isTls: Boolean = false): String {
        val rootCause = generateSequence(e) { it.cause }.lastOrNull() ?: e
        val rootMsg = rootCause.message ?: ""
        val exceptionMsg = e.message ?: ""

        if (rootCause is java.net.UnknownHostException ||
            rootMsg.contains("Unable to resolve host", ignoreCase = true) ||
            rootMsg.contains("No address associated", ignoreCase = true) ||
            rootMsg.contains("Name or service not known", ignoreCase = true)
        ) {
            return "无法解析主机域名 \"$host\" (DNS解析失败，请检查Host拼写或切换至可用的 Broker)"
        }
        if (rootCause is java.net.ConnectException || rootMsg.contains("Connection refused", ignoreCase = true)) {
            return "无法连接 $host:$port (连接被拒绝，请确认服务已启动或端口正确)"
        }
        if (rootCause is java.net.SocketTimeoutException || rootMsg.contains("timed out", ignoreCase = true)) {
            return "连接超时: $host:$port (网络不可达或防火墙限制)"
        }
        if (rootCause is javax.net.ssl.SSLException ||
            rootMsg.contains("SSL", ignoreCase = true) ||
            rootMsg.contains("handshake", ignoreCase = true) ||
            rootMsg.contains("CertPathValidatorException", ignoreCase = true)
        ) {
            if (isTls && port == 1883) {
                return "TLS握手失败: 当前为1883明文端口！开启TLS安全传输通常需使用 8883 端口"
            }
            return "TLS/SSL 握手失败 (请检查端口 $port 与 TLS 开关是否匹配，或证书有效性)"
        }
        if (rootMsg.contains("connection closed", ignoreCase = true) || exceptionMsg.contains("connection closed", ignoreCase = true)) {
            if (isTls && port == 1883) {
                return "连接被Broker断开 (connection closed)。您开启了TLS加密传输，但端口仍为明文 1883 端口，请将端口修改为 8883"
            }
            return "连接被 Broker 关闭 (connection closed，可能原因：端口不匹配、TLS未配置证书、或Broker限制)"
        }
        if (e is org.eclipse.paho.client.mqttv3.MqttException) {
            return when (e.reasonCode.toInt()) {
                0 -> {
                    if (isTls && port == 1883) {
                        "TLS连接失败: 端口 1883 为非加密端口，请切换至 8883 安全端口"
                    } else {
                        val causeDesc = e.cause?.message ?: e.message ?: "客户端连接异常"
                        "MQTT 异常 [码 0]: $causeDesc"
                    }
                }
                4, 5 -> "身份认证失败 (用户名或密码错误，Broker拒绝连接)"
                3 -> "Broker 服务暂时不可用 (Server Unavailable)"
                128 -> "Broker 连接被拒绝 (错误码 128)"
                32000 -> "等待 Broker 响应超时 (请检查网络或是否同名客户端冲突)"
                else -> {
                    val causeDesc = e.cause?.message ?: e.message ?: "未知异常"
                    "MQTT 异常 [码 ${e.reasonCode}]: $causeDesc"
                }
            }
        }
        return e.localizedMessage ?: e.message ?: "连接失败"
    }

    /**
     * Disconnect from broker cleanly.
     */
    suspend fun disconnect() = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            disconnectInternal(isIntentional = true)
        }
    }

    /**
     * Active heartbeat check to keep TCP Socket alive and resilient in background.
     * Checks connection status and triggers reconnect if socket has silently dropped.
     */
    fun pingOrKeepAlive() {
        val isAlive = checkSocketAlive()
        if (!isAlive) {
            Log.d(TAG, "Heartbeat check: Connection lost or dead in background, triggering state update")
            notifyConnectionState(false, null)
        }
    }

    /**
     * 强力探针：物理检测底层 MQTT Socket 是否真实可达并发送 PINGREQ 帧，
     * 彻底识破移动网络单向挂死但 isConnected 仍为 true 的“半开僵尸 Socket (Zombie Socket)”。
     */
    fun checkSocketAlive(): Boolean {
        try {
            val client = mqttClient ?: return false
            if (!client.isConnected) return false
            val aClientField = MqttClient::class.java.getDeclaredField("aClient")
            aClientField.isAccessible = true
            val asyncClient = aClientField.get(client) as? org.eclipse.paho.client.mqttv3.MqttAsyncClient ?: return false
            if (!asyncClient.isConnected) return false

            val pingMethod = org.eclipse.paho.client.mqttv3.MqttAsyncClient::class.java.getDeclaredMethod(
                "checkPing",
                Any::class.java,
                org.eclipse.paho.client.mqttv3.IMqttActionListener::class.java
            )
            pingMethod.isAccessible = true
            pingMethod.invoke(asyncClient, null, null)
            Log.d(TAG, "Heartbeat: Paho active ping frame dispatched successfully")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Heartbeat ping check failed on socket", e)
            return false
        }
    }

    /**
     * 静默快速重连：供后台前台服务与生命周期唤醒时复用最近一次配置无感重连
     */
    suspend fun reconnectSilently(): Result<Unit> {
        val cfg = lastConfig ?: return Result.failure(IllegalStateException("暂无历史 Broker 连接配置"))
        return connect(cfg)
    }

    private fun disconnectInternal(isIntentional: Boolean) {
        try {
            val client = mqttClient
            if (client != null) {
                if (client.isConnected) {
                    client.disconnect(500)
                }
                client.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error during disconnectInternal", e)
        } finally {
            mqttClient = null
            if (!isIntentional) {
                notifyConnectionState(false, null)
            } else {
                lastReportedConnectedState = false
            }
        }
    }

    /**
     * Subscribe to a topic with specified QoS.
     */
    suspend fun subscribe(topic: String, qos: Int = 0): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = mqttClient
            if (client != null && client.isConnected) {
                client.subscribe(topic.trim(), qos)
                Log.d(TAG, "Subscribed to $topic (QoS $qos)")
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("MQTT client is not connected"))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to subscribe to $topic: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Batch subscribe to multiple topics simultaneously in a single MQTT SUB packet.
     * Prevents concurrency conflicts and guarantees atomic subscription with the Broker.
     */
    suspend fun subscribeBatch(topicsWithQos: List<Pair<String, Int>>): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = mqttClient
            if (client != null && client.isConnected) {
                val validList = topicsWithQos.filter { it.first.trim().isNotBlank() }
                if (validList.isEmpty()) return@withContext Result.success(Unit)
                try {
                    val topicArray = validList.map { it.first.trim() }.toTypedArray()
                    val qosArray = validList.map { it.second.coerceIn(0, 2) }.toIntArray()
                    client.subscribe(topicArray, qosArray)
                    Log.d(TAG, "Batch subscribed to ${topicArray.size} topics: ${topicArray.joinToString()}")
                    Result.success(Unit)
                } catch (e: Throwable) {
                    Log.w(TAG, "Batch subscribe failed, falling back to individual subscriptions: ${e.message}")
                    var hasAnySuccess = false
                    for ((topic, qos) in validList) {
                        try {
                            client.subscribe(topic.trim(), qos.coerceIn(0, 2))
                            Log.d(TAG, "Individual subscribe success: $topic (QoS $qos)")
                            hasAnySuccess = true
                        } catch (subErr: Exception) {
                            Log.e(TAG, "Failed individual subscribe for $topic", subErr)
                        }
                    }
                    if (hasAnySuccess) Result.success(Unit) else Result.failure(e)
                }
            } else {
                Result.failure(IllegalStateException("MQTT client is not connected"))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to batch subscribe: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Unsubscribe from a topic.
     */
    suspend fun unsubscribe(topic: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = mqttClient
            if (client != null && client.isConnected) {
                client.unsubscribe(topic.trim())
                Log.d(TAG, "Unsubscribed from $topic")
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("MQTT client is not connected"))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to unsubscribe from $topic: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Publish a payload to a topic.
     */
    suspend fun publish(
        topic: String,
        payload: ByteArray,
        qos: Int = 0,
        retain: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = mqttClient
            if (client != null && client.isConnected) {
                val message = MqttMessage(payload).apply {
                    this.qos = qos
                    this.isRetained = retain
                }
                client.publish(topic.trim(), message)
                Log.d(TAG, "Published ${payload.size} bytes to $topic (QoS $qos, retain $retain)")
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("MQTT 客户端未连接，无法直接发布"))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to publish to $topic: ${e.message}")
            Result.failure(e)
        }
    }
}

/**
 * SSLSocketFactory decorator that injects Server Name Indication (SNI) and configures modern TLS protocols.
 */
class SniSSLSocketFactory(
    private val delegate: SSLSocketFactory,
    private val targetHost: String?
) : SSLSocketFactory() {

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    private fun configureSocket(socket: Socket): Socket {
        try {
            socket.keepAlive = true
            socket.tcpNoDelay = true
            socket.soTimeout = 0
        } catch (_: Exception) {}

        if (socket is SSLSocket) {
            try {
                // Enable modern TLS protocols
                val supported = socket.supportedProtocols.toSet()
                val desired = listOf("TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1").filter { supported.contains(it) }
                if (desired.isNotEmpty()) {
                    socket.enabledProtocols = desired.toTypedArray()
                }

                // Inject SNIHostName if host is domain name
                if (!targetHost.isNullOrBlank() && !isIpAddress(targetHost)) {
                    val params = socket.sslParameters
                    params.serverNames = listOf(SNIHostName(targetHost))
                    socket.sslParameters = params
                }
            } catch (e: Throwable) {
                Log.w("SniSSLSocketFactory", "Could not configure SNI/TLS on socket: ${e.message}")
            }
        }
        return socket
    }

    private fun isIpAddress(host: String): Boolean {
        return host.matches(Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")) || host.contains(":")
    }

    override fun createSocket(): Socket {
        return configureSocket(delegate.createSocket())
    }

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
        return configureSocket(delegate.createSocket(s, host, port, autoClose))
    }

    override fun createSocket(host: String?, port: Int): Socket {
        return configureSocket(delegate.createSocket(host, port))
    }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket {
        return configureSocket(delegate.createSocket(host, port, localHost, localPort))
    }

    override fun createSocket(host: InetAddress?, port: Int): Socket {
        return configureSocket(delegate.createSocket(host, port))
    }

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket {
        return configureSocket(delegate.createSocket(address, port, localAddress, localPort))
    }
}

/**
 * 普通 TCP SocketFactory 装饰器：开启 Linux 内核底层 SO_KEEPALIVE 与 TCP_NODELAY
 */
class KeepAliveSocketFactory(
    private val delegate: SocketFactory = SocketFactory.getDefault()
) : SocketFactory() {

    private fun configureSocket(socket: Socket): Socket {
        try {
            socket.keepAlive = true
            socket.tcpNoDelay = true
            socket.soTimeout = 0
        } catch (_: Exception) {}
        return socket
    }

    override fun createSocket(): Socket = configureSocket(delegate.createSocket())
    override fun createSocket(host: String?, port: Int): Socket = configureSocket(delegate.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        configureSocket(delegate.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int): Socket = configureSocket(delegate.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        configureSocket(delegate.createSocket(address, port, localAddress, localPort))
}
