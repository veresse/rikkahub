package me.rerere.rikkahub.ui.pages.setting.autochat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.AutoChatRecord
import me.rerere.rikkahub.data.model.AutoChatRule
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.AutoChatRepository
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.autochat.AutoChatExecutionResult
import me.rerere.rikkahub.service.autochat.AutoChatScheduler
import kotlin.uuid.Uuid

sealed class TestState {
    data object Idle : TestState()
    data object Testing : TestState()
    data class Success(val text: String) : TestState()
    data class Failed(val error: String) : TestState()
}

class AutoChatViewModel(
    private val repository: AutoChatRepository,
    private val scheduler: AutoChatScheduler,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
) : ViewModel() {

    val rules: StateFlow<List<AutoChatRule>> = repository.getAllRules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentRecords: StateFlow<List<AutoChatRecord>> = repository.getRecentRecords(100)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _testState = MutableStateFlow<TestState>(TestState.Idle)
    val testState: StateFlow<TestState> = _testState.asStateFlow()

    fun resetTestState() {
        _testState.value = TestState.Idle
    }

    fun saveRule(rule: AutoChatRule, onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            val exists = repository.getRuleById(rule.id)
            // 用户保存（含重新绑定）后清除待重绑标记，让下一次触发重新校验
            val cleaned = rule.copy(needsRebind = false, lastError = null)
            if (exists == null) {
                repository.insertRule(cleaned)
            } else {
                repository.updateRule(cleaned.copy(version = rule.version + 1))
            }
            // 绑定或时间变了：先清掉旧的未执行排期，否则当天仍按旧时间/旧绑定触发。
            // enqueueUniqueWork 用的是 ExistingWorkPolicy.KEEP，同名任务还在 delay 中时会保留旧延迟。
            scheduler.cancelRule(rule.id)
            scheduler.reconcile()
            onSaved()
        }
    }

    fun toggleRuleEnabled(rule: AutoChatRule) {
        viewModelScope.launch {
            val updated = rule.copy(
                enabled = !rule.enabled,
                needsRebind = false,
                lastError = null,
                version = rule.version + 1,
            )
            repository.updateRule(updated)
            if (updated.enabled) {
                scheduler.reconcile()
            } else {
                scheduler.cancelRule(rule.id)
            }
        }
    }

    fun deleteRule(ruleId: Uuid, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            scheduler.cancelRule(ruleId)
            repository.deleteRule(ruleId)
            scheduler.reconcile()
            onDeleted()
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            repository.deleteAllRecords()
        }
    }

    fun testRule(rule: AutoChatRule) {
        viewModelScope.launch {
            _testState.value = TestState.Testing
            val result = try {
                scheduler.triggerManualTest(rule)
            } catch (e: CancellationException) {
                _testState.value = TestState.Idle
                throw e
            } catch (e: Exception) {
                AutoChatExecutionResult.Failed(e)
            }
            _testState.value = when (result) {
                is AutoChatExecutionResult.Success -> TestState.Success(result.text)
                is AutoChatExecutionResult.Failed -> TestState.Failed(result.error.message ?: "Unknown error")
                is AutoChatExecutionResult.Skipped -> TestState.Failed("Skipped: ${result.reason}")
            }
        }
    }

    suspend fun getConversationsForAssistant(assistantId: Uuid): List<Conversation> =
        conversationRepo.getConversationsOfAssistant(assistantId).first()
}
