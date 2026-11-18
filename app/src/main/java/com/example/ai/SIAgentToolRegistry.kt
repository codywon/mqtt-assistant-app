package com.example.ai

import android.content.Context
import com.example.data.MqttStorageRepository
import com.example.model.MqttLogPacket
import com.example.model.ProtocolKnowledge
import com.example.util.ArchivedExcelReader
import com.example.util.WebSearchHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * SI 智能数据分析 Agent 工具注册中心与执行引擎：
 * 遵循 OpenAI Tool Calling (Function Calling) 规范，为大模型提供操作底层 SQLite、内存实时流与历史 Excel 文件的工具箱。
 */
class SIAgentToolRegistry(
    val storage: MqttStorageRepository,
    val context: Context? = null,
    val livePacketsProvider: (() -> List<MqttLogPacket>)? = null,
    val tslParseResultsProvider: (() -> Map<String, com.example.model.TslParseResult>)? = null,
    val tslProtocolsProvider: (() -> List<com.example.model.TslProtocol>)? = null,
    val onMessagePublished: ((topic: String, qos: Int, retain: Boolean, payload: String) -> Unit)? = null,
    val onDeployRadarTrap: ((com.example.model.DynamicRadarTrap) -> Unit)? = null,
    val onClearRadarTrap: (() -> Unit)? = null,
    val activeRadarTrapProvider: (() -> com.example.model.DynamicRadarTrap?)? = null,
    val onTslProtocolSaved: ((com.example.model.TslProtocol) -> Unit)? = null,
    val onSetTslKeyIndicator: ((protocolQuery: String, fieldQuery: String) -> String)? = null,
    val onProtocolKnowledgeSaved: ((ProtocolKnowledge) -> Unit)? = null
) {

    companion object {
        /**
         * 获取提供给大模型的工具描述定义清单 (JSON Schema)
         */
        fun getToolDefinitionsJson(): JSONArray {
            val tools = JSONArray()

            // 工具 1: get_live_packets (直接多维分析内存热报文)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "get_live_packets")
                            put(
                                "description",
                                "【内存实时热报文多维分析】从应用内存高速缓冲流中检索当前最新到达的 MQTT 报文（零 I/O 极速直读）。支持两种模式：1. mode='summary'（极速提取宏观统计：总条数、活跃主题分布 Top 10、各网关吞吐量、识别的设备 ID 清单、最新时间戳，仅消耗 ~80 tokens）；2. mode='sample'（按主题或内容关键词过滤精准抽样具体明细报文，单次上限 50 条）。分析当前在线网关通信质量、生成现场验收报告、排查实时告警时必须调用此工具。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "mode",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "分析模式: 'summary' (汇总全网各主题吞吐分布与在线设备画像，极其省 token) 或 'sample' (抽样读取具体报文明细，默认)")
                                                }
                                            )
                                            put(
                                                "topicFilter",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "可选的主题过滤关键词或路径，例如 'gateway/gw_01' 或 'sensor'")
                                                }
                                            )
                                            put(
                                                "keyword",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "可选的报文内容/Hex过滤关键词")
                                                }
                                            )
                                            put(
                                                "limit",
                                                JSONObject().apply {
                                                    put("type", "integer")
                                                    put("description", "采样数量 (仅在 mode='sample' 时生效)，默认 20 条，最大 50 条")
                                                }
                                            )
                                        }
                                    )
                                }
                            )
                        }
                    )
                }
            )

            // 工具 3: get_protocol_clarification
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "get_protocol_clarification")
                            put(
                                "description",
                                "按需查询硬件私有协议的详细解码规范与字节偏移定义。当遇到 Hex 16进制报文需要解析内部指标（如血压计、心率仪）时调用此工具按需加载规则。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "query",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "协议名称、ID或匹配的主题关键词，例如: '断路器' 或 'sensor/+/data'")
                                                }
                                            )
                                        }
                                    )
                                }
                            )
                        }
                    )
                }
            )

            // 工具 3: list_archived_excels
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "list_archived_excels")
                            put(
                                "description",
                                "获取本地已自动分卷转储到 Download 目录的所有历史 MQTT 数据 Excel (.xlsx) 文件列表。当数据库满额（如1万条）自动转储后，可通过此工具发现历史归档。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put("properties", JSONObject())
                                }
                            )
                        }
                    )
                }
            )

            // 工具 4: get_excel_summary (极速宏观统计画像，防爆上下文)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "get_excel_summary")
                            put(
                                "description",
                                "【防爆核心工具】极速流式分析指定的已归档 Excel (.xlsx) 文件的宏观画像（总报文行数、起止时间戳、Top 10 热门主题分布、涉及设备概况）。分析一个 10,000 行的 Excel 仅需几十毫秒且仅耗费 ~150 tokens。在分析任何历史 Excel 时，必须最先调用此工具获取概况，严禁盲目读取大量原始明细！"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "fileName",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "Excel 文件名，例如: mqtt_packets_20260923_180000.xlsx")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply { put("fileName") })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 5: query_excel_data (受控按需采样读取，单次上限 30 条)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "query_excel_data")
                            put(
                                "description",
                                "流式读取指定 Excel (.xlsx) 文件内的具体报文行数据。为保护上下文防止模型崩溃，单次上限严格限制为 30 条。必须结合 keyword 关键字过滤或 offset 分页进行按需精准采样，严禁无差别全量拉取！"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "fileName",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "Excel 文件名，例如: mqtt_packets_20260923_180000.xlsx")
                                                }
                                            )
                                            put(
                                                "keyword",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "过滤关键词，如特定主题前缀、设备ID或 Hex 特征码，建议明确指定")
                                                }
                                            )
                                            put(
                                                "limit",
                                                JSONObject().apply {
                                                    put("type", "integer")
                                                    put("description", "单次最多读取行数，默认 20，最大允许 30")
                                                }
                                            )
                                            put(
                                                "offset",
                                                JSONObject().apply {
                                                    put("type", "integer")
                                                    put("description", "跳过的匹配行数（用于分页检索），默认为 0")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply { put("fileName") })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 6: save_protocol_knowledge (对话即沉淀协议规则)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "save_protocol_knowledge")
                            put(
                                "description",
                                "【协议沉淀】当用户在对话中说明、定义或解释某种硬件私有协议格式、报文规范（如血压计Hex格式、心跳包规范）时，调用此工具将协议规则即时持久化到应用知识库中，以便后续所有会话均可自动应用。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "name",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "协议简短名称，例如: '智能断路器协议' 或 '温湿度传感器'")
                                                }
                                            )
                                            put(
                                                "topicFilter",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "关联的 MQTT 主题或通配符过滤条件，如 'sensor/+/data' 或 'power/#'，可为空")
                                                }
                                            )
                                            put(
                                                "description",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "详细的协议字段解码规则、字节偏移、计算公式等说明")
                                                }
                                            )
                                            put(
                                                "sampleHex",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "示例 Hex 串或报文样例，可为空")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply {
                                        put("name")
                                        put("description")
                                    })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 6.5: save_tsl_protocol (AI 自动化创建原生 TSL 物模型协议)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "save_tsl_protocol")
                            put(
                                "description",
                                "【TSL 物模型一键自动创建与生效】当用户上传协议文档、提供硬件协议规约，或要求为某种硬件设备创建/注册 TSL 物模型解析协议时调用此工具。模型将直接持久化到应用底层，并立即驱动高速微秒级解析引擎生效，无需用户手动复制粘贴。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "name",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "物模型协议名称，如 '爱奥乐血压计V3.0' 或 '智能微型断路器'")
                                                }
                                            )
                                            put(
                                                "format",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "报文格式，可选 'HEX' (十六进制字节流) 或 'JSON' (结构化文本)")
                                                }
                                            )
                                            put(
                                                "matchTopic",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "匹配的 MQTT Topic 模式，支持 + 和 # 通配符，如 'medical/+/bp/#' 或 'college/breaker/#'")
                                                }
                                            )
                                            put(
                                                "fields",
                                                JSONObject().apply {
                                                    put("type", "array")
                                                    put("description", "解析字段列表数组。每个元素对象包含: identifier(英文标识符), name(名称), offset(HEX字节偏移从0起), length(字节长度), type(类型如uint8, uint16_be, uint16_le, json_number, json_string), scale(缩放系数如0.1), precision(小数位精度), unit(物理单位如V, A, mmHg, bpm), jsonPath(JSON模式路径如breakers[0].voltage), warnMin(告警下限), warnMax(告警上限), alarmBitmask(状态掩码)")
                                                    put("items", JSONObject().apply {
                                                        put("type", "object")
                                                    })
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply {
                                        put("name")
                                        put("format")
                                        put("matchTopic")
                                        put("fields")
                                    })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 6.6: set_protocol_key_indicator (AI 动态设定报文胶囊核心指标)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "set_protocol_key_indicator")
                            put(
                                "description",
                                "【设定物模型胶囊核心展示指标】当用户要求在消息卡片的小药丸胶囊上展示某个特定核心指标（例如'把断路器胶囊改成显示电量/用电量/电流'、'让雷达胶囊显示人数/目标数'、'手环胶囊显示体温'等）时调用此工具。设置后微型药丸将即时动态切换为指定字段的实时数值。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "protocol",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "目标物模型协议名称、匹配主题或关键字，例如 '智能微型断路器'、'断路器' 或 'college/breaker/#'")
                                                }
                                            )
                                            put(
                                                "field",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "要设为核心展示的指标名称或标识符，例如 '累计电量'、'用电量'、'energy'、'人数'、'心率'、'电流' 等")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply {
                                        put("protocol")
                                        put("field")
                                    })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 7: publish_mqtt_message (自然语言双向发包与 Mock)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "publish_mqtt_message")
                            put(
                                "description",
                                "【MQTT 报文下发与 Mock 发送】直接向 Broker 指定主题发布消息（支持纯文本/JSON，或以空格分隔的 Hex 16进制串如 'AA 55 01 02'）。当用户要求模拟发包、下发控制指令、发送心跳或调试设备时调用此工具。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "topic",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "发布的目标主题，例如: 'college/breaker/control/THFC012CCCBDDC' 或 'gateway/cmd'")
                                                }
                                            )
                                            put(
                                                "payload",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "报文内容，可为 JSON 字符串、纯文本，或 Hex 字符串（如 'AA 55 01 04 00 00'）")
                                                }
                                            )
                                            put(
                                                "format",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "报文编码格式: TEXT（纯文本/JSON，默认）或 HEX（十六进制字节流）")
                                                }
                                            )
                                            put(
                                                "qos",
                                                JSONObject().apply {
                                                    put("type", "integer")
                                                    put("description", "MQTT QoS 服务质量等级，可选 0, 1, 2，默认为 0")
                                                }
                                            )
                                            put(
                                                "retain",
                                                JSONObject().apply {
                                                    put("type", "boolean")
                                                    put("description", "是否保留消息 (Retain)，默认为 false")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply {
                                        put("topic")
                                        put("payload")
                                    })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 8: web_search (实时工业与技术规约联网搜索)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "web_search")
                            put(
                                "description",
                                "【实时工业与技术规约联网搜索】在面对未知私有硬件报文（如电表 DL/T 645、水气表 CJ/T 188、环保 HJ 212、车载车联网 JT/T 808、Modbus、BACnet 等规约）、特定硬件/PLC 报错代码（如西门子、汇川、三菱等）、或需要查阅最新工业技术标准与参考资料时调用此工具。通过双通道搜索引擎实时检索公网权威资料与技术规范。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "query",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "要检索的工业关键词、协议规约名称、帧格式或设备故障代码，例如: 'DL/T 645-2007 报文格式'、'HJ 212 报文校验算法' 或 '汇川变频器 E010 故障代码'")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply { put("query") })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 9: deploy_radar_interceptor (AI 实时雷达动态哨兵布控)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "deploy_radar_interceptor")
                            put(
                                "description",
                                "【AI 实时雷达动态哨兵布控与拦截】根据用户的自然语言意图，调度底层实时通信雷达，对高频 MQTT 报文进行微秒级条件拦截与动态捕获。支持结合已加载的 TSL 物模型字段（如电流、电压、温度、状态字）或原始 JSON 字段，布设数值阈值（>、<、>=、<=、==、!=）、字符串匹配（contains）或状态位掩码（bitmask_and）。当用户提出‘盯住/抓取/只看/拦截满足某些条件的报文’时必须调用此工具。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JSONObject().apply {
                                            put(
                                                "topicPattern",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "目标主题通配符或路径，支持 + 与 #，如 'college/breaker/#'、'factory/+/sensor'")
                                                }
                                            )
                                            put(
                                                "conditionDesc",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "该拦截规则的人类可读中文描述，用于显示在界面顶部雷达条，例如 '断路器 A相电流 > 15A 或温度 > 65℃'")
                                                }
                                            )
                                            put(
                                                "conditions",
                                                JSONObject().apply {
                                                    put("type", "array")
                                                    put("description", "字段级比较条件列表")
                                                    put(
                                                        "items",
                                                        JSONObject().apply {
                                                            put("type", "object")
                                                            put(
                                                                "properties",
                                                                JSONObject().apply {
                                                                    put("field", JSONObject().apply { put("type", "string"); put("description", "字段标识符或物模型中文名，例如 'ia'、'temp'、'status'") })
                                                                    put("operator", JSONObject().apply { put("type", "string"); put("description", "操作符: '>', '<', '>=', '<=', '==', '!=', 'contains', 'bitmask_and'") })
                                                                    put("targetValue", JSONObject().apply { put("type", "string"); put("description", "目标比较值，如 '15.0'、'online'、'0x0002'") })
                                                                }
                                                            )
                                                            put("required", JSONArray().apply { put("field"); put("operator"); put("targetValue") })
                                                        }
                                                    )
                                                }
                                            )
                                            put(
                                                "matchLogic",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "多条件匹配逻辑: 'AND' (所有条件同时满足，默认) 或 'OR' (满足任一条件即可)")
                                                }
                                            )
                                            put(
                                                "action",
                                                JSONObject().apply {
                                                    put("type", "string")
                                                    put("description", "拦截动作: 'FILTER_AND_HIGHLIGHT' (高亮并过滤仅展示) 或 'CAPTURE_ALERT' (抓取并触发告警)")
                                                }
                                            )
                                            put(
                                                "maxCaptureCount",
                                                JSONObject().apply {
                                                    put("type", "integer")
                                                    put("description", "最大捕获条数容量，默认 10")
                                                }
                                            )
                                        }
                                    )
                                    put("required", JSONArray().apply {
                                        put("topicPattern")
                                        put("conditionDesc")
                                    })
                                }
                            )
                        }
                    )
                }
            )

            // 工具 10: clear_radar_interceptor (撤销 AI 雷达哨兵布控)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "clear_radar_interceptor")
                            put(
                                "description",
                                "【撤销 AI 雷达动态哨兵布控】当用户表示‘停止盯防’、‘取消拦截’、‘恢复全量接收’或需要撤销当前雷达布控时调用此工具。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put("properties", JSONObject())
                                }
                            )
                        }
                    )
                }
            )

            // 工具 11: get_active_radar_trap (查询当前雷达哨兵状态)
            tools.put(
                JSONObject().apply {
                    put("type", "function")
                    put(
                        "function",
                        JSONObject().apply {
                            put("name", "get_active_radar_trap")
                            put(
                                "description",
                                "【查询当前雷达哨兵布控状态】查询当前是否有雷达哨兵正在拦截布控、已捕获了多少条报文及布控详情。"
                            )
                            put(
                                "parameters",
                                JSONObject().apply {
                                    put("type", "object")
                                    put("properties", JSONObject())
                                }
                            )
                        }
                    )
                }
            )

            return tools
        }
    }

    /**
     * 执行由大模型发起的具体工具调用，返回纯文本/JSON结果
     */
    fun executeTool(functionName: String, argumentsJson: String): String {
        return try {
            val args = if (argumentsJson.isNotBlank()) JSONObject(argumentsJson) else JSONObject()
            when (functionName) {
                "execute_sqlite_query" -> {
                    // 架构升级兼容：提示大模型数据已全面在内存与 Excel 分级维护
                    val liveCount = livePacketsProvider?.invoke()?.size ?: 0
                    "【存储架构升级提示】实时报文已全面升级为零 I/O 纯内存环形缓冲区 (当前内存活跃 $liveCount 条) 与公共 Download 目录 Excel 自动分卷存储，不再向 SQLite 盲目落盘。请立即调用 get_live_packets(mode=\"summary\") 获取全网主题吞吐画像，或调用 list_archived_excels 分析已转储的历史 Excel 日志！"
                }

                "get_live_packets" -> {
                    val packets = livePacketsProvider?.invoke() ?: emptyList()
                    if (packets.isEmpty()) {
                        return "【内存状态】当前内存实时报文队列为空（暂未收到新报文，或刚启动未建立连接）。"
                    }
                    val mode = args.optString("mode", "sample").lowercase()
                    val topicFilter = args.optString("topicFilter", "").trim()
                    val keyword = args.optString("keyword", "").trim()
                    val limit = args.optInt("limit", 20).coerceIn(1, 50)

                    val filtered = packets.filter { p ->
                        (topicFilter.isBlank() || p.topic.contains(topicFilter, ignoreCase = true)) &&
                        (keyword.isBlank() || p.payload.contains(keyword, ignoreCase = true) || p.devInfo.contains(keyword, ignoreCase = true))
                    }

                    val tslResults = tslParseResultsProvider?.invoke() ?: emptyMap()

                    if (mode == "summary") {
                        val topicGroups = filtered.groupBy { it.topic }
                        val topTopics = topicGroups.mapValues { it.value.size }
                            .toList()
                            .sortedByDescending { it.second }
                            .take(10)
                            .toMap()

                        val sampleDevices = filtered.mapNotNull {
                            val dev = it.devInfo.substringBefore(" ·").trim()
                            if (dev.isNotBlank() && !dev.startsWith("QoS")) dev else null
                        }.distinct().take(15)

                        val firstTime = filtered.firstOrNull()?.timestamp ?: "-"
                        val lastTime = filtered.lastOrNull()?.timestamp ?: "-"

                        // 提取 TSL 物模型解析状态与告警画像
                        val tslMatchedPackets = filtered.mapNotNull { tslResults[it.id] }
                        val warningPackets = tslMatchedPackets.filter { it.hasWarnings }
                        val recentAlarms = warningPackets.takeLast(5).flatMap { r ->
                            r.values.filter { it.isWarning }.mapNotNull { it.warningMessage }
                        }

                        val summaryObj = JSONObject().apply {
                            put("status", "SUCCESS")
                            put("totalInMemory", packets.size)
                            put("matchedCount", filtered.size)
                            put("uniqueTopicsCount", topicGroups.size)
                            put("startTime", firstTime)
                            put("latestTime", lastTime)
                            put("topTopicsThroughput", JSONObject(topTopics))
                            put("sampleDevices", JSONArray(sampleDevices))
                            put("tslProtocolsActive", tslProtocolsProvider?.invoke()?.size ?: 0)
                            put("tslParsedCount", tslMatchedPackets.size)
                            put("alarmPacketsCount", warningPackets.size)
                            if (recentAlarms.isNotEmpty()) {
                                put("recentAlarms", JSONArray(recentAlarms))
                            }
                        }
                        summaryObj.toString()
                    } else {
                        if (filtered.isEmpty()) {
                            return "【内存状态】内存中共有 ${packets.size} 条报文，但未匹配到条件 (主题: '$topicFilter', 关键词: '$keyword') 的报文。"
                        }
                        val sampleList = filtered.takeLast(limit)
                        val array = JSONArray()
                        for (p in sampleList.reversed()) {
                            val itemObj = JSONObject().apply {
                                put("seq", p.packetSeq)
                                put("topic", p.topic)
                                put("time", p.timestamp)
                                put("payload", p.payload)
                                put("devInfo", p.devInfo)
                            }
                            val parseRes = tslResults[p.id]
                            if (parseRes != null) {
                                itemObj.put("tslDecoded", parseRes.toSummaryText())
                                if (parseRes.hasWarnings) {
                                    val warns = parseRes.values.filter { it.isWarning }.mapNotNull { it.warningMessage }
                                    itemObj.put("warnings", JSONArray(warns))
                                }
                            }
                            array.put(itemObj)
                        }
                        val res = JSONObject().apply {
                            put("totalInMemory", packets.size)
                            put("returnedCount", sampleList.size)
                            put("packets", array)
                        }
                        res.toString()
                    }
                }

                "get_protocol_clarification" -> {
                    var query = args.optString("query", "").trim()
                    if (query.isBlank()) query = args.optString("topic", "").trim()
                    if (query.isBlank()) query = args.optString("name", "").trim()
                    val allKb = storage.loadAllProtocolKnowledge()
                    val allTsl = storage.loadAllTslProtocols()
                    if (allKb.isEmpty() && allTsl.isEmpty()) {
                        return "暂未录入任何私有协议或 TSL 物模型规则。用户可在「设置 - TSL 物模型管理」或直接在对话中发送协议规约让我一键创建。"
                    }

                    val array = JSONArray()

                    // 1. 检索 TSL 原生声明式物模型
                    val matchedTsl = if (query.isNotBlank()) {
                        allTsl.filter {
                            it.name.contains(query, ignoreCase = true) ||
                                it.matchTopic.contains(query, ignoreCase = true) ||
                                it.fields.any { f -> f.name.contains(query, ignoreCase = true) || f.identifier.contains(query, ignoreCase = true) }
                        }
                    } else {
                        allTsl
                    }
                    for (p in matchedTsl) {
                        array.put(
                            JSONObject().apply {
                                put("type", "TSL物模型")
                                put("name", p.name)
                                put("format", p.format.name)
                                put("matchTopic", p.matchTopic)
                                put("enabled", p.enabled)
                                put("fields", JSONArray().apply {
                                    for (f in p.fields) put(f.toJson())
                                })
                            }
                        )
                    }

                    // 2. 检索 ProtocolKnowledge 自然语言协议知识库
                    val matchedKb = if (query.isNotBlank()) {
                        allKb.filter {
                            it.name.contains(query, ignoreCase = true) ||
                                it.topicFilter.contains(query, ignoreCase = true) ||
                                it.description.contains(query, ignoreCase = true)
                        }
                    } else {
                        allKb
                    }
                    for (p in matchedKb) {
                        array.put(
                            JSONObject().apply {
                                put("type", "私有协议澄清")
                                put("name", p.name)
                                put("topicFilter", p.topicFilter)
                                put("description", p.description)
                                put("sampleHex", p.sampleHex)
                            }
                        )
                    }

                    if (array.length() == 0) {
                        val available = (allTsl.map { it.name } + allKb.map { it.name }).distinct().joinToString(", ")
                        return "未找到匹配 '$query' 的硬件协议规则。当前系统内已注册的协议有: $available"
                    }
                    array.toString()
                }

                "list_archived_excels" -> {
                    val hasFullAccess = if (context != null) ArchivedExcelReader.hasAllFilesAccess(context) else true
                    val files = ArchivedExcelReader.listArchivedExcels(context)
                    if (files.isEmpty()) {
                        val permissionHint = if (!hasFullAccess) {
                            "【⚠️ Android 分区存储限制排查】\n" +
                            "当前设备尚未开启「所有文件访问权限」，系统会静默隐藏由微信、QQ、电脑传输或第三方下载的公共 Excel 文件。\n" +
                            "【解决指引】：\n" +
                            "1. 【推荐】：前往「系统设置」中开启「所有文件访问权限」，开启后 AI 即可直接原地免拷贝直读 Download 目录；\n" +
                            "2. 【免权限即选即用】：点击右上角「更多(···)」菜单中的「📂 导入外部 Excel 日志」，手动点选该文件即可立即分析；\n" +
                            "3. 若需分析当前在线或实时收到的报文，请直接告诉我查询实时数据。"
                        } else {
                            "【检索结果】已全方位检索公共 Download 目录、微信/QQ下载目录与应用内部目录，暂未发现 .xlsx 归档文件。\n" +
                            "建议引导用户确认文件是否为 .xlsx 格式，或通过右上角「更多(···)」->「📂 导入外部 Excel 日志」手动点选。"
                        }
                        return permissionHint
                    }
                    val array = JSONArray()
                    for (f in files) {
                        val sizeKb = "%.1f KB".format(f.fileSizeBytes / 1024.0)
                        val timeStr = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                            .format(java.util.Date(f.lastModifiedTime))
                        array.put(
                            JSONObject().apply {
                                put("fileName", f.fileName)
                                put("size", sizeKb)
                                put("location", f.locationDesc)
                                put("modifiedAt", timeStr)
                            }
                        )
                    }
                    val obj = JSONObject().apply {
                        put("fileCount", files.size)
                        put("hasFullFilesAccess", hasFullAccess)
                        put("files", array)
                        if (!hasFullAccess) {
                            put("notice", "注意：当前未开启全盘文件权限，若有通过微信/电脑拷贝的外部 Excel 未列出，请使用右上角「导入外部 Excel 日志」导入。")
                        }
                    }
                    obj.toString()
                }

                "get_excel_summary" -> {
                    val fileName = args.optString("fileName", "").trim()
                    if (fileName.isBlank()) return "错误: fileName 不能为空"
                    val summary = ArchivedExcelReader.analyzeExcelSummary(context, fileName)
                    if (summary == null) {
                        "无法分析文件 '$fileName'。若该文件由外部微信或电脑拷贝传入，请在右上角菜单点击「📂 导入外部 Excel 日志」导入后再分析，或确认文件名是否准确。"
                    } else {
                        val obj = JSONObject().apply {
                            put("fileName", summary.fileName)
                            put("totalRows", summary.totalRows)
                            put("startTime", summary.startTime)
                            put("endTime", summary.endTime)
                            put("topTopics", JSONObject(summary.topTopics))
                            put("uniqueDevicesCount", summary.uniqueDevices.size)
                            put("sampleDevices", JSONArray(summary.uniqueDevices.take(10)))
                        }
                        obj.toString()
                    }
                }

                "query_excel_data" -> {
                    val fileName = args.optString("fileName", "").trim()
                    val keyword = args.optString("keyword", "").trim()
                    val limit = args.optInt("limit", 20).coerceIn(1, 30)
                    val offset = args.optInt("offset", 0).coerceAtLeast(0)
                    val rows = ArchivedExcelReader.readExcelRows(context, fileName, keyword, limit, offset)
                    val array = JSONArray()
                    for (r in rows) {
                        array.put(
                            JSONObject().apply {
                                put("seq", r.seq)
                                put("topic", r.topic)
                                put("deviceId", r.deviceId)
                                put("payload", r.payload)
                                put("time", r.time)
                            }
                        )
                    }
                    val resultObj = JSONObject().apply {
                        put("fileName", fileName)
                        put("offset", offset)
                        put("returnedCount", rows.size)
                        put("hasMore", rows.size == limit)
                        put("rows", array)
                    }
                    resultObj.toString()
                }

                "save_protocol_knowledge" -> {
                    val name = args.optString("name", "").trim()
                    val desc = args.optString("description", "").trim()
                    val topic = args.optString("topicFilter", "").trim()
                    val hex = args.optString("sampleHex", "").trim()
                    if (name.isBlank() || desc.isBlank()) {
                        "保存失败: 协议名称(name)和协议解码描述(description)不能为空"
                    } else {
                        val item = ProtocolKnowledge(
                            name = name,
                            topicFilter = topic,
                            description = desc,
                            sampleHex = hex
                        )
                        storage.saveProtocolKnowledge(item)
                        onProtocolKnowledgeSaved?.invoke(item)
                        "协议规则【$name】已成功沉淀并持久化至应用知识库！后续涉及相关主题或设备时将自动应用该解析规则。"
                    }
                }

                "save_tsl_protocol" -> {
                    val name = args.optString("name", "").trim()
                    val formatStr = args.optString("format", "HEX").trim()
                    val matchTopic = args.optString("matchTopic", "").trim()
                    val fieldsArray = args.optJSONArray("fields") ?: JSONArray()

                    if (name.isBlank() || matchTopic.isBlank()) {
                        "创建 TSL 物模型失败: 协议名称(name)和匹配主题(matchTopic)不能为空"
                    } else if (fieldsArray.length() == 0) {
                        "创建 TSL 物模型失败: 字段列表(fields)不能为空"
                    } else {
                        val format = try {
                            com.example.model.TslFormat.valueOf(formatStr.uppercase())
                        } catch (_: Exception) {
                            com.example.model.TslFormat.HEX
                        }
                        val fields = mutableListOf<com.example.model.TslField>()
                        for (i in 0 until fieldsArray.length()) {
                            val fJson = fieldsArray.getJSONObject(i)
                            fields.add(com.example.model.TslField.fromJson(fJson))
                        }
                        val protocol = com.example.model.TslProtocol(
                            name = name,
                            format = format,
                            matchTopic = matchTopic,
                            fields = fields,
                            builtin = false,
                            enabled = true
                        )
                        storage.saveTslProtocol(protocol)
                        onTslProtocolSaved?.invoke(protocol)
                        "【TSL 物模型创建成功并即时生效！】\n协议名称: $name\n报文格式: $format\n匹配主题: $matchTopic\n解析字段总数: ${fields.size} 个\n字段清单: ${fields.joinToString(", ") { "${it.name}(${it.identifier})" }}\n\n底层高速解析引擎已同步加载此协议，现场 MQTT 报文一经到达即可呈现微秒级解析指标及告警判定！"
                    }
                }

                "set_protocol_key_indicator" -> {
                    val protocolQuery = args.optString("protocol", "").trim()
                    val fieldQuery = args.optString("field", "").trim()
                    if (protocolQuery.isBlank() || fieldQuery.isBlank()) {
                        "设定失败: 物模型协议(protocol)和展示字段(field)均不能为空"
                    } else if (onSetTslKeyIndicator != null) {
                        onSetTslKeyIndicator.invoke(protocolQuery, fieldQuery)
                    } else {
                        "系统尚未初始化物模型核心指标动态控制器"
                    }
                }

                "publish_mqtt_message" -> {
                    val topic = args.optString("topic", "").trim()
                    val payloadStr = args.optString("payload", "")
                    val format = args.optString("format", "TEXT").uppercase()
                    val qos = args.optInt("qos", 0).coerceIn(0, 2)
                    val retain = args.optBoolean("retain", false)

                    if (topic.isBlank()) {
                        "发布失败: 目标主题 (topic) 不能为空"
                    } else {
                        try {
                            val payloadBytes = if (format == "HEX") {
                                val cleanHex = payloadStr.replace(" ", "").replace("\n", "").replace("0x", "").replace("0X", "")
                                if (cleanHex.length % 2 != 0) {
                                    return "发布失败: HEX 格式的报文十六进制字符总数必须为偶数，当前长度为 ${cleanHex.length}"
                                }
                                cleanHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                            } else {
                                payloadStr.toByteArray(Charsets.UTF_8)
                            }

                            val result = kotlinx.coroutines.runBlocking {
                                com.example.mqtt.MqttClientManager.publish(topic, payloadBytes, qos, retain)
                            }
                            if (result.isSuccess) {
                                onMessagePublished?.invoke(topic, qos, retain, payloadStr)
                                JSONObject().apply {
                                    put("status", "SUCCESS")
                                    put("message", "报文已成功送达 Broker 并下发")
                                    put("topic", topic)
                                    put("qos", qos)
                                    put("retain", retain)
                                    put("bytesSent", payloadBytes.size)
                                    put("format", format)
                                }.toString()
                            } else {
                                val err = result.exceptionOrNull()?.message ?: "未知错误"
                                "发布失败: $err。请确认 MQTT Broker 当前是否已连接且有发布权限。"
                            }
                        } catch (e: Exception) {
                            "报文编码处理或发布异常: ${e.message}"
                        }
                    }
                }

                "web_search" -> {
                    val query = args.optString("query", "").trim()
                    if (query.isBlank()) {
                        "搜索失败: 检索关键词 (query) 不能为空"
                    } else {
                        val searchResult = kotlinx.coroutines.runBlocking {
                            WebSearchHelper.search(query, maxResults = 4)
                        }
                        if (searchResult.items.isEmpty()) {
                            "【联网搜索结果】未检索到与 '$query' 相关的资料（${searchResult.error ?: "无匹配结果"}）。建议更换更具针对性的工控关键词或规约标准名称重试。"
                        } else {
                            val array = JSONArray()
                            for (item in searchResult.items) {
                                array.put(
                                    JSONObject().apply {
                                        put("title", item.title)
                                        put("snippet", item.snippet)
                                        put("url", item.url)
                                    }
                                )
                            }
                            val resObj = JSONObject().apply {
                                put("query", searchResult.query)
                                put("engine", searchResult.source)
                                put("resultCount", searchResult.items.size)
                                put("results", array)
                            }
                            resObj.toString()
                        }
                    }
                }

                "deploy_radar_interceptor" -> {
                    val topicPattern = args.optString("topicPattern", "#").trim()
                    val desc = args.optString("conditionDesc", "动态拦截规则").trim()
                    val matchLogic = args.optString("matchLogic", "AND").uppercase()
                    val actionStr = args.optString("action", "FILTER_AND_HIGHLIGHT").uppercase()
                    val maxCount = args.optInt("maxCaptureCount", 10).coerceIn(1, 100)

                    val condsArray = args.optJSONArray("conditions") ?: JSONArray()
                    val conds = (0 until condsArray.length()).mapNotNull { i ->
                        val obj = condsArray.optJSONObject(i)
                        if (obj != null) com.example.model.FieldCondition.fromJson(obj) else null
                    }

                    val action = try {
                        com.example.model.RadarTrapAction.valueOf(actionStr)
                    } catch (_: Exception) {
                        com.example.model.RadarTrapAction.FILTER_AND_HIGHLIGHT
                    }

                    val trap = com.example.model.DynamicRadarTrap(
                        topicPattern = topicPattern,
                        conditionDesc = desc,
                        conditions = conds,
                        matchLogic = matchLogic,
                        action = action,
                        maxCaptureCount = maxCount
                    )

                    onDeployRadarTrap?.invoke(trap)
                    JSONObject().apply {
                        put("status", "SUCCESS")
                        put("message", "AI 实时雷达哨兵已成功布控！底层通信流已激活微秒级条件拦截")
                        put("trapId", trap.id)
                        put("topicPattern", topicPattern)
                        put("conditionDesc", desc)
                        put("conditionsCount", conds.size)
                        put("action", action.name)
                        put("maxCaptureCount", maxCount)
                    }.toString()
                }

                "clear_radar_interceptor" -> {
                    onClearRadarTrap?.invoke()
                    JSONObject().apply {
                        put("status", "SUCCESS")
                        put("message", "已成功撤销 AI 雷达哨兵布控，恢复常规全量接收与展示模式")
                    }.toString()
                }

                "get_active_radar_trap" -> {
                    val active = activeRadarTrapProvider?.invoke()
                    if (active == null) {
                        "当前未部署任何 AI 雷达哨兵布控规则。"
                    } else {
                        active.toJson().apply {
                            put("status", "ACTIVE")
                        }.toString()
                    }
                }

                else -> "未知工具: $functionName"
            }
        } catch (e: Exception) {
            "执行工具 [$functionName] 异常: ${e.message}"
        }
    }
}
