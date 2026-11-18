package com.example

import android.content.Context
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.BaselineShift
import androidx.test.core.app.ApplicationProvider
import com.example.ai.ContextCompactor
import com.example.data.MemoryPacketStore
import com.example.data.db.MqttDatabaseHelper
import com.example.engine.TslParseEngine
import com.example.model.AiAgentConfig
import com.example.model.AiChatMessage
import com.example.model.MqttLogPacket
import com.example.model.MqttServerConfig
import com.example.model.PublishPreset
import com.example.model.TslField
import com.example.model.TslFieldType
import com.example.model.TslFormat
import com.example.model.TslProtocol
import com.example.mqtt.MqttClientManager
import com.example.ui.components.LatexMathParser
import com.example.util.ArchivedExcelReader
import com.example.util.ConfigBackupHelper
import com.example.util.MqttTopicUtil
import com.example.util.ProtocolDocumentParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BugFixRegressionTest {

    @Before
    fun setUp() {
        MemoryPacketStore.clear()
    }

    @After
    fun tearDown() {
        MemoryPacketStore.clear()
    }

    @Test
    fun `binary and valid utf8 mqtt payload decoding and tsl hex parsing`() {
        val validJsonBytes = """{"temp":25.4,"status":"正常运行"}""".toByteArray(Charsets.UTF_8)
        val (decodedUtf8, isBinaryUtf8) = MqttTopicUtil.decodeMqttPayload(validJsonBytes)
        assertFalse(isBinaryUtf8)
        assertEquals("""{"temp":25.4,"status":"正常运行"}""", decodedUtf8)

        val validControlWhitespace = "line1\tcol2\r\nline2".toByteArray(Charsets.UTF_8)
        val (decodedWhitespace, isBinaryWs) = MqttTopicUtil.decodeMqttPayload(validControlWhitespace)
        assertFalse(isBinaryWs)
        assertEquals("line1\tcol2\r\nline2", decodedWhitespace)

        val invalidUtf8Bytes = byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0xAA.toByte(), 0x55.toByte())
        val (decodedInvalid, isBinaryInvalid) = MqttTopicUtil.decodeMqttPayload(invalidUtf8Bytes)
        assertTrue(isBinaryInvalid)
        assertEquals("FF 80 AA 55", decodedInvalid)
        assertFalse(decodedInvalid.contains('\uFFFD'))

        val binaryControlBytes = byteArrayOf(0x00, 0x03, 0x41, 0x7F)
        val (decodedCtrl, isBinaryCtrl) = MqttTopicUtil.decodeMqttPayload(binaryControlBytes)
        assertTrue(isBinaryCtrl)
        assertEquals("00 03 41 7F", decodedCtrl)

        val protocol = TslProtocol(
            id = "proto-hex-1",
            name = "Binary Sensor",
            format = TslFormat.HEX,
            matchTopic = "sensor/+/bin",
            packetFilter = "len:4",
            fields = listOf(
                TslField(
                    identifier = "temp",
                    name = "温度",
                    offset = 1,
                    length = 2,
                    type = TslFieldType.UINT16_BE,
                    scale = 0.1,
                    precision = 1,
                    unit = "℃"
                )
            )
        )
        val hexPayload = MqttTopicUtil.decodeMqttPayload(byteArrayOf(0xAA.toByte(), 0x01, 0x09, 0x55)).first
        assertEquals("AA 01 09 55", hexPayload)
        val parsed = TslParseEngine.parseWithProtocol(hexPayload, "HEX", protocol)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.values.size)
        assertEquals(26.5, parsed.values.first().rawValue, 0.001)
    }

    @Test
    fun `memory packet store removePacketsByIds preserves newly arriving packets`() {
        val archived = (1..3).map { idx ->
            MqttLogPacket(
                id = "archived-$idx",
                topic = "test/topic",
                qos = 0,
                packetSeq = "#000$idx",
                timestamp = "10:00:0$idx.000",
                payload = "old-$idx",
                devInfo = "DEV",
                sizeText = "5B",
                category = "test",
                dotColorHex = 0xFF10B981
            )
        }
        val arriving = (4..5).map { idx ->
            MqttLogPacket(
                id = "fresh-$idx",
                topic = "test/topic",
                qos = 0,
                packetSeq = "#000$idx",
                timestamp = "10:00:0$idx.000",
                payload = "new-$idx",
                devInfo = "DEV",
                sizeText = "5B",
                category = "test",
                dotColorHex = 0xFF10B981
            )
        }

        MemoryPacketStore.addPackets(archived, maxCapacity = 1000)
        MemoryPacketStore.addPackets(arriving, maxCapacity = 1000)
        MemoryPacketStore.removePacketsByIds(archived.map { it.id }.toSet())

        val remaining = MemoryPacketStore.getAll()
        assertEquals(listOf("fresh-4", "fresh-5"), remaining.map { it.id })
    }

    @Test
    fun `context compactor keeps assistant tool_calls paired with tool responses and single leading system`() {
        val toolCallJson = """[{"id":"call_1","type":"function","function":{"name":"query","arguments":"{}"}}]"""
        val toolCallJson2 = """[{"id":"call_2","type":"function","function":{"name":"inspect","arguments":"{}"}}]"""

        val history = listOf(
            AiChatMessage(id = "m1", role = "user", content = "第一轮询问设备状态" + "x".repeat(300)),
            AiChatMessage(id = "m2", role = "assistant", content = "", toolCallsJson = toolCallJson),
            AiChatMessage(id = "m3", role = "tool", content = "结果1:" + "a".repeat(300), toolCallId = "call_1"),
            AiChatMessage(id = "m4", role = "assistant", content = "第一轮完成" + "y".repeat(200)),
            AiChatMessage(id = "m5", role = "user", content = "第二轮分析报错原因" + "z".repeat(300)),
            AiChatMessage(id = "m6", role = "assistant", content = "", toolCallsJson = toolCallJson2),
            AiChatMessage(id = "m7", role = "tool", content = "工具返回A" + "b".repeat(300), toolCallId = "call_2"),
            AiChatMessage(id = "m8", role = "tool", content = "工具返回B" + "c".repeat(300), toolCallId = "call_2"),
            AiChatMessage(id = "m9", role = "assistant", content = "最终结论已完成")
        )
        val config = AiAgentConfig(contextWindow = 4096, compactionThreshold = 0.1)

        val compacted = ContextCompactor.buildCompactedMessagesJson("Top system prompt", history, config)
        assertTrue(compacted.length() >= 2)

        // Exactly one leading system message
        assertEquals("system", compacted.getJSONObject(0).getString("role"))
        for (i in 1 until compacted.length()) {
            val role = compacted.getJSONObject(i).getString("role")
            assertFalse("Unexpected secondary system message at index $i", role == "system")
        }

        // Recent messages must never start with role == "tool"
        assertFalse(
            "Recent messages started with orphan tool message",
            compacted.getJSONObject(1).getString("role") == "tool"
        )

        // Every tool message in compacted output must have a preceding assistant with tool_calls
        var hasActiveToolCalls = false
        for (i in 1 until compacted.length()) {
            val obj = compacted.getJSONObject(i)
            when (obj.getString("role")) {
                "assistant" -> hasActiveToolCalls = obj.optJSONArray("tool_calls")?.length()?.let { it > 0 } == true
                "tool" -> assertTrue("Orphan tool message at index $i", hasActiveToolCalls)
                else -> hasActiveToolCalls = false
            }
        }

        // Test compactActiveMessages with ReAct array where keep=3 would cut inside tool messages
        val activeArray = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", "ReAct system"))
            put(JSONObject().put("role", "user").put("content", "Analyze " + "d".repeat(500)))
            put(JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray(toolCallJson)))
            put(JSONObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "Obs1 " + "e".repeat(500)))
            put(JSONObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "Obs2 " + "f".repeat(500)))
            put(JSONObject().put("role", "assistant").put("content", "Next step"))
        }
        val compactedActive = ContextCompactor.compactActiveMessages(activeArray, config)
        assertEquals("system", compactedActive.getJSONObject(0).getString("role"))
        for (i in 1 until compactedActive.length()) {
            assertFalse(compactedActive.getJSONObject(i).getString("role") == "system")
        }
        assertFalse(compactedActive.getJSONObject(1).getString("role") == "tool")
    }

    @Test
    fun `mqtt client manager normalizes broker urls and extracts host without port`() {
        assertEquals(
            "ws://broker.emqx.io:8083/mqtt",
            MqttClientManager.normalizeBrokerUrl("ws://broker.emqx.io:8083/mqtt", 1883, isTls = false)
        )
        assertEquals(
            "wss://host:8884/mqtt",
            MqttClientManager.normalizeBrokerUrl("wss://host/mqtt", 8884, isTls = true)
        )
        assertEquals(
            "tcp://[::1]:1883",
            MqttClientManager.normalizeBrokerUrl("[::1]", 1883, isTls = false)
        )
        assertEquals(
            "tcp://[fe80::1]:1883",
            MqttClientManager.normalizeBrokerUrl("tcp://[fe80::1]:1883", 8883, isTls = true)
        )
        assertEquals(
            "tcp://broker.emqx.io:1883",
            MqttClientManager.normalizeBrokerUrl("broker.emqx.io", 1883, isTls = false)
        )
        assertEquals(
            "ssl://broker.emqx.io:8883",
            MqttClientManager.normalizeBrokerUrl("broker.emqx.io", 8883, isTls = true)
        )

        assertEquals("broker.emqx.io", MqttClientManager.hostWithoutPort("ws://broker.emqx.io:8083/mqtt"))
        assertEquals("host", MqttClientManager.hostWithoutPort("wss://host/mqtt"))
        assertEquals("[::1]", MqttClientManager.hostWithoutPort("[::1]"))
        assertEquals("[fe80::1]", MqttClientManager.hostWithoutPort("tcp://[fe80::1]:1883"))
        assertEquals("broker.emqx.io", MqttClientManager.hostWithoutPort("broker.emqx.io"))
    }

    @Test
    fun `latex math parser ignores double sys topics on same line and parses inline math`() {
        val sysLine = "连接监控 \$SYS/brokers/emqx@127.0.0.1/clients/c1 和 \$SYS/brokers/emqx@127.0.0.1/stats/rx 正常"
        val sysBuilder = AnnotatedString.Builder()
        LatexMathParser.appendTextWithMath(sysLine, sysBuilder)
        val sysRendered = sysBuilder.toAnnotatedString()
        assertEquals(sysLine, sysRendered.text)
        assertTrue(sysRendered.spanStyles.isEmpty())

        val mathLine = "公式 \$a^2 + b^2 = c^2\$ 与变量 \${device_id}"
        val mathBuilder = AnnotatedString.Builder()
        LatexMathParser.appendTextWithMath(mathLine, mathBuilder)
        val mathRendered = mathBuilder.toAnnotatedString()
        assertTrue(mathRendered.text.contains("\${device_id}"))
        assertFalse(mathRendered.text.contains("\$a^2"))
        assertTrue(mathRendered.spanStyles.any { it.item.baselineShift == BaselineShift.Superscript })
        assertTrue(mathRendered.spanStyles.any { it.item.fontStyle == FontStyle.Italic })

        val trailingMathLine = "结尾公式 \$a^2 + b^2 = c^2\$"
        val trailingBuilder = AnnotatedString.Builder()
        LatexMathParser.appendTextWithMath(trailingMathLine, trailingBuilder)
        val trailingRendered = trailingBuilder.toAnnotatedString()
        assertFalse(trailingRendered.text.contains("\$"))
        assertTrue(trailingRendered.spanStyles.any { it.item.baselineShift == BaselineShift.Superscript })
    }

    @Test
    fun `xlsx parsers align sparse columns support inlineStr and ignore formula and rPh`() {
        val tempXlsx = File.createTempFile("regression_sparse_", ".xlsx")
        try {
            val sharedStringsXml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="1" uniqueCount="1">
                  <si><t>东京</t><rPh sb="0" eb="2"><t>とうきょう</t></rPh></si>
                </sst>
            """.trimIndent()

            val sheet1Xml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1">
                      <c r="A1" t="inlineStr"><is><t>序号</t></is></c>
                      <c r="B1" t="inlineStr"><is><t>主题</t></is></c>
                      <c r="C1" t="inlineStr"><is><t>设备ID</t></is></c>
                      <c r="D1" t="inlineStr"><is><t>载荷</t></is></c>
                      <c r="E1" t="inlineStr"><is><t>时间</t></is></c>
                    </row>
                    <row r="2">
                      <c r="A2" t="inlineStr"><is><t>1</t></is></c>
                      <c r="C2" t="s"><v>0</v></c>
                      <c r="D2"><f>SUM(A2,10)</f><v>42</v></c>
                      <c r="E2" t="inlineStr"><is><t>2026-11-18 10:00:00</t><rPh sb="0" eb="1"><t>ph</t></rPh></is></c>
                    </row>
                  </sheetData>
                </worksheet>
            """.trimIndent()

            ZipOutputStream(FileOutputStream(tempXlsx)).use { zos ->
                zos.putNextEntry(ZipEntry("xl/sharedStrings.xml"))
                zos.write(sharedStringsXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
                zos.write(sheet1Xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            val rows = ArchivedExcelReader.readExcelRows(tempXlsx.absolutePath)
            assertEquals(1, rows.size)
            val row = rows.first()
            assertEquals("1", row.seq)
            assertEquals("", row.topic)
            assertEquals("东京", row.deviceId)
            assertEquals("42", row.payload)
            assertEquals("2026-11-18 10:00:00", row.time)

            val summary = ArchivedExcelReader.analyzeExcelSummary(tempXlsx.absolutePath)
            assertNotNull(summary)
            assertEquals(1, summary!!.totalRows)
            assertEquals("2026-11-18 10:00:00", summary.startTime)
            assertTrue(summary.uniqueDevices.contains("东京"))
            assertFalse(summary.uniqueDevices.contains("とうきょう"))

            val markdown = tempXlsx.inputStream().use { ProtocolDocumentParser.parseXlsx(it) }
            assertTrue(markdown.contains("| 1 |  | 东京 | 42 | 2026-11-18 10:00:00 |"))
            assertFalse(markdown.contains("SUM(A2,10)"))
            assertFalse(markdown.contains("とうきょう"))
            assertFalse(markdown.contains("| ph"))
        } finally {
            tempXlsx.delete()
        }
    }

    @Test
    fun `config backup round-trips tslProtocols and PublishPreset isHex with valid wildcard`() {
        assertTrue(MqttTopicUtil.validateSubscriptionTopic("#").isValid)
        assertFalse(MqttTopicUtil.validateSubscriptionTopic("+/+#").isValid)

        val hexPreset = PublishPreset(
            id = "preset-hex",
            name = "Hex Cmd",
            topic = "cmd/dev/1",
            qos = 1,
            retain = true,
            payload = "AA 55 01 02",
            isHex = true
        )
        val textPreset = PublishPreset(
            id = "preset-txt",
            name = "Text Cmd",
            topic = "cmd/dev/2",
            qos = 0,
            retain = false,
            payload = "{\"ok\":true}",
            isHex = false
        )
        val tsl = TslProtocol(
            id = "tsl-1",
            name = "Vital Protocol",
            format = TslFormat.HEX,
            matchTopic = "gateway/+/data",
            packetFilter = "4==0x21",
            fields = listOf(
                TslField(identifier = "hr", name = "心率", offset = 5, length = 1, type = TslFieldType.UINT8, unit = "bpm")
            )
        )

        val backupJson = ConfigBackupHelper.buildBackupJsonObject(
            profiles = emptyList(),
            activeId = "",
            presets = listOf(hexPreset, textPreset),
            subs = emptyList(),
            serverConfig = MqttServerConfig(),
            includeFilters = emptyList(),
            excludeFilters = emptyList(),
            tslProtocols = listOf(tsl)
        ).toString()

        val parsed = ConfigBackupHelper.parseBackupJson(backupJson)
        assertTrue(parsed.hasTslProtocols)
        assertTrue(parsed.hasPublishPresets)
        assertTrue(parsed.hasBrokerProfiles)
        assertEquals(1, parsed.tslProtocols.size)
        assertEquals("4==0x21", parsed.tslProtocols.first().packetFilter)
        assertEquals("Vital Protocol", parsed.tslProtocols.first().name)
        assertEquals(2, parsed.publishPresets.size)
        assertTrue(parsed.publishPresets.first { it.id == "preset-hex" }.isHex)
        assertFalse(parsed.publishPresets.first { it.id == "preset-txt" }.isHex)

        val protoImport = ConfigBackupHelper.parseProtocolsAndTslFromJsonOrToken(
            """[{"name":"NoTopicRule","description":"generic doc"}]"""
        )
        assertEquals(1, protoImport.protocols.size)
        assertEquals("#", protoImport.protocols.first().topicFilter)
        assertTrue(MqttTopicUtil.validateSubscriptionTopic(protoImport.protocols.first().topicFilter).isValid)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BugFixDatabaseRobolectricTest {

    private lateinit var context: Context
    private lateinit var dbHelper: MqttDatabaseHelper

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(MqttDatabaseHelper.DATABASE_NAME)
        dbHelper = MqttDatabaseHelper(context)
    }

    @After
    fun tearDown() {
        dbHelper.close()
        context.deleteDatabase(MqttDatabaseHelper.DATABASE_NAME)
    }

    @Test
    fun `fresh v5 database persists tsl packetFilter and publish preset isHex`() {
        val protoCustom = TslProtocol(
            id = "p-custom",
            name = "Custom Filter Proto",
            format = TslFormat.HEX,
            matchTopic = "gw/+/up",
            packetFilter = "4==0x21",
            fields = listOf(TslField(identifier = "v", name = "电压", offset = 0, length = 2, type = TslFieldType.UINT16_BE))
        )
        val protoEmpty = TslProtocol(
            id = "p-empty",
            name = "Empty Filter Proto",
            format = TslFormat.JSON,
            matchTopic = "gw/+/json",
            packetFilter = "",
            fields = listOf(TslField(identifier = "t", name = "温度", type = TslFieldType.JSON_NUMBER, jsonPath = "temp"))
        )

        dbHelper.saveTslProtocol(protoCustom)
        dbHelper.saveTslProtocol(protoEmpty)
        val loadedProtos = dbHelper.loadAllTslProtocols().associateBy { it.id }
        assertEquals("4==0x21", loadedProtos["p-custom"]?.packetFilter)
        assertEquals("", loadedProtos["p-empty"]?.packetFilter)

        val presets = listOf(
            PublishPreset(id = "h1", name = "Hex", topic = "a/b", qos = 1, retain = true, payload = "AA BB", isHex = true),
            PublishPreset(id = "t1", name = "Text", topic = "a/c", qos = 0, retain = false, payload = "hello", isHex = false)
        )
        dbHelper.savePublishPresets(presets)
        val loadedPresets = dbHelper.loadPublishPresets().associateBy { it.id }
        assertTrue(loadedPresets["h1"]?.isHex == true)
        assertFalse(loadedPresets["t1"]?.isHex == true)
    }

    @Test
    fun `loadAiMessages writes 120 rows and returns newest 100 in ascending order`() {
        for (i in 0 until 120) {
            dbHelper.saveAiMessage(
                AiChatMessage(
                    id = "msg-$i",
                    sessionId = "default",
                    role = if (i % 2 == 0) "user" else "assistant",
                    content = "content-$i",
                    timestamp = 10_000L + i
                )
            )
        }

        val loaded = dbHelper.loadAiMessages(sessionId = "default", limit = 100)
        assertEquals(100, loaded.size)
        assertEquals("msg-20", loaded.first().id)
        assertEquals("content-20", loaded.first().content)
        assertEquals(10_020L, loaded.first().timestamp)
        assertEquals("msg-119", loaded.last().id)
        assertEquals("content-119", loaded.last().content)
        assertEquals(10_119L, loaded.last().timestamp)

        for (i in 1 until loaded.size) {
            assertTrue(loaded[i].timestamp >= loaded[i - 1].timestamp)
        }
    }
}
