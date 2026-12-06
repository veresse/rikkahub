package me.rerere.rikkahub.service.autochat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class AutoChatWeatherReminderTest {

    private val message = "早安，今天也要加油。"

    @Test
    fun `parses max and min temperature behind unit words`() {
        val result = AutoChatExecutionService.appendWeatherReminder(
            message,
            "西安 今日最高气温 20 度，最低气温 8 度，晴。",
        )
        assertTrue(result, result.contains("【天气提醒】"))
        assertTrue(result, result.contains("早晚温差较大"))
    }

    @Test
    fun `parses colon style max temperature`() {
        val result = AutoChatExecutionService.appendWeatherReminder(
            message,
            "最高气温：35℃，最低气温：26℃",
        )
        assertTrue(result, result.contains("气温偏高"))
    }

    @Test
    fun `parses short unit style max temperature`() {
        val result = AutoChatExecutionService.appendWeatherReminder(
            message,
            "最高温 12℃，最低温 2℃",
        )
        assertTrue(result, result.contains("气温偏低"))
    }

    @Test
    fun `does not assert pleasant weather when temperatures are unparsable`() {
        val result = AutoChatExecutionService.appendWeatherReminder(message, "今日气温 12℃，体感偏凉。")
        assertEquals(message, result)
        assertFalse(result, result.contains("天气适宜"))
    }

    @Test
    fun `does not assert pleasant weather when only one temperature is parsable`() {
        assertEquals(message, AutoChatExecutionService.appendWeatherReminder(message, "今日最高气温 20℃，晴。"))
        assertEquals(message, AutoChatExecutionService.appendWeatherReminder(message, "今日最低气温 8℃，晴。"))
    }

    @Test
    fun `keeps umbrella advice when precipitation is detected without temperature`() {
        val result = AutoChatExecutionService.appendWeatherReminder(message, "今日有小雨，请注意。")
        assertTrue(result, result.contains("带伞"))
    }

    @Test
    fun `negated precipitation is not treated as rain or snow`() {
        assertEquals(message, AutoChatExecutionService.appendWeatherReminder(message, "今日无雨，降雨概率 0%。"))
        assertEquals(message, AutoChatExecutionService.appendWeatherReminder(message, "未来 24 小时雨量为 0。"))
    }

    @Test
    fun `sleet is treated as precipitation`() {
        val result = AutoChatExecutionService.appendWeatherReminder(
            message,
            "最高气温 2℃，最低气温 -3℃，有雨夹雪。",
        )
        assertTrue(result, result.contains("带伞"))
    }

    @Test
    fun `raw tool payload is not exposed to the user facing message`() {
        val raw = """{"city":"西安","temp_max":12,"desc":"多云"} 最高气温 12℃，最低气温 3℃"""
        val result = AutoChatExecutionService.appendWeatherReminder(message, raw)
        assertTrue(result, result.contains("【天气提醒】"))
        assertFalse(result, result.contains("temp_max"))
        assertFalse(result, result.contains("city"))
        assertFalse(result, result.contains("{"))
    }

    @Test
    fun `already annotated message is left unchanged`() {
        val already = "$message\n\n【天气提醒】有雨雪，记得带伞并注意防滑。"
        assertEquals(already, AutoChatExecutionService.appendWeatherReminder(already, "小雨"))
    }

    @Test
    fun `transient network errors are recognized through the cause chain`() {
        assertTrue(isTransientNetworkError(SocketTimeoutException("timeout")))
        // 域名解析失败是持续状态，不应触发 WorkManager 重试
        assertFalse(isTransientNetworkError(UnknownHostException("no host")))
        assertTrue(isTransientNetworkError(IOException("read timeout")))
        assertTrue(isTransientNetworkError(IllegalStateException("wrapped", IOException("connect timeout"))))
        assertFalse(isTransientNetworkError(IllegalStateException("模型未返回有效文本内容")))
    }
}
