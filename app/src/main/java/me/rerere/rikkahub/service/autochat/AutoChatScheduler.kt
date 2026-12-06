package me.rerere.rikkahub.service.autochat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.autochat.AutoChatTimeEngine
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.AutoChatRecord
import me.rerere.rikkahub.data.model.AutoChatRule
import me.rerere.rikkahub.data.model.AutoChatStatus
import me.rerere.rikkahub.data.model.AutoChatType
import me.rerere.rikkahub.data.repository.AutoChatRepository
import me.rerere.rikkahub.data.repository.ConversationRepository
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val TAG = "AutoChatScheduler"
const val TAG_AUTO_CHAT = "tag_auto_chat"

class AutoChatScheduler(
    private val context: Context,
    private val repository: AutoChatRepository,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val timeEngine: AutoChatTimeEngine = AutoChatTimeEngine(),
    private val lazyExecutionService: Lazy<AutoChatExecutionService>,
) {
    private val mutex = Mutex()

    /**
     * App 启动时对 needsRebind 规则做一次纯绑定校验，不做任何排期。
     *
     * reconcile() 会过滤掉 needsRebind 规则，执行服务里「绑定恢复自动清标记」的分支因此
     * 永远走不到，规则只能靠用户手动保存/开关恢复。这里在启动时校验一次：若角色、会话
     * 都还在且会话确实指向该角色，就清掉标记，让后续 reconcile() 能重新为它排期。
     * 绑定仍然失效的规则保持 needsRebind，不产生无用的排期与记录。
     */
    suspend fun healNeedsRebind(): Unit = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.awaitLoaded()
            val staleRules = repository.getAllRulesList().filter { it.enabled && it.needsRebind }
            for (rule in staleRules) {
                val assistant = settings.getAssistantById(rule.assistantId)
                val conversation = conversationRepo.getConversationById(rule.conversationId)
                if (assistant != null && conversation != null && conversation.assistantId == rule.assistantId) {
                    repository.updateRule(
                        rule.copy(needsRebind = false, lastError = null, version = rule.version + 1)
                    )
                    Log.i(TAG, "AutoChat rule ${rule.id} binding recovered, needsRebind cleared")
                }
            }
        }.onFailure { Log.e(TAG, "healNeedsRebind failed", it) }
    }

    /**
     * 协调所有启用规则的未来触发任务（幂等），并在 WorkManager 中登记
     *
     * @param includeToday 是否给「今天」仍未到期的槽位排期。恢复备份后传 false，
     * 只从明天开始排期，避免用户突然收到一串补发的主动消息。
     */
    suspend fun reconcile(includeToday: Boolean = true): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                // 绑定失效的规则由执行服务标记为 needsRebind，这里不再为它排期：
                // 否则每天都会产生一条注定被跳过的记录和一次无用的 WorkManager 唤醒。
                val enabledRules = repository.getEnabledRules().filter { !it.needsRebind }
                val today = timeEngine.getTodayDate()
                val tomorrow = today.plusDays(1)
                val nowMillis = timeEngine.nowMillis()

                val workManager = WorkManager.getInstance(context)

                for (rule in enabledRules) {
                    if (includeToday) {
                        scheduleRuleForDate(rule, today, nowMillis, workManager)
                    }
                    scheduleRuleForDate(rule, tomorrow, nowMillis, workManager)
                }

                // 清理 90 天前的历史记录
                val ninetyDaysAgo = nowMillis - 90L * 24 * 3600 * 1000L
                repository.deleteOlderRecords(ninetyDaysAgo)
            } catch (e: Exception) {
                Log.e(TAG, "reconcile failed", e)
            }
        }
    }

    private suspend fun scheduleRuleForDate(
        rule: AutoChatRule,
        date: LocalDate,
        nowMillis: Long,
        workManager: WorkManager,
    ) {
        val dateStr = date.format(AutoChatTimeEngine.DATE_FORMATTER)

        // 1. 固定时间槽
        val fixedSlots = timeEngine.calculateFixedSlots(rule, date)
        for (slot in fixedSlots) {
            // 如果计划时间已经过去超过 maxDelayMinutes，且未排过，跳过
            if (timeEngine.isDelayedExpired(slot.scheduledTimeMillis, nowMillis, rule.maxDelayMinutes)) {
                continue
            }

            var record = repository.getOccurrence(rule.id, dateStr, slot.slotIndex, AutoChatType.FIXED)
            if (record == null) {
                val newRecord = AutoChatRecord(
                    id = Uuid.random(),
                    ruleId = rule.id,
                    assistantId = rule.assistantId,
                    conversationId = rule.conversationId,
                    occurrenceType = AutoChatType.FIXED,
                    targetDate = dateStr,
                    slotIndex = slot.slotIndex,
                    scheduledTime = slot.scheduledTimeMillis,
                    status = AutoChatStatus.SCHEDULED,
                )
                repository.insertRecord(newRecord)
                record = newRecord
            }

            if (record.status == AutoChatStatus.SCHEDULED) {
                enqueueWorker(record, workManager, nowMillis)
            }
        }

        // 2. 随机时间槽
        if (rule.randomEnabled) {
            val randomSlots = timeEngine.calculateRandomSlots(rule, date)
            for (slot in randomSlots) {
                if (timeEngine.isDelayedExpired(slot.scheduledTimeMillis, nowMillis, rule.maxDelayMinutes)) {
                    continue
                }

                var record = repository.getOccurrence(rule.id, dateStr, slot.slotIndex, AutoChatType.RANDOM)
                if (record == null) {
                    val newRecord = AutoChatRecord(
                        id = Uuid.random(),
                        ruleId = rule.id,
                        assistantId = rule.assistantId,
                        conversationId = rule.conversationId,
                        occurrenceType = AutoChatType.RANDOM,
                        targetDate = dateStr,
                        slotIndex = slot.slotIndex,
                        scheduledTime = slot.scheduledTimeMillis,
                        status = AutoChatStatus.SCHEDULED,
                    )
                    repository.insertRecord(newRecord)
                    record = newRecord
                }

                if (record.status == AutoChatStatus.SCHEDULED) {
                    enqueueWorker(record, workManager, nowMillis)
                }
            }
        }
    }

    private fun enqueueWorker(
        record: AutoChatRecord,
        workManager: WorkManager,
        nowMillis: Long,
    ) {
        val delayMillis = (record.scheduledTime - nowMillis).coerceAtLeast(0)
        val workName = "autochat_occ_${record.id}"

        val request = OneTimeWorkRequestBuilder<AutoChatWorker>()
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setInputData(AutoChatWorker.createInputData(record.id, record.ruleId))
            .addTag(TAG_AUTO_CHAT)
            .addTag("rule_${record.ruleId}")
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()

        workManager.enqueueUniqueWork(
            workName,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    /**
     * 取消规则并清理该规则下的未执行排期
     */
    suspend fun cancelRule(ruleId: Uuid): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                val workManager = WorkManager.getInstance(context)
                workManager.cancelAllWorkByTag("rule_$ruleId")
                repository.deleteScheduledByRuleId(ruleId)
            } catch (e: Exception) {
                Log.e(TAG, "cancelRule failed: $ruleId", e)
            }
        }
    }

    /**
     * 备份恢复后的保护机制：
     * 取消旧任务并清理未执行排期，然后按恢复后的规则重新排期。
     * 不再一刀切禁用所有规则（那会让用户误以为规则每天自动关闭）；
     * 若恢复后绑定失效，执行服务会标记为 needsRebind 并通知用户。
     *
     * 恢复后不补发今天的消息，只从明天开始排期：备份可能来自另一台设备或很久以前，
     * 若绑定恰好仍然有效，立即排期会让用户突然收到一串主动消息。
     */
    suspend fun onDatabaseRestored(): Unit = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                val workManager = WorkManager.getInstance(context)
                workManager.cancelAllWorkByTag(TAG_AUTO_CHAT)
                repository.deleteAllScheduledRecords()
            }
            reconcile(includeToday = false)
            val restoredCount = runCatching {
                repository.getEnabledRules().count { !it.needsRebind }
            }.getOrDefault(0)
            if (restoredCount > 0) {
                showRestoreToast(restoredCount)
            }
            Log.i(
                TAG,
                "Database restore handled: stale auto-chat work cancelled, " +
                    "$restoredCount rules rescheduled from tomorrow."
            )
        } catch (e: Exception) {
            Log.e(TAG, "onDatabaseRestored cleanup failed", e)
        }
    }

    private fun showRestoreToast(ruleCount: Int) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(
                    context,
                    context.getString(R.string.auto_chat_restore_resumed, ruleCount),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * 立即测试：走同一角色、会话、上下文和模型生成链路，独立测试标记，不计入限额与间隔
     */
    suspend fun triggerManualTest(rule: AutoChatRule): AutoChatExecutionResult = withContext(Dispatchers.IO) {
        val testRecord = repository.createManualTestRecord(
            rule = rule,
            targetDate = timeEngine.getTodayDateString(),
            nowMillis = timeEngine.nowMillis(),
        )
        lazyExecutionService.value.executeManualTest(testRecord, rule)
    }
}
