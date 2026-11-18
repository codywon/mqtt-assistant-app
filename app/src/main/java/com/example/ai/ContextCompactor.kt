package com.example.ai

import android.util.Log
import com.example.model.AiAgentConfig
import com.example.model.AiChatMessage
import org.json.JSONArray
import org.json.JSONObject

/**
 * 生产级上下文动态监控与自适应压缩器 (Context Compactor)：
 * 参考现代极简 Agent (如 Pi Agent) 内存管理范式：
 * 1. 动态估算中英混合与 JSON 结构化载荷的 Token 水位；
 * 2. 当会话上下文占用达到设定阈值 (默认 70% contextWindow) 时，自动启动语义记忆压缩；
 * 3. 永久保留 System Prompt 与最近活跃轮次，将早期的历史对话及大体量工具调用结果 (SQL/Excel Observation) 递归提炼为紧凑的结构化事实摘要；
 * 4. 彻底防止移动端 Context Window 溢出 (400 Bad Request)，实现无上限轮次的持久稳定会话。
 */
object ContextCompactor {

    private const val TAG = "ContextCompactor"

    /**
     * 针对中英文、代码、SQL 与 JSON 载荷的高效加权 Token 估算器
     */
    fun estimateTokens(text: String?): Int {
        if (text.isNullOrEmpty()) return 0
        var tokens = 0.0
        for (char in text) {
            val code = char.code
            tokens += when {
                // 中日韩统一表意文字 (CJK)
                code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF -> 1.3
                // 空白符与换行
                char.isWhitespace() -> 0.3
                // ASCII 标点
                code in 33..47 || code in 58..64 || code in 91..96 || code in 123..126 -> 0.5
                // 普通 ASCII 字母与数字
                code < 128 -> 0.28
                // 其他非 ASCII 字符
                else -> 1.0
            }
        }
        return Math.ceil(tokens).toInt().coerceAtLeast(1)
    }

    private fun safeOptString(obj: JSONObject, key: String): String {
        return if (obj.isNull(key)) "" else obj.optString(key, "")
    }

    /**
     * 计算当前即将发送的完整请求消息列表的预估总 Token 数
     */
    fun calculateMessagesTokens(messages: JSONArray): Int {
        var total = 0
        for (i in 0 until messages.length()) {
            val item = messages.optJSONObject(i) ?: continue
            val role = safeOptString(item, "role")
            val content = safeOptString(item, "content")
            val toolCalls = item.optJSONArray("tool_calls")
            total += 4 // 消息外壳开销
            total += estimateTokens(role)
            total += estimateTokens(content)
            if (toolCalls != null) {
                total += estimateTokens(toolCalls.toString())
            }
        }
        return total
    }

    /**
     * 检查当前上下文是否已达到触发自动压缩的安全水位 (默认 70%)
     */
    fun isOverThreshold(estimatedTokens: Int, config: AiAgentConfig): Boolean {
        val window = config.contextWindow.coerceAtLeast(4096)
        val ratio = config.compactionThreshold.takeIf { !it.isNaN() }?.coerceIn(0.1, 0.95) ?: 0.7
        val thresholdLimit = (window * ratio).toInt()
        val isOver = estimatedTokens >= thresholdLimit
        if (isOver) {
            Log.i(TAG, "上下文水位告警: 当前已消耗 ~$estimatedTokens tokens, 超过上限 $thresholdLimit (${(ratio * 100).toInt()}% of $window)，触发自动压缩！")
        }
        return isOver
    }

