package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration

class TimeReminderTransformerTest {

    private fun userMessage(text: String, createdAt: LocalDateTime) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = createdAt,
    )

    private fun assistantMessageWithTool() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Text("调用工具"),
            UIMessagePart.Tool(
                toolCallId = "call-1",
                toolName = "test_tool",
                input = "{}",
            ),
        ),
    )

    private fun getMessageText(msg: UIMessage): String =
        msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    private val currentTimePattern = Regex("当前时间：\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")

    @Test
    fun `empty messages should return empty`() {
        assertEquals(0, applyTimeReminder(emptyList()).size)
    }

    @Test
    fun `single message should append one reminder at the end`() {
        val messages = listOf(userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0)))
        val result = applyTimeReminder(messages)

        assertEquals(2, result.size)
        assertEquals("Hello", getMessageText(result[0]))
        assertTrue(result[1].isSynthetic)
        assertTrue(getMessageText(result[1]).contains("<time_reminder>"))
        assertTrue(currentTimePattern.containsMatchIn(getMessageText(result[1])))
    }

    @Test
    fun `reminder should be appended after every message regardless of gap`() {
        val messages = listOf(
            userMessage("Msg 1", LocalDateTime(2026, 2, 20, 10, 0)),
            userMessage("Msg 2", LocalDateTime(2026, 2, 20, 10, 30)),
            userMessage("Msg 3", LocalDateTime(2026, 2, 22, 10, 0)),
        )
        val result = applyTimeReminder(messages)

        // 3 条原始消息 + 1 条末尾提醒；旧的「按间隔插多条」行为不再存在
        assertEquals(4, result.size)
        assertEquals("Msg 1", getMessageText(result[0]))
        assertEquals("Msg 2", getMessageText(result[1]))
        assertEquals("Msg 3", getMessageText(result[2]))
        assertTrue(result[3].isSynthetic)
        assertTrue(currentTimePattern.containsMatchIn(getMessageText(result[3])))
    }

    @Test
    fun `reminder should contain instruction to avoid announcing time`() {
        val messages = listOf(userMessage("早上好", LocalDateTime(2026, 2, 22, 9, 0)))
        val text = getMessageText(applyTimeReminder(messages).last())

        assertTrue(text.contains("早安/晚安"))
        assertTrue(text.contains("除非用户询问时间"))
        assertFalse(text.contains("since last message"))
    }

    @Test
    fun `assistant message with tool call should not get reminder appended`() {
        val messages = listOf(
            userMessage("查一下", LocalDateTime(2026, 2, 22, 10, 0)),
            assistantMessageWithTool(),
        )
        val result = applyTimeReminder(messages)

        assertEquals(2, result.size)
        assertFalse(result.any { it.isSynthetic })
    }

    @Test
    fun `assistant message without tool call should not get reminder appended`() {
        val messages = listOf(
            userMessage("你好", LocalDateTime(2026, 2, 22, 10, 0)),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("你好，有什么可以帮你？")),
            ),
        )
        val result = applyTimeReminder(messages)

        // 末尾是助手消息时这一轮是从它续写，追加 user 消息会终止续写语义（Anthropic prefill 等）
        assertEquals(2, result.size)
        assertFalse(result.any { it.isSynthetic })
    }

    @Test
    fun `weekday name uses a single language`() {
        val messages = listOf(userMessage("嗨", LocalDateTime(2026, 2, 22, 10, 0)))
        val text = getMessageText(applyTimeReminder(messages).last())

        // 注入模板固定中文，星期名固定英文，不应随系统语言变成中文星期
        assertTrue(
            text,
            Regex("Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday").containsMatchIn(text)
        )
        assertFalse(Regex("星期[一二三四五六日天]|周[一二三四五六日天]").containsMatchIn(text))
    }

    @Test
    fun `gap duration keeps hours and minutes instead of rounding up to whole hours`() {
        val created = LocalDateTime(2026, 2, 22, 10, 0)
        val base = created.toInstant(TimeZone.currentSystemDefault())

        val ninetyMinutes = getMessageText(
            applyTimeReminder(
                listOf(userMessage("嗨", created)),
                now = base + Duration.parse("PT90M"),
            ).last()
        )
        assertTrue(ninetyMinutes, ninetyMinutes.contains("距上一条消息 1 小时 30 分钟"))

        val twentyFiveHours = getMessageText(
            applyTimeReminder(
                listOf(userMessage("嗨", created)),
                now = base + Duration.parse("PT25H"),
            ).last()
        )
        assertTrue(twentyFiveHours, twentyFiveHours.contains("距上一条消息 1.0 天"))
    }

    @Test
    fun `short gap omits the gap phrase`() {
        val created = LocalDateTime(2026, 2, 22, 10, 0)
        val base = created.toInstant(TimeZone.currentSystemDefault())

        val text = getMessageText(
            applyTimeReminder(
                listOf(userMessage("嗨", created)),
                now = base + Duration.parse("PT30M"),
            ).last()
        )
        assertFalse(text, text.contains("距上一条消息"))
    }
}
