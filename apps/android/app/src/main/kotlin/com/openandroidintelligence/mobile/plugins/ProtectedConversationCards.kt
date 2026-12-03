package com.openandroidintelligence.mobile.plugins

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.plugin.ui.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PROTECTED_CARDS_LOG_TAG = "ProtectedConversationCards"

private class ProtectedCardInvocationState {
    var plugin by mutableStateOf<String?>(null)
    var capability by mutableStateOf("")
    var parameters by mutableStateOf("{}")
    var busy by mutableStateOf(false)
    var result by mutableStateOf<String?>(null)
}

/** Signed card actions are authored by the host and pass through the current kernel grant. */
@Composable
fun ProtectedConversationCards(host: ProductionPluginHost, accountId: String?, openSettings: () -> Unit) {
    val revision by host.revision.collectAsState()
    val cards = remember(revision, accountId) { if (accountId == null) emptyList() else host.conversationCards() }
    val scope = rememberCoroutineScope()
    val state = remember(accountId) { ProtectedCardInvocationState() }
    Column {
        cards.forEach { (id, card) ->
            key(id, card.id) {
                PluginDeclarativeUi(
                    card,
                    PluginUiActionSink { component, action, value ->
                        handleProtectedCardAction(host, id, accountId, component, action, value, openSettings, state)
                    },
                )
            }
        }
        state.result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    state.plugin?.let { id ->
        ProtectedConversationInvokeDialog(
            entries = host.entries(id),
            state = state,
            onConfirm = { launchProtectedCardInvocation(host, scope, id, accountId, state) },
        )
    }
}

private fun handleProtectedCardAction(
    host: ProductionPluginHost,
    pluginId: String,
    accountId: String?,
    component: String,
    action: UiActionId,
    value: PluginUiActionValue,
    openSettings: () -> Unit,
    state: ProtectedCardInvocationState,
) {
    when (action) {
        UiActionId.REQUEST_GRANT, UiActionId.SELECT_PROVIDER -> openSettings()
        UiActionId.INVOKE_CAPABILITY, UiActionId.REFRESH_CARD -> {
            state.plugin = pluginId
            state.capability = host.entries(pluginId).firstOrNull()?.key.orEmpty()
            state.parameters = "{}"
        }
        UiActionId.SET_SETTING -> runCatching {
            host.setting(pluginId, accountId ?: error("PAIRING_REQUIRED"), component, settingActionValue(value))
        }.onFailure { state.result = "设置未保存，请检查当前插件授权。" }
    }
}

private fun settingActionValue(value: PluginUiActionValue): Any = when (value) {
    is PluginUiActionValue.ToggleValue -> value.checked
    is PluginUiActionValue.ChoiceValue -> value.optionId
    else -> error("UI_ACTION_INVALID")
}

@Composable
private fun ProtectedConversationInvokeDialog(
    entries: List<VerifiedCapability>,
    state: ProtectedCardInvocationState,
    onConfirm: () -> Unit,
) {
    val capability = state.capability
    AlertDialog(
        onDismissRequest = { if (!state.busy) state.plugin = null },
        shape = RoundedCornerShape(AppRadius.Card),
        title = { Text("确认设备能力调用") },
        text = {
            Column {
                entries.forEach { entry ->
                    TextButton(enabled = !state.busy, onClick = { state.capability = entry.key }) { Text(entry.key) }
                }
                Text("当前选择：$capability")
                OutlinedTextField(
                    value = state.parameters,
                    onValueChange = { state.parameters = it },
                    enabled = !state.busy,
                    label = { Text("参数 JSON") },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !state.busy && capability.isNotBlank(), onClick = onConfirm) {
                Text(if (state.busy) "执行中" else "执行")
            }
        },
        dismissButton = {
            TextButton(enabled = !state.busy, onClick = { state.plugin = null }) { Text("取消") }
        },
    )
}

private fun launchProtectedCardInvocation(
    host: ProductionPluginHost,
    scope: kotlinx.coroutines.CoroutineScope,
    pluginId: String,
    accountId: String?,
    state: ProtectedCardInvocationState,
) {
    val account = accountId ?: return
    val entry = host.entries(pluginId).firstOrNull { it.key == state.capability } ?: return
    val args = runCatching { Json.parse(state.parameters) }.getOrElse {
        state.result = "参数 JSON 无效"
        return
    }
    state.busy = true
    scope.launch {
        try {
            val output = invokeProtectedCapability(host, entry, account, args)
            if (output != null) {
                state.result = output
                state.plugin = null
            } else {
                state.result = "调用未完成，请检查当前授权、系统权限和参数。"
            }
        } finally {
            state.busy = false
        }
    }
}

private suspend fun invokeProtectedCapability(
    host: ProductionPluginHost,
    entry: VerifiedCapability,
    accountId: String,
    args: JsonValue,
): String? = try {
    val output = withContext(Dispatchers.IO) {
        host.invoke(entry.identity, accountId, entry.key, args, "ui_${UUID.randomUUID()}")
    }
    output.decodeToString().take(4000)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (cause: IllegalArgumentException) {
    Log.w(PROTECTED_CARDS_LOG_TAG, "PROTECTED_CARD_INVOKE_FAILED", cause)
    null
} catch (cause: IllegalStateException) {
    Log.w(PROTECTED_CARDS_LOG_TAG, "PROTECTED_CARD_INVOKE_FAILED", cause)
    null
} catch (cause: IOException) {
    Log.w(PROTECTED_CARDS_LOG_TAG, "PROTECTED_CARD_INVOKE_FAILED", cause)
    null
} catch (cause: SecurityException) {
    Log.w(PROTECTED_CARDS_LOG_TAG, "PROTECTED_CARD_INVOKE_FAILED", cause)
    null
} catch (cause: InterruptedException) {
    Log.w(PROTECTED_CARDS_LOG_TAG, "PROTECTED_CARD_INVOKE_FAILED", cause)
    null
}
