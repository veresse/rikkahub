package me.rerere.rikkahub.service.autochat

import android.app.PendingIntent
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.autochat.AutoChatTimeEngine
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.AutoChatRecord
import me.rerere.rikkahub.data.model.AutoChatRule
import me.rerere.rikkahub.data.model.AutoChatSkipReason
import me.rerere.rikkahub.data.model.AutoChatStatus
import me.rerere.rikkahub.data.model.AutoChatType
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.AutoChatRepository
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.rikkahub.utils.sendNotification
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private const val TAG = "AutoChatExecution"

// 与 AutoChatWorker 共用的最大尝试次数：runAttemptCount 从 0 开始，0/1 重试，2 时放弃（共 3 次）
internal const val AUTO_CHAT_MAX_ATTEMPTS = 3

// 天气文本里「最高」「最低」与数字之间常夹着「气温：」「温」等单位/标点，只允许空白会导致
// 解析失败，进而误判为「天气适宜」。这里容许最多 8 个非数字字符。
private val MAX_TEMP = Regex("""最高[^0-9\-]{0,8}(-?\d+(?:\.\d+)?)""")
private val MIN_TEMP = Regex("""最低[^0-9\-]{0,8}(-?\d+(?:\.\d+)?)""")

// 只匹配具体降水现象词，并用后行断言排除「无雨」这类否定说法；
// 原来的 Regex("雨|雪") 会把「降雨概率 0%」「无雨」甚至地名里的单字误判为有雨雪。
private val PRECIPITATION =
    Regex("""(?<!无)(小雨|中雨|大雨|暴雨|阵雨|雷阵雨|雨夹雪|小雪|中雪|大雪|暴雪|冻雨|毛毛雨)""")

sealed class AutoChatExecutionResult {
    data class Success(val messageId: Uuid, val text: String) : AutoChatExecutionResult()
    data class Skipped(val reason: String) : AutoChatExecutionResult()
    data class Failed(val error: Throwable) : AutoChatExecutionResult()
}

