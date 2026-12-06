package me.rerere.rikkahub.data.datastore

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsNormalizationTest {

    @Test
    fun `time reminder migration enables all assistants once`() {
        val settings = Settings(
            assistants = listOf(
                Assistant(enableTimeReminder = false),
                Assistant(enableTimeReminder = true),
            ),
            timeReminderDefaultApplied = false,
        )

        val migrated = settings.withTimeReminderDefault()

        assertTrue(migrated.timeReminderDefaultApplied)
        assertTrue(migrated.assistants.all { it.enableTimeReminder })
    }

    @Test
    fun `time reminder migration respects manual disable after applied`() {
        val settings = Settings(
            assistants = listOf(Assistant(enableTimeReminder = false)),
            timeReminderDefaultApplied = true,
        )

        val result = settings.withTimeReminderDefault()

        assertTrue(result.timeReminderDefaultApplied)
        assertFalse(result.assistants.first().enableTimeReminder)
    }
}
