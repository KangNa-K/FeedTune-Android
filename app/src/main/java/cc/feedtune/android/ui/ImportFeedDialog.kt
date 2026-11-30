package cc.feedtune.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.PlaybackMode

@Composable
internal fun ImportFeedDialog(mode: PlaybackMode, onDismiss: () -> Unit, onImport: (String) -> Unit) {
    var url by rememberSaveable(mode) { mutableStateOf("") }
    var sourceName by rememberSaveable(mode) { mutableStateOf(SubscriptionSource.RSS.name) }
    var attempted by rememberSaveable(mode) { mutableStateOf(false) }
    val source = SubscriptionSource.valueOf(sourceName)
    val focus = remember { FocusRequester() }
    fun submit() {
        attempted = true
        source.validatedUrl(url)?.let(onImport)
    }
    FeedTuneAlertDialog(
        modifier = Modifier.testTag("add_subscription_dialog"),
        onDismissRequest = onDismiss,
        title = { Text("添加${mode.label}订阅") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(360.dp)).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("内容将添加到当前「${mode.label}」资料库。", style = MaterialTheme.typography.bodyMedium)
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    Row(
                        Modifier.fillMaxWidth().padding(4.dp).selectableGroup().testTag("feed_source_selector"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SubscriptionSource.entries.forEach { choice ->
                            val selected = source == choice
                            Surface(
                                modifier = Modifier.weight(1f),
                                shape = CircleShape,
                                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                                contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .selectable(selected = selected, role = Role.Tab, onClick = { sourceName = choice.name; attempted = false })
                                        .padding(horizontal = 8.dp, vertical = 8.dp).testTag("feed_source:${choice.name}"),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(choice.label, style = MaterialTheme.typography.labelLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = url,
                    onValueChange = { value ->
                        url = value
                        attempted = false
                        detectedSubscriptionSource(value)?.let { sourceName = it.name }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("feed_url").focusRequester(focus)
                        .semantics { contentDescription = "来源链接" },
                    placeholder = { Text(source.placeholder, maxLines = 1) },
                    shape = CircleShape,
                    isError = attempted && source.validatedUrl(url) == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                )
                if (attempted && source.validatedUrl(url) == null) {
                    Text("请输入有效的${source.label}链接（HTTP 或 HTTPS，不包含账号密码）。",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("feed_url_error"))
                }
                Text(source.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }, modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_import")) { Text("添加订阅") }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}