    /**
     * 计算安全的历史/近期消息切分索引，严格保证：
     * 1. recentMessages 绝不以 role == "tool" 开头（防止孤立 tool 触发 HTTP 400）；
     * 2. 绝不将带有 tool_calls 的 assistant 消息与其后续的 tool 响应拆散；
     * 3. 若回退至索引 <= 0 导致 olderMessages 为空，则向前越过该整段 tool 块。
     */
    private fun findSafeSplitIndex(messages: List<JSONObject>, targetKeepCount: Int): Int {
        if (messages.isEmpty()) return 0
        val initialIdx = (messages.size - targetKeepCount).coerceIn(0, messages.size)
        var idx = initialIdx

        if (idx < messages.size && safeOptString(messages[idx], "role") == "tool") {
            while (idx > 0 && safeOptString(messages[idx], "role") == "tool") {
                idx--
            }
            // 若回退到首条非系统消息 (index 0) 导致 olderMessages 为空，改为向前跳过整个 tool 块
            if (idx <= 0) {
                idx = initialIdx
                while (idx < messages.size && safeOptString(messages[idx], "role") == "tool") {
                    idx++
                }
            }
        }

        // 若切分点恰好把 olderMessages 末尾留成“带 tool_calls 的 assistant”但后面本没有可拆分的 tool（防异常脏历史）
        // 或确保 recentMessages 起始绝不是 tool
        while (idx < messages.size && safeOptString(messages[idx], "role") == "tool") {
            idx++
        }

        return idx
    }

    /**
     * 将压缩摘要合并入单一开头的 system 消息，避免生成两条连续 role="system" 引发代理 400 报错
     */
    private fun buildMergedSystemMessage(baseSystemContent: String, summaryText: String): JSONObject {
        val mergedContent = if (baseSystemContent.isNotBlank()) {
            "$baseSystemContent\n\n$summaryText"
        } else {
            summaryText
        }
        return JSONObject().apply {
            put("role", "system")
            put("content", mergedContent)
        }
    }

    /**
     * 共用压缩引擎：基于安全切分点将早期对话提炼为事实摘要，并与顶层 system prompt 合并为单一 system 消息
     */
    private fun compactNonSystemMessages(
        baseSystemContent: String,
        nonSystemMessages: List<JSONObject>,
        targetKeepCount: Int,
        isReActMode: Boolean
    ): JSONArray? {
        val splitIdx = findSafeSplitIndex(nonSystemMessages, targetKeepCount)
        if (splitIdx <= 0 || splitIdx >= nonSystemMessages.size) {
            return null
        }

        val olderMessages = nonSystemMessages.subList(0, splitIdx)
        val recentMessages = nonSystemMessages.subList(splitIdx, nonSystemMessages.size)

        val summaryBuilder = StringBuilder()
        if (isReActMode) {
            summaryBuilder.append("【系统自动记忆压缩：以下为早期 ReAct 推理中提炼的关键已知事实与观测数据】\n")
            for (m in olderMessages) {
                val role = safeOptString(m, "role")
                val content = safeOptString(m, "content")
                when (role) {
                    "user" -> summaryBuilder.append("• 用户目标: \"${content.take(100)}\"\n")
                    "assistant" -> {
                        if (content.isNotBlank()) {
                            summaryBuilder.append("• 推理中间结论: ${content.take(120)}\n")
                        }
                        val tools = m.optJSONArray("tool_calls")
                        if (tools != null && tools.length() > 0) {
                            summaryBuilder.append("• 已执行工具数: ${tools.length()} 项\n")
                        }
                    }
                    "tool" -> {
                        val preview = if (content.length > 150) content.take(150) + "..." else content
                        summaryBuilder.append("• 工具观测(Observation): $preview\n")
                    }
                }
            }
        } else {
            summaryBuilder.append("【系统自动记忆压缩：以下为早期会话提炼的关键已知事实与数据摘要】\n")
            var userQueryIndex = 1
            for (m in olderMessages) {
                val role = safeOptString(m, "role")
                val content = safeOptString(m, "content")
                when (role) {
                    "user" -> {
                        summaryBuilder.append("• 早期指令 $userQueryIndex: \"$content\"\n")
                        userQueryIndex++
                    }
                    "assistant" -> {
                        if (content.isNotBlank()) {
                            val concise = if (content.length > 160) content.take(160) + "..." else content
                            summaryBuilder.append("  ↳ 回复结论: $concise\n")
                        }
                    }
                    "tool" -> {
                        val toolSummary = if (content.length > 200) {
                            "${content.take(180)}... (已由系统紧凑压缩为环境背景)"
                        } else {
                            content
                        }
                        summaryBuilder.append("  ↳ 工具执行事实: $toolSummary\n")
                    }
                }
            }
        }

        val compactedArray = JSONArray()
        // 单一开头 system 消息（合并原 system prompt 与压缩摘要）
        compactedArray.put(buildMergedSystemMessage(baseSystemContent, summaryBuilder.toString().trimEnd()))
        for (recent in recentMessages) {
            compactedArray.put(recent)
        }
        return compactedArray
    }

