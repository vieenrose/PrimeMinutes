package studio.primeminutes.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import studio.primeminutes.R
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.reader.ReaderProtocol
import studio.primeminutes.core.text.FindReplace
import studio.primeminutes.core.text.FindReplace.Field
import studio.primeminutes.core.text.ScreenScript
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing
import studio.primeminutes.ui.theme.primeMinutesTextFieldColors

/**
 * "Find and replace" in the open meeting: the wrong text, the right one, then every occurrence with
 * its line, ticked, before anything changes. One button replaces the ticked ones in one step.
 * [refs] shows the speaker marks of the generated texts as names, like the rest of the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FindReplaceSheet(
    initialFind: String,
    initialReplacement: String = "",
    sources: List<FindReplace.Source>,
    utterances: List<TranscriptEvent.Utterance>,
    speakerName: (Int) -> String,
    refs: (String) -> String,
    /** The screen's Chinese script: what was typed is also looked for as the screen writes it. */
    script: ScreenScript?,
    onApply: (matches: List<FindReplace.Match>, replacement: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val pal = LocalPrimeMinutesPalette.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var find by rememberSaveable { mutableStateOf(initialFind) }
    var replacement by rememberSaveable { mutableStateOf(initialReplacement) }
    var insideWords by rememberSaveable { mutableStateOf(false) }
    val found = remember(sources, find, insideWords, script) { FindReplace.findShown(sources, find, insideWords) { script?.tr?.invoke(it) ?: it } }
    var unticked by remember(sources, find, insideWords) { mutableStateOf(emptySet<FindReplace.Match>()) }
    val byText = remember(found) { found.matches.groupBy { it.field to it.line } }
    // Texts that would be left with nothing keep what they have: shown on their rows, not counted.
    val kept = remember(byText, unticked, replacement, sources) {
        if (replacement.isNotBlank()) emptySet() else {
            val texts = sources.associate { (it.field to it.line) to it.text }
            byText.filter { (k, ms) -> ms.filter { it !in unticked }.let { t -> t.isNotEmpty() && FindReplace.replace(texts.getValue(k), t, replacement).isBlank() } }.keys
        }
    }
    val chosen = remember(found, unticked, kept) { found.matches.filter { it !in unticked && (it.field to it.line) !in kept } }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = pal.Slate900) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 18.dp).padding(bottom = Spacing.md)) {
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("replace-list")) {
                item(key = "head") {
                    Column {
                        Text(
                            stringResource(R.string.replace_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                            color = pal.Slate200, modifier = Modifier.semantics { heading() },
                        )
                        OutlinedTextField(
                            value = find, onValueChange = { find = it.replace('\n', ' ') }, singleLine = true,
                            label = { Text(stringResource(R.string.replace_find)) }, colors = primeMinutesTextFieldColors(),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm).testTag("replace-find")
                                .then(if (initialFind.isBlank()) Modifier.focusRequester(focus) else Modifier),
                        )
                        OutlinedTextField(
                            value = replacement, onValueChange = { replacement = it.replace('\n', ' ') }, singleLine = true,
                            label = { Text(stringResource(R.string.replace_with)) }, colors = primeMinutesTextFieldColors(),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs).testTag("replace-with")
                                .then(if (initialFind.isBlank()) Modifier else Modifier.focusRequester(focus)),
                        )
                        val note = when {
                            find.isBlank() -> stringResource(R.string.replace_intro)
                            found.matches.isEmpty() -> stringResource(R.string.search_no_matches)
                            else -> pluralStringResource(R.plurals.replace_matches, found.matches.size, found.matches.size, chosen.size)
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                note, style = MaterialTheme.typography.bodySmall, color = pal.Slate400,
                                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            if (found.matches.isNotEmpty()) {
                                val all = unticked.isEmpty()
                                TextButton(onClick = { unticked = if (all) found.matches.toSet() else emptySet() }, modifier = Modifier.testTag("replace-all-none")) {
                                    Text(stringResource(if (all) R.string.replace_select_none else R.string.select_all))
                                }
                            }
                        }
                        if (found.insideWords > 0 || insideWords) TickRow(insideWords, { insideWords = it }, Modifier.testTag("replace-inside")) {
                            Text(
                                stringResource(R.string.replace_inside_words, found.insideWords),
                                style = MaterialTheme.typography.bodySmall, color = pal.Slate200,
                            )
                        }
                        if (found.matches.isNotEmpty() && replacement.isEmpty()) Text(
                            stringResource(R.string.replace_empty_note), style = MaterialTheme.typography.bodySmall, color = pal.Slate400,
                            modifier = Modifier.padding(vertical = Spacing.xs),
                        )
                    }
                }
                fun LazyListScope.group(field: Field, label: Int) {
                    val ms = found.matches.filter { it.field == field }
                    if (ms.isEmpty()) return
                    item(key = "h-$field") {
                        Text(
                            stringResource(label) + " · ${ms.size}", style = MaterialTheme.typography.labelSmall, color = pal.Slate400,
                            fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = Spacing.sm, bottom = 2.dp).semantics { heading() },
                        )
                    }
                    items(ms, key = { "${it.field}-${it.line}-${it.start}" }) { m ->
                        val text = sources.firstOrNull { it.field == m.field && it.line == m.line }?.text ?: return@items
                        val c = remember(text, m) { FindReplace.context(text, m) }
                        val u = if (field == Field.TRANSCRIPT) utterances.getOrNull(m.line) else null
                        TickRow(m !in unticked, { on -> unticked = if (on) unticked - m else unticked + m }) {
                            Column {
                                if (u != null) Text(
                                    listOfNotNull(ReaderProtocol.formatTs(u.startSec.toInt()), u.speaker?.let(speakerName)).joinToString("  "),
                                    style = MaterialTheme.typography.labelMedium, color = pal.Sky,
                                )
                                Text(
                                    buildAnnotatedString {
                                        append(if (field == Field.TRANSCRIPT) c.before else refs(c.before))
                                        withStyle(SpanStyle(background = pal.Sky.copy(alpha = 0.35f), fontWeight = FontWeight.SemiBold)) { append(c.hit) }
                                        append(if (field == Field.TRANSCRIPT) c.after else refs(c.after))
                                    },
                                    style = MaterialTheme.typography.bodySmall, color = pal.Slate200, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                )
                                if (m !in unticked && (m.field to m.line) in kept) Text(
                                    stringResource(R.string.replace_kept_blank), style = MaterialTheme.typography.labelSmall, color = pal.Slate400,
                                )
                            }
                        }
                    }
                }
                group(Field.TRANSCRIPT, R.string.search_results_transcript)
                group(Field.TITLE, R.string.replace_group_title)
                group(Field.SUMMARY, R.string.tab_summary)
                group(Field.ACTIONS, R.string.export_heading_actions)
            }
            Button(
                onClick = { onApply(chosen, replacement) }, enabled = chosen.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm).heightIn(min = 48.dp).testTag("replace-apply"),
            ) {
                Text(if (chosen.isEmpty()) stringResource(R.string.replace_apply_none) else pluralStringResource(R.plurals.replace_apply, chosen.size, chosen.size))
            }
        }
    }
}

/** A full-width row with a tick box, one control for TalkBack. */
@Composable
private fun TickRow(on: Boolean, onToggle: (Boolean) -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(
        modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox, onValueChange = onToggle).heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = on, onCheckedChange = null, modifier = Modifier.padding(end = Spacing.md))
        content()
    }
}
