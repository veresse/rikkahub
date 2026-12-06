package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.toJavaInstant

// 距上一条消息超过该阈值才附带「距上一条消息 X」的说明。
// 界面上已没有「时间提醒间隔」设置，这里固定为 60 分钟，避免历史配置的极端值（如 1 分钟）
// 让几乎每条请求都附带间隔说明。
private const val GAP_REPORT_THRESHOLD_MINUTES = 60

// 注入给模型的模板固定为中文，星期名也用英文固定渲染，避免跟随系统语言出现中英混排。
// 抽成常量便于以后多语言化；%s 依次是时间、星期、时区与间隔说明。
private const val TIME_REMINDER_TEMPLATE =
    "<time_reminder>当前时间：%s %s（%s）。" +
        "请在判断时间、作息、问候语（如早安/晚安）时以此为准；" +
        "除非用户询问时间，否则不要主动播报或复述这段内容。</time_reminder>"

/**
 * 时间提醒注入转换器
 *
 * 每一轮请求都在消息列表末尾追加一条合成消息，携带「请求发出时刻」的真实时间，
 * 让模型无需依赖工具调用就能判断当前时间、作息与问候语（早安/晚安）。
 *
 * 追加在末尾而不是写进 system prompt：system prompt 是请求前缀，每轮变化会破坏提示词缓存。
 */
object TimeReminderTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.assistant.enableTimeReminder) return messages
        return applyTimeReminder(messages)
    }
}

internal fun applyTimeReminder(
    messages: List<UIMessage>,
    now: Instant = Clock.System.now(),
): List<UIMessage> {
    if (messages.isEmpty()) return messages
    val last = messages.last()
    // 末尾是助手消息说明这一轮是从它继续（审批之后、续写、压缩失败重试）。
    // 在它后面追加 user 消息会终止续写语义：Anthropic 会结束 prefill，OpenAI/Google 会当成新一轮输入。
    // 工具调用中间步骤同样不能追加，否则部分提供商会因消息顺序报错。
    if (last.role == MessageRole.ASSISTANT) return messages

    val gapSeconds = (now - last.createdAt.toInstant(TimeZone.currentSystemDefault())).inWholeSeconds
        .coerceAtLeast(0)
    return messages + buildTimeReminderMessage(now, gapSeconds)
}

private fun buildTimeReminderMessage(
    instant: Instant,
    gapSeconds: Long,
): UIMessage {
    val zone = ZoneId.systemDefault()
    val javaInstant = instant.toJavaInstant()
    val zonedDateTime = javaInstant.atZone(zone)
    // 注入给模型的模板固定为中文，星期名也用英文固定渲染，避免跟随系统语言出现中英混排
    val dayOfWeek = zonedDateTime.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
    // 精确到分钟，避免秒级变化带来的噪声
    val timeStr = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone).format(javaInstant)
    val zoneInfo = if (gapSeconds > GAP_REPORT_THRESHOLD_MINUTES * 60L) {
        "${zone.id}，距上一条消息 ${formatGap(gapSeconds)}"
    } else {
        zone.id
    }
    val content = String.format(Locale.US, TIME_REMINDER_TEMPLATE, timeStr, dayOfWeek, zoneInfo)
    return UIMessage.user(content).copy(isSynthetic = true)
}

// 分钟向上取整避免「0 分钟」；小时保留「X 小时 Y 分钟」、天保留一位小数，
// 否则把 90 分钟说成「2 小时」、25 小时说成「2 天」同样是误导。
private fun formatGap(seconds: Long): String {
    return when {
        seconds < 60 -> "不到 1 分钟"
        seconds < 3600 -> "${(seconds + 59) / 60} 分钟"
        seconds < 86400 -> {
            val hours = seconds / 3600
            val minutes = (seconds % 3600 + 59) / 60
            when {
                minutes == 0L -> "$hours 小时"
                minutes == 60L -> "${hours + 1} 小时"
                else -> "$hours 小时 $minutes 分钟"
            }
        }
        else -> String.format(Locale.US, "%.1f 天", seconds / 86400.0)
    }
}
