package com.openandroidintelligence.mobile.settings.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.diagnostics.AuditEventSummary
import com.openandroidintelligence.mobile.diagnostics.AuditOutcome
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySource
import com.openandroidintelligence.mobile.diagnostics.AuditSummaryStatus
import com.openandroidintelligence.ui.resources.R as UiR

internal fun Modifier.settingsLogPageInsets(padding: PaddingValues): Modifier =
    fillMaxSize().padding(padding).consumeWindowInsets(padding)

@Composable
internal fun SettingsLogList(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = Dimensions.ReadingWidth).fillMaxSize(),
            state = state,
            contentPadding = PaddingValues(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}

@Composable
internal fun AuditLogContent(
    snapshot: AuditSummarySnapshot?,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    actions: (@Composable () -> Unit)? = null,
) {
    SettingsLogList(modifier, state) {
        actions?.let { item(contentType = "actions") { it() } }
        if (snapshot == null) {
            item { LogStatusText(stringResource(UiR.string.settings_audit_loading)) }
            return@SettingsLogList
        }
        item(contentType = "verification") { AuditVerification(snapshot) }
        if (snapshot.records.isEmpty() && snapshot.status != AuditSummaryStatus.UNREADABLE) {
            item { LogStatusText(stringResource(UiR.string.settings_audit_empty)) }
        }
        items(snapshot.records, contentType = { "audit_record" }) { AuditLogRow(it) }
    }
}

@Composable
private fun AuditVerification(snapshot: AuditSummarySnapshot) = SettingsLogCard {
    val status = auditStatusLabel(snapshot.status)
    LogStatusText(
        stringResource(UiR.string.settings_audit_chain_status, status),
        error = snapshot.status == AuditSummaryStatus.BROKEN || snapshot.status == AuditSummaryStatus.UNREADABLE,
    )
    Text(
        stringResource(UiR.string.settings_audit_counts, snapshot.records.size, snapshot.verifiedRecords),
        style = MaterialTheme.typography.bodyMedium,
    )
    snapshot.firstBrokenRecord?.let { line ->
        Text(stringResource(UiR.string.settings_audit_first_broken, line), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun AuditLogRow(record: AuditEventSummary) = SettingsLogCard {
    Text(record.action, style = MaterialTheme.typography.titleSmall)
    val time = record.timestamp?.toString() ?: stringResource(UiR.string.settings_log_unknown_time)
    val result = stringResource(auditOutcomeLabel(record.outcome))
    Text(
        stringResource(UiR.string.settings_audit_row_metadata, time, stringResource(auditSourceLabel(record.source)), result),
        style = MaterialTheme.typography.bodyMedium,
        color = if (record.outcome == AuditOutcome.ALLOWED) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
    )
}

@Composable
internal fun SettingsLogCard(content: @Composable ColumnScope.() -> Unit) {
    SettingsSectionCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}

@Composable
internal fun LogStatusText(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun auditStatusLabel(status: AuditSummaryStatus): String = stringResource(when (status) {
    AuditSummaryStatus.INTACT -> UiR.string.settings_audit_intact
    AuditSummaryStatus.LEGACY_UNCHAINED -> UiR.string.settings_audit_legacy
    AuditSummaryStatus.BROKEN -> UiR.string.settings_audit_broken
    AuditSummaryStatus.UNREADABLE -> UiR.string.settings_audit_unreadable
    AuditSummaryStatus.UNAVAILABLE -> UiR.string.settings_audit_unavailable
})

private fun auditSourceLabel(source: AuditSummarySource): Int = when (source) {
    AuditSummarySource.PLATFORM -> UiR.string.settings_audit_source_platform
    AuditSummarySource.BUILT_IN -> UiR.string.settings_audit_source_builtin
    AuditSummarySource.PLUGIN -> UiR.string.settings_audit_source_plugin
    AuditSummarySource.UNKNOWN -> UiR.string.settings_audit_source_unknown
}

private fun auditOutcomeLabel(outcome: AuditOutcome): Int = when (outcome) {
    AuditOutcome.ALLOWED -> UiR.string.settings_audit_allowed
    AuditOutcome.DENIED -> UiR.string.settings_audit_denied
    AuditOutcome.FAILED -> UiR.string.settings_audit_failed
}