class AutoChatExecutionService(
    private val context: Context,
    private val repository: AutoChatRepository,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val requestFactory: ChatRequestFactory,
    private val mcpManager: McpManager,
    private val timeEngine: AutoChatTimeEngine = AutoChatTimeEngine(),
) {
    suspend fun executeOccurrence(
        occurrenceId: Uuid,
        isManualTest: Boolean = false
    ): AutoChatExecutionResult = execute(occurrenceId, isManualTest)

    suspend fun executeManualTest(record: AutoChatRecord, rule: AutoChatRule): AutoChatExecutionResult {
        require(record.occurrenceType == AutoChatType.MANUAL_TEST && record.ruleId == rule.id)
        return execute(record.id, isManualTest = true, ruleSnapshot = rule)
    }

    /**
     * WorkManager 放弃重试时把记录落成终态。
     *
     * 瞬时故障在 execute() 里保持 SCHEDULED 以便 claim 重试；但重试耗尽后 Worker 返回
     * Result.failure()，若不落 FAILED，下一次 reconcile() 会重新 enqueue 同一条记录并重置
     * runAttemptCount，造成持续故障反复消耗模型额度、且留下永远「已排期」的僵尸记录。
     *
     * 必须重读最新记录（execute() 里的 record 是 claim 之前的快照），且只处理仍是 SCHEDULED 的记录。
     */
    suspend fun markOccurrenceAbandoned(occurrenceId: Uuid, error: Throwable) = withContext(Dispatchers.IO) {
        val record = repository.getRecordById(occurrenceId) ?: return@withContext
        if (record.status != AutoChatStatus.SCHEDULED) return@withContext
        repository.updateRecord(
            record.copy(
                status = AutoChatStatus.FAILED,
                actualTime = System.currentTimeMillis(),
                errorMessage = "重试 $AUTO_CHAT_MAX_ATTEMPTS 次后仍失败：" +
                    (error.message ?: error.javaClass.simpleName),
            )
        )
    }

    private suspend fun execute(
        occurrenceId: Uuid,
        isManualTest: Boolean,
        ruleSnapshot: AutoChatRule? = null,
    ): AutoChatExecutionResult = withContext(Dispatchers.IO) {
        val record = repository.getRecordById(occurrenceId)
            ?: return@withContext AutoChatExecutionResult.Failed(IllegalArgumentException("Occurrence not found: $occurrenceId"))

        // 原子 Claim，防止重复执行
        if (!isManualTest) {
            val claimed = repository.claimOccurrence(
                id = record.id,
                fromStatus = AutoChatStatus.SCHEDULED,
                toStatus = AutoChatStatus.RUNNING,
                actualTime = System.currentTimeMillis()
            )
            if (!claimed) {
                Log.w(TAG, "Occurrence ${record.id} already claimed or processed, skipping")
                return@withContext AutoChatExecutionResult.Skipped("ALREADY_CLAIMED")
            }
        }

        val rule = ruleSnapshot ?: repository.getRuleById(record.ruleId)
        if (rule == null || (!rule.enabled && !isManualTest)) {
            repository.updateRecord(
                record.copy(
                    status = AutoChatStatus.CANCELLED,
                    actualTime = System.currentTimeMillis(),
                    skipReason = AutoChatSkipReason.RULE_DISABLED,
                    errorMessage = "规则不存在或已关闭",
                )
            )
            return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.RULE_DISABLED)
        }

        val settings = settingsStore.awaitLoaded()

        // 验证角色和会话是否存在且匹配
        val assistant = settings.getAssistantById(rule.assistantId)
        val conversation = conversationRepo.getConversationById(rule.conversationId)
        if (assistant == null || conversation == null || conversation.assistantId != rule.assistantId) {
            val reason = when {
                assistant == null -> "绑定角色不存在（id=${rule.assistantId}）"
                conversation == null -> "绑定会话不存在（id=${rule.conversationId}）"
                else -> "会话已改绑到其他角色（会话=${rule.conversationId}，规则=${rule.assistantId}）"
            }
            Log.w(TAG, "AutoChat binding invalid: $reason")
            // 只标记为待重绑，不关闭规则：用户重新开启后不会再被静默关闭
            if (rule.needsRebind) {
                repository.updateRecord(
                    record.copy(
                        status = AutoChatStatus.SKIPPED,
                        actualTime = System.currentTimeMillis(),
                        skipReason = AutoChatSkipReason.TARGET_NOT_FOUND,
                        errorMessage = reason,
                    )
                )
                return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.TARGET_NOT_FOUND)
            }
            repository.updateRecord(
                record.copy(
                    status = AutoChatStatus.FAILED,
                    actualTime = System.currentTimeMillis(),
                    skipReason = AutoChatSkipReason.TARGET_NOT_FOUND,
                    errorMessage = reason,
                )
            )
            repository.updateRule(
                rule.copy(
                    needsRebind = true,
                    lastError = reason,
                    version = rule.version + 1,
                )
            )
            if (!isManualTest) {
                sendAutoChatNotification(
                    conversationId = rule.conversationId,
                    assistantName = context.getString(R.string.auto_chat_rebind_notification_title),
                    content = context.getString(
                        R.string.auto_chat_rebind_notification_content,
                        rule.name.ifBlank { context.getString(R.string.auto_chat_default_rule_name) },
                    ),
                    notificationIdSuffix = "rebind",
                )
            }
            return@withContext AutoChatExecutionResult.Failed(IllegalStateException(reason))
        }

        // 绑定已恢复：清除待重绑标记
        if (rule.needsRebind || rule.lastError != null) {
            repository.updateRule(
                rule.copy(needsRebind = false, lastError = null, version = rule.version + 1)
            )
        }

        // 验证模型配置
        val model = settings.getChatModelOf(conversation)
        if (model == null || model.findProvider(settings.providers) == null) {
            val reason = "模型配置缺失或供应商失效"
            repository.updateRecord(
                record.copy(
                    status = AutoChatStatus.FAILED,
                    actualTime = System.currentTimeMillis(),
                    errorMessage = reason,
                )
            )
            return@withContext AutoChatExecutionResult.Failed(IllegalStateException(reason))
        }

        // 非手动测试时，进行运行时各种条件检查
        if (!isManualTest) {
            val nowMillis = System.currentTimeMillis()

            // 1. 延迟超时检查
            if (timeEngine.isDelayedExpired(record.scheduledTime, nowMillis, rule.maxDelayMinutes)) {
                repository.updateRecord(
                    record.copy(
                        status = AutoChatStatus.MISSED,
                        actualTime = nowMillis,
                        skipReason = AutoChatSkipReason.MISSED_DELAY,
                        errorMessage = "任务触发延迟已超过设定的最大延迟限制（${rule.maxDelayMinutes}分钟）",
                    )
                )
                return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.MISSED_DELAY)
            }

            // 2. 安静时段检查
            val nowTime = java.time.LocalTime.now()
            val quietStart = AutoChatTimeEngine.parseLocalTime(rule.quietHoursStart)
            val quietEnd = AutoChatTimeEngine.parseLocalTime(rule.quietHoursEnd)
            if (AutoChatTimeEngine.isTimeInQuietHours(nowTime, rule.quietHoursEnabled, quietStart, quietEnd)) {
                repository.updateRecord(
                    record.copy(
                        status = AutoChatStatus.SKIPPED,
                        actualTime = nowMillis,
                        skipReason = AutoChatSkipReason.QUIET_HOURS,
                        errorMessage = "当前处于安静时段（${rule.quietHoursStart} - ${rule.quietHoursEnd}）",
                    )
                )
                return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.QUIET_HOURS)
            }

            // 3. 当天上限检查
            val todaySucceeded = repository.getSuccessfulCountOnDate(rule.conversationId, record.targetDate)
            if (todaySucceeded >= rule.dailyMaxMessages) {
                repository.updateRecord(
                    record.copy(
                        status = AutoChatStatus.SKIPPED,
                        actualTime = nowMillis,
                        skipReason = AutoChatSkipReason.DAILY_LIMIT_REACHED,
                        errorMessage = "已达到当天自动消息上限（${rule.dailyMaxMessages}条）",
                    )
                )
                return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.DAILY_LIMIT_REACHED)
            }

            // 4. 若为随机任务，检查为未到达的固定问候预留名额
            if (record.occurrenceType == AutoChatType.RANDOM) {
                val fixedSlots = timeEngine.calculateFixedSlots(rule)
                val remainingFixed = fixedSlots.count { it.scheduledTimeMillis > nowMillis }
                if (!timeEngine.canExecuteRandomTask(todaySucceeded, rule.dailyMaxMessages, remainingFixed)) {
                    repository.updateRecord(
                        record.copy(
                            status = AutoChatStatus.SKIPPED,
                            actualTime = nowMillis,
                            skipReason = AutoChatSkipReason.RESERVED_FOR_FIXED,
                            errorMessage = "剩余额度需预留给尚未到达的固定问候任务",
                        )
                    )
                    return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.RESERVED_FOR_FIXED)
                }

                // 5. 最短间隔检查
                val lastSuccess = repository.getLastSuccessfulRecord(rule.conversationId)
                val lastSuccessTime = lastSuccess?.actualTime ?: lastSuccess?.scheduledTime
                if (!timeEngine.isMinIntervalSatisfied(lastSuccessTime, nowMillis, rule.minIntervalMinutes)) {
                    repository.updateRecord(
                        record.copy(
                            status = AutoChatStatus.SKIPPED,
                            actualTime = nowMillis,
                            skipReason = AutoChatSkipReason.MIN_INTERVAL_NOT_MET,
                            errorMessage = "距上一条成功主动消息未达到最短间隔（${rule.minIntervalMinutes}分钟）",
                        )
                    )
                    return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.MIN_INTERVAL_NOT_MET)
                }

                // 6. 未读防打扰检查
                if (rule.skipIfUnread) {
                    val lastMessageId = lastSuccess?.messageId
                    val currentMessages = conversation.currentMessages
                    val messagesAfter = if (lastMessageId != null) {
                        val idx = currentMessages.indexOfFirst { it.id == lastMessageId }
                        if (idx != -1) currentMessages.drop(idx + 1) else currentMessages
                    } else {
                        currentMessages
                    }
                    if (!timeEngine.hasUserRepliedSinceLastAuto(messagesAfter)) {
                        repository.updateRecord(
                            record.copy(
                                status = AutoChatStatus.SKIPPED,
                                actualTime = nowMillis,
                                skipReason = AutoChatSkipReason.UNREAD_UNREPLIED,
                                errorMessage = "检测到上一条主动消息用户尚未回复，触发防打扰跳过",
                            )
                        )
                        return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.UNREAD_UNREPLIED)
                    }
                }
            }
        }

        // 会话互斥检查：真实用户消息优先，绝不打断正在进行的聊天生成
        if (chatService.isSessionBusy(rule.conversationId)) {
            val reason = "会话正在进行生成或等待审批，为避免打扰用户已跳过本次主动消息"
            repository.updateRecord(
                record.copy(
                    status = if (isManualTest) AutoChatStatus.FAILED else AutoChatStatus.SKIPPED,
                    actualTime = System.currentTimeMillis(),
                    skipReason = AutoChatSkipReason.SESSION_BUSY,
                    errorMessage = reason,
                )
            )
            return@withContext AutoChatExecutionResult.Skipped(AutoChatSkipReason.SESSION_BUSY)
        }

        // 天气只附加到每天第一条固定问候（手动测试也附带，便于验证）
        val shouldAttachWeather = when (record.occurrenceType) {
            AutoChatType.MANUAL_TEST -> true
            AutoChatType.FIXED -> record.slotIndex == 0 &&
                repository.getSuccessfulCountOnDate(rule.conversationId, record.targetDate) == 0
            AutoChatType.RANDOM -> false
        }
        val weatherText = if (shouldAttachWeather) fetchWeatherViaMcp(settings, conversation) else null

        // 开始实际生成
        try {
            var generatedMessageId: Uuid? = null
            var generatedTextResult = ""

            chatService.withExistingSession(rule.conversationId) { session ->
                val currentConversation = session.state.value
                val currentHistory = currentConversation.currentMessages

                // 格式化时间与提示词
                val nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                val triggerTypeStr = if (record.occurrenceType == AutoChatType.FIXED) "定时问候" else "日常主动对话"
                val basePrompt = if (record.occurrenceType == AutoChatType.FIXED) rule.fixedPrompt else rule.randomPrompt
                val weatherBlock = weatherText?.let {
                    "\n\n【今日天气（工具返回，务必以此为准，不得编造）】\n$it\n" +
                        "必须在本次问候里加入一句明确的天气提醒，不要用暗示代替：" +
                        "天气含雨/雪时提醒带伞或防滑；最高温≥30℃提醒少穿、注意防晒；最低温≤5℃提醒多穿、注意保暖；" +
                        "最高温与最低温相差≥10℃提醒早晚增减衣物；其余情况提醒天气适宜、适合出行。" +
                        "不要复述本段指令。"
                }.orEmpty()
                val promptWithTime = "【系统主动触发 - 当前时间: $nowStr, 类型: $triggerTypeStr】\n$basePrompt$weatherBlock"

                val syntheticPrompt = UIMessage.user(promptWithTime).copy(isSynthetic = true)
                val messagesForModel = currentHistory + syntheticPrompt

                // 使用无副作用工具的上下文
                val turn = requestFactory.createAutoChatContext(settings, currentConversation)

                val (agentRequest, agentHooks) = requestFactory.createAgent(
                    turn = turn,
                    messages = messagesForModel,
                    processingStatus = MutableStateFlow(null),
                )

                var finalMessage: UIMessage? = null
                runAgent(agentRequest, agentHooks).flowOn(Dispatchers.IO).collect { event ->
                    if (event is AgentEvent.MessageUpdated) {
                        finalMessage = event.message
                    }
                }

                val modelText = finalMessage?.toText()?.trim().orEmpty()
                if (modelText.isBlank()) {
                    throw IllegalStateException("模型未返回有效文本内容")
                }
                // 模型可能只用隐晦的角色描写暗示天气，这里追加一条确定性提醒，确保用户收到明确建议
                val text = if (weatherText != null) {
                    val withReminder = appendWeatherReminder(modelText, weatherText)
                    if (withReminder == modelText && !modelText.contains("天气提醒")) {
                        // 无法判定天气：应检查 MCP 返回格式，确认「最高/最低」后是否有非数字字符
                        Log.w(
                            TAG,
                            "Weather text has no parsable max/min temperature or precipitation, " +
                                "skip deterministic reminder: ${weatherText.take(200)}"
                        )
                    }
                    withReminder
                } else {
                    modelText
                }

                // 独立创建助手节点，确保即使历史最后一条是助手也不会覆盖
                val newMessageId = Uuid.random()
                val autoChatMessage = (finalMessage ?: UIMessage.assistant(text)).copy(
                    id = newMessageId,
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(text)),
                    annotations = listOf(UIMessageAnnotation.AutoChat(isTest = isManualTest)),
                    modelId = turn.model.id,
                    modelSnapshot = ModelSnapshot(modelId = turn.model.modelId, displayName = turn.model.displayName),
                    isSynthetic = false,
                )

                session.update { latest ->
                    latest.copy(
                        messageNodes = latest.messageNodes + autoChatMessage.toMessageNode()
                    )
                }
                session.flush()

                generatedMessageId = newMessageId
                generatedTextResult = text

                val contextCount = currentHistory.size
                val memoryUsed = turn.assistant.enableMemory && turn.memories.isNotEmpty()
                val weatherStatus = when {
                    weatherText != null -> "天气数据已注入"
                    shouldAttachWeather -> "天气工具不可用，已降级"
                    else -> "本条无需天气"
                }
                val contextSummary = "历史消息条数: $contextCount, 角色记忆生效: $memoryUsed, 模型: ${turn.model.displayName}, $weatherStatus"

                repository.updateRecord(
                    record.copy(
                        status = AutoChatStatus.SUCCEEDED,
                        actualTime = System.currentTimeMillis(),
                        messageId = newMessageId,
                        contextSummary = contextSummary,
                        errorMessage = null,
                        skipReason = null,
                    )
                )

                // 若开启通知且非测试模式，发送系统通知
                if (rule.enableNotification && !isManualTest) {
                    sendAutoChatNotification(
                        conversationId = rule.conversationId,
                        assistantName = assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) },
                        content = if (rule.showPreview) text else "给你发来了一条消息",
                    )
                }
            }

            return@withContext AutoChatExecutionResult.Success(
                messageId = checkNotNull(generatedMessageId),
                text = generatedTextResult
            )
        } catch (e: CancellationException) {
            // 协程取消不是业务失败：必须向上传播，不能落库成 FAILED（否则 WorkManager
            // 取消任务、用户划掉应用时会留下一条假的失败记录）
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "AutoChat generation failed", e)
            // 瞬时网络故障保持 SCHEDULED：WorkManager 返回 Result.retry() 后会再次进入
            // execute()，而 claimOccurrence 只接受 SCHEDULED，写成 FAILED 会让重试永远拿不到记录。
            // 手动测试不参与重试，直接标记 FAILED。
            val transient = !isManualTest && isTransientNetworkError(e)
            repository.updateRecord(
                record.copy(
                    status = if (transient) AutoChatStatus.SCHEDULED else AutoChatStatus.FAILED,
                    actualTime = System.currentTimeMillis(),
                    errorMessage = e.message ?: e.javaClass.simpleName,
                )
            )
            return@withContext AutoChatExecutionResult.Failed(e)
        }
    }

    /**
     * 主动消息默认禁用工具，这里在生成前单独调用一次只读天气工具并把文本注入提示词。
     * 任何配置缺失、工具不可用、超时或异常都降级为“不带天气”，绝不影响自动消息本身。
     *
     * 追加给用户的正文只包含确定性的建议，不包含 MCP 原始返回（原始文本可能有多行预报、
     * JSON 片段和字段名，只用于判断天气现象与温度）。
     *
     * 纯函数，不依赖 Android 框架，便于单元测试；无法判定时原样返回，由调用方打日志。
     */
    internal companion object {

        internal fun appendWeatherReminder(message: String, weather: String): String {
            if (message.contains("天气提醒")) return message
            val advice = weatherAdvice(weather) ?: return message
            return "$message\n\n【天气提醒】$advice"
        }

        /**
         * 返回确定性的天气建议；null 表示既没有可判定的降水现象，也解析不出温度。
         *
         * 温度解析不出来时不能断言「天气适宜」——无法验证的判断可能与事实相反。
         * 降水现象是可直接判定的，因此即使没有温度也保留带伞提醒。
         */
        private fun weatherAdvice(weather: String): String? {
            val maxTemp = MAX_TEMP.find(weather)?.groupValues?.get(1)?.toFloatOrNull()
            val minTemp = MIN_TEMP.find(weather)?.groupValues?.get(1)?.toFloatOrNull()
            return when {
                PRECIPITATION.containsMatchIn(weather) -> "有雨雪，记得带伞并注意防滑。"
                maxTemp != null && maxTemp >= 30 -> "气温偏高，建议少穿一些并注意防晒。"
                minTemp != null && minTemp <= 5 -> "气温偏低，建议多穿一些、注意保暖。"
                maxTemp != null && minTemp != null && maxTemp - minTemp >= 10 -> "早晚温差较大，记得适时增减衣物。"
                // 只有两个温度都解析出来时才能断言「天气适宜」：只有一个温度时可能漏掉温差，
                // 给出无法验证的结论。返回 null 让调用方打日志暴露 MCP 返回格式问题。
                maxTemp != null && minTemp != null -> "天气适宜，适合出行。"
                else -> null
            }
        }
    }

    private suspend fun fetchWeatherViaMcp(settings: Settings, conversation: Conversation): String? {
        val assistant = settings.getAssistantOf(conversation)
        val weatherTool = mcpManager.getAllAvailableTools(assistant).firstOrNull { (_, serverName, tool) ->
            serverName.equals("XianWeather", ignoreCase = true) &&
                tool.enable &&
                tool.name == "get_xian_weather"
        } ?: run {
            Log.i(TAG, "XianWeather MCP tool not configured, skip weather context")
            return null
        }
        return try {
            withTimeout(15_000) {
                val parts = mcpManager.callTool(
                    serverId = weatherTool.first,
                    toolName = "get_xian_weather",
                    args = JsonObject(emptyMap()),
                )
                parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                    .takeIf { it.isNotBlank() }
            }
        } catch (e: TimeoutCancellationException) {
            // withTimeout 超时抛的是 CancellationException 子类，必须单独降级，
            // 否则会逃出 execute() 的 try，让已 claim 的记录永久停在 RUNNING。
            // 不能用 withTimeoutOrNull：那会连外部取消一起吞掉。
            Log.w(TAG, "Fetch XianWeather timed out after 15s, continue without weather")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Fetch XianWeather failed, continue without weather", e)
            null
        }
    }

    private fun sendAutoChatNotification(
        conversationId: Uuid,
        assistantName: String,
        content: String,
        notificationIdSuffix: String = "",
    ) {
        if (!NotificationUtil.hasNotificationPermission(context)) return

        val notificationId = ("autochat_${notificationIdSuffix}_$conversationId").hashCode()
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            conversationIntent(context, conversationId.toString()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = notificationId
        ) {
            title = assistantName
            this.content = content
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            visibility = NotificationCompat.VISIBILITY_PRIVATE
            contentIntent = pendingIntent
        }
    }
}
