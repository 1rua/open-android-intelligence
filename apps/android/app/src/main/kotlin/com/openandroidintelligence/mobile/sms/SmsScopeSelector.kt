package com.openandroidintelligence.mobile.sms

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.mobile.push.MAX_SMS_PUSH_FILTER_ENTRIES
import com.openandroidintelligence.mobile.push.MAX_SMS_PUSH_FILTER_ENTRY_LENGTH
import com.openandroidintelligence.mobile.push.PushFilterEditor
import com.openandroidintelligence.mobile.push.SmsPushScope
import com.openandroidintelligence.mobile.settings.SettingsAdaptiveSingleChoiceSelector
import com.openandroidintelligence.ui.resources.R as UiR

/** 短信筛选模式互斥，切换模式时保留已添加的条件。 */
@Composable
internal fun SmsScopeSelector(scope: SmsPushScope, enabled: Boolean, onChange: (SmsPushScope) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        SettingsAdaptiveSingleChoiceSelector(
            options = SmsScopeMode.entries,
            selected = scope.mode,
            enabled = enabled,
            labelOf = { stringResource(it.labelRes()) },
            selectionIcon = { it.selectionIcon() },
            onSelect = { if (scope.mode != it) onChange(scope.copy(mode = it)) },
            itemModifier = { Modifier.testTag("push-sms-mode-${it.name.lowercase()}") },
        )
        if (scope.mode != SmsScopeMode.ALL) key(scope.mode) { SmsScopeConditions(scope, enabled, onChange) }
    }
}

@Composable
private fun SmsScopeConditions(scope: SmsPushScope, enabled: Boolean, onChange: (SmsPushScope) -> Unit) {
    val byKeyword = scope.mode == SmsScopeMode.KEYWORDS
    PushFilterEditor(
        labelRes = if (byKeyword) UiR.string.capability_push_keywords_hint else UiR.string.capability_push_phone_numbers_hint,
        values = if (byKeyword) scope.keywords else scope.senderAddresses,
        enabled = enabled,
        tagPrefix = "push-sms",
        ignoreCase = byKeyword,
        canAdd = { values, entry ->
            values.size < MAX_SMS_PUSH_FILTER_ENTRIES && entry.length <= MAX_SMS_PUSH_FILTER_ENTRY_LENGTH
        },
        onChange = { onChange(if (byKeyword) scope.copy(keywords = it) else scope.copy(senderAddresses = it)) },
    )
}

private fun SmsScopeMode.selectionIcon() = when (this) {
    SmsScopeMode.ALL -> Icons.Outlined.DoneAll
    SmsScopeMode.KEYWORDS -> Icons.Outlined.Search
    SmsScopeMode.PHONE_NUMBERS -> Icons.Outlined.Phone
}

private fun SmsScopeMode.labelRes(): Int = when (this) {
    SmsScopeMode.ALL -> UiR.string.capability_push_all
    SmsScopeMode.KEYWORDS -> UiR.string.capability_push_keywords
    SmsScopeMode.PHONE_NUMBERS -> UiR.string.capability_push_phone_numbers
}
