package studio.primeminutes.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import studio.primeminutes.R
import studio.primeminutes.core.alerts.KeywordAlertMatcher
import studio.primeminutes.core.alerts.KeywordAlerts
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing
import java.util.Locale

/**
 * Settings › Name and keyword alerts (#53): "my name" and the keyword list (both empty = off), how the
 * alerts work, and — when the app may not post notifications — why they then only reach the user on
 * the recording screen, with a way to the system switch. Saved as typed; a recording in progress
 * watches the new words from its next settled line, so this page stays editable while recording.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KeywordAlertsPanel() {
    val pal = LocalPrimeMinutesPalette.current
    val ctx = LocalContext.current
    val config by KeywordAlerts.config(ctx).collectAsState()
    // The field keeps its own text (a trailing space while typing a full name must survive the save).
    var name by rememberSaveable { mutableStateOf(config.name) }
    OutlinedTextField(
        value = name,
        onValueChange = { name = it; KeywordAlerts.save(ctx, KeywordAlerts.config(ctx).value.copy(name = it)) },
        label = { Text(stringResource(R.string.alerts_my_name)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("alerts-name"),
    )
    Text(stringResource(R.string.alerts_keywords), style = MaterialTheme.typography.bodyMedium, color = pal.Slate200,
        modifier = Modifier.padding(top = Spacing.xs))
    if (config.keywords.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        config.keywords.forEach { w ->
            val remove = stringResource(R.string.alerts_remove, w)
            InputChip(
                selected = false,
                onClick = { KeywordAlerts.save(ctx, config.copy(keywords = config.keywords - w)) },
                label = { Text(w) },
                trailingIcon = { Icon(Icons.Filled.Close, contentDescription = remove, modifier = Modifier.size(18.dp)) },
            )
        }
    }
    var draft by rememberSaveable { mutableStateOf("") }
    // The first keyword is when a notification first matters: ask then, not at launch.
    val askNotify = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    val add = {
        val more = KeywordAlertMatcher.parse(draft)
        if (more.isNotEmpty()) {
            val now = KeywordAlerts.config(ctx).value
            KeywordAlerts.save(ctx, now.copy(keywords = (now.keywords + more).distinctBy { it.lowercase(Locale.ROOT) }))
            draft = ""
            if (android.os.Build.VERSION.SDK_INT >= 33) askNotify.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            placeholder = { Text(stringResource(R.string.alerts_add_hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { add() }),
            modifier = Modifier.weight(1f).testTag("alerts-add-field"),
        )
        Spacer(Modifier.width(Spacing.xs))
        TextButton(onClick = add, enabled = draft.isNotBlank(), modifier = Modifier.testTag("alerts-add")) {
            Text(stringResource(R.string.alerts_add), color = pal.Sky)
        }
    }
    Text(stringResource(R.string.alerts_hint), style = MaterialTheme.typography.bodySmall, color = pal.Slate400)
    // Re-checked on every return to the app (the user may have just switched notifications on).
    var canNotify by remember { mutableStateOf(KeywordAlerts.canNotify(ctx)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) canNotify = KeywordAlerts.canNotify(ctx) }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    if (!canNotify) {
        Text(stringResource(R.string.alerts_no_notif), style = MaterialTheme.typography.bodySmall, color = pal.WarningText,
            modifier = Modifier.padding(top = Spacing.xs).testTag("alerts-no-notif"))
        OutlinedButton(onClick = { KeywordAlerts.openNotificationSettings(ctx) }) {
            Text(stringResource(R.string.alerts_notif_settings))
        }
    }
}
