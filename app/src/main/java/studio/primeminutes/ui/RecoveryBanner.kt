package studio.primeminutes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import studio.primeminutes.R
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing

/** Something launch recovery did, or offers ([action]); never a question the user must answer. */
class RecoveryNotice(val text: String, val action: String? = null, val onAction: () -> Unit = {})

@Composable
fun RecoveryBanner(notice: RecoveryNotice, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    Card(
        modifier = modifier.fillMaxWidth().testTag("recovery-banner"),
        colors = CardDefaults.cardColors(containerColor = pal.PanelSurface),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, pal.Hairline),
    ) {
        Row(Modifier.padding(start = Spacing.lg), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Restore, contentDescription = null, tint = pal.Sky, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(Spacing.sm))
            Text(
                notice.text,
                style = MaterialTheme.typography.bodyMedium,
                color = pal.Slate200,
                modifier = Modifier.weight(1f).padding(vertical = Spacing.sm),
            )
            notice.action?.let { TextButton(onClick = { onDismiss(); notice.onAction() }) { Text(it) } }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cd_dismiss), tint = pal.Slate400, modifier = Modifier.size(18.dp))
            }
        }
    }
}