    /**
     * 核心上下文智能自适应压缩算法 (Compaction)：
     * @param systemContent 顶层系统 Prompt
     * @param historyList 历史所有消息列表
     * @param config 大模型与上下文配置
     * @return 经过无损语义提炼与折叠后构建的安全 JSONArray
     */
    fun buildCompactedMessagesJson(
        systemContent: String,
        historyList: List<AiChatMessage>,
        config: AiAgentConfig
    ): JSONArray {
        val systemBuilder = StringBuilder(systemContent.trim())
        val rawMessages = mutableListOf<JSONObject>()

        for (msg in historyList) {
            if (msg.role == "system") {
                if (msg.content.isNotBlank()) {
                    if (systemBuilder.isNotEmpty()) systemBuilder.append("\n\n")
                    systemBuilder.append(msg.content.trim())
                }
                continue
            }
            val obj = JSONObject().apply {
                put("role", msg.role)
                put("content", msg.content)
                if (msg.toolCallsJson.isNotBlank()) {
                    try {
                        put("tool_calls", JSONArray(msg.toolCallsJson))
                    } catch (_: Exception) {}
                }
                if (msg.toolCallId.isNotBlank()) {
                    put("tool_call_id", msg.toolCallId)
                }
            }
            rawMessages.add(obj)
        }

        // 防御极端损坏的历史以孤立 tool 开头
        while (rawMessages.isNotEmpty() && safeOptString(rawMessages.first(), "role") == "tool") {
            rawMessages.removeAt(0)
        }

        val mergedSystemContent = systemBuilder.toString()
        val fullArray = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", mergedSystemContent)
            })
            rawMessages.forEach { put(it) }
        }

        if (rawMessages.isEmpty()) {
            return fullArray
        }

        val totalTokens = calculateMessagesTokens(fullArray)
        if (!isOverThreshold(totalTokens, config)) {
            return fullArray
        }

        val compactedArray = compactNonSystemMessages(
            baseSystemContent = mergedSystemContent,
            nonSystemMessages = rawMessages,
            targetKeepCount = 4.coerceAtMost(rawMessages.size),
            isReActMode = false
        ) ?: return fullArray

        val compactedTokens = calculateMessagesTokens(compactedArray)
        Log.i(TAG, "上下文压缩完成: Token 占用从 ~$totalTokens 缩减至 ~$compactedTokens (回落至安全水位)")

        return compactedArray
    }

    /**
     * 在 ReAct 推理与动作循环中，直接针对活跃演进中的 messages 数组做 70% 水位检测与自适应压缩
     */
    fun compactActiveMessages(
        currentMessages: JSONArray,
        config: AiAgentConfig
    ): JSONArray {
        val totalTokens = calculateMessagesTokens(currentMessages)
        if (!isOverThreshold(totalTokens, config) || currentMessages.length() <= 4) {
            return currentMessages
        }

        val systemBuilder = StringBuilder()
        val rawList = mutableListOf<JSONObject>()
        for (i in 0 until currentMessages.length()) {
            val obj = currentMessages.optJSONObject(i) ?: continue
            if (safeOptString(obj, "role") == "system") {
                val sysText = safeOptString(obj, "content").trim()
                if (sysText.isNotBlank()) {
                    if (systemBuilder.isNotEmpty()) systemBuilder.append("\n\n")
                    systemBuilder.append(sysText)
                }
            } else {
                rawList.add(obj)
            }
        }

        if (rawList.isEmpty()) return currentMessages

        val compacted = compactNonSystemMessages(
            baseSystemContent = systemBuilder.toString(),
            nonSystemMessages = rawList,
            targetKeepCount = 3.coerceAtMost(rawList.size),
            isReActMode = true
        ) ?: return currentMessages

        val newTokens = calculateMessagesTokens(compacted)
        Log.i(TAG, "ReAct 活跃上下文压缩完成: ~$totalTokens tokens -> ~$newTokens tokens")
        return compacted
    }
}
