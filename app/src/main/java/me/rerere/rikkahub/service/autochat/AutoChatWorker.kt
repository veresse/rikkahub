package me.rerere.rikkahub.service.autochat

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlin.uuid.Uuid

class AutoChatWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val executionService: AutoChatExecutionService,
    private val scheduler: AutoChatScheduler,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val KEY_OCCURRENCE_ID = "occurrence_id"
        const val KEY_RULE_ID = "rule_id"

        fun createInputData(occurrenceId: Uuid, ruleId: Uuid) = workDataOf(
            KEY_OCCURRENCE_ID to occurrenceId.toString(),
            KEY_RULE_ID to ruleId.toString(),
        )
    }

    override suspend fun doWork(): Result {
        val occurrenceIdStr = inputData.getString(KEY_OCCURRENCE_ID) ?: return Result.failure()
        val occurrenceId = runCatching { Uuid.parse(occurrenceIdStr) }.getOrNull() ?: return Result.failure()

        val result = executionService.executeOccurrence(occurrenceId, isManualTest = false)

        // 每次执行完毕后幂等更新后续排期
        try {
            scheduler.reconcile()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return when (result) {
            is AutoChatExecutionResult.Success, is AutoChatExecutionResult.Skipped -> Result.success()
            is AutoChatExecutionResult.Failed -> {
                if (runAttemptCount < AUTO_CHAT_MAX_ATTEMPTS - 1 && isTransientNetworkError(result.error)) {
                    Result.retry()
                } else {
                    // 放弃重试：execute() 对瞬时故障写回的是 SCHEDULED，若这里不落终态，
                    // 下一次 reconcile() 会重新 enqueue（runAttemptCount 归零）并反复消耗额度。
                    runCatching { executionService.markOccurrenceAbandoned(occurrenceId, result.error) }
                    Result.failure()
                }
            }
        }
    }
}
