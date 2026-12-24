package com.inputleaf.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.Badge
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.inputleaf.android.inject.SpeedSetting
import kotlin.math.roundToInt

@Composable
fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLargeEmphasized,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, bottom = 8.dp, top = 8.dp),
    )
}

class SettingsGroupScope {
    internal val rows = mutableListOf<@Composable (ListItemShapes) -> Unit>()

    fun row(content: @Composable (shapes: ListItemShapes) -> Unit) {
        rows += content
    }
}

/** A connected group of [SegmentedListItem]s; each row gets its position-aware shape. */
@Composable
fun SettingsGroup(modifier: Modifier = Modifier, content: SettingsGroupScope.() -> Unit) {
    val rows = SettingsGroupScope().apply(content).rows
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        rows.forEachIndexed { index, row -> row(ListItemDefaults.segmentedShapes(index, rows.size)) }
    }
}

@Composable
fun SettingsRow(
    icon: ImageVector,
    title: String,
    shapes: ListItemShapes,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailingContent: @Composable (() -> Unit)? = null,
    help: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) = SettingsRowImpl(
    leadingContent = { RowIcon(icon) },
    help = help,
    enabled = enabled,
    title = title,
    shapes = shapes,
    subtitle = subtitle,
    onClick = onClick,
    trailingContent = trailingContent,
)

@Composable
fun SettingsRow(
    painter: Painter,
    title: String,
    shapes: ListItemShapes,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailingContent: @Composable (() -> Unit)? = null,
) = SettingsRowImpl(
    leadingContent = {
        CircularAvatar(
            painter = painter,
            size = 40.dp,
            iconSize = 22.dp,
            backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
        )
    },
    title = title,
    shapes = shapes,
    subtitle = subtitle,
    onClick = onClick,
    trailingContent = trailingContent,
)

@Composable
fun SettingsBadgeRow(
    icon: ImageVector,
    title: String,
    shapes: ListItemShapes,
    subtitle: String? = null,
    count: Int? = null,
    onClick: (() -> Unit)? = null,
) = SettingsRow(
    icon = icon,
    title = title,
    shapes = shapes,
    subtitle = subtitle,
    onClick = onClick,
    trailingContent = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (count != null) {
                Badge(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Text(
                        "$count",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
            if (onClick != null) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    },
)

@Composable
fun SettingsSwitchRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shapes: ListItemShapes,
    subtitle: String? = null,
    enabled: Boolean = true,
    help: (@Composable () -> Unit)? = null,
) {
    SegmentedListItem(
        checked = checked,
        onCheckedChange = onCheckedChange,
        shapes = shapes,
        enabled = enabled,
        leadingContent = { RowIcon(icon) },
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                help?.invoke()
                Switch(checked = checked, onCheckedChange = null, enabled = enabled)
            }
        },
    ) {
        Text(title)
    }
}

/** A slider over [speed]'s options. Saves on release, so a drag doesn't resend the screen size at every stop. */
@Composable
fun SettingsSpeedRow(
    icon: ImageVector,
    title: String,
    speed: SpeedSetting,
    percent: Int,
    onPercentChange: (Int) -> Unit,
    shapes: ListItemShapes,
) {
    val saved = speed.options.indexOf(speed.fromStorage(percent)).toFloat()
    var position by remember(saved) { mutableFloatStateOf(saved) }
    val shown = speed.options[position.roundToInt()]
    SegmentedListItem(
        shapes = shapes,
        leadingContent = { RowIcon(icon) },
        supportingContent = {
            Slider(
                value = position,
                onValueChange = { position = it },
                onValueChangeFinished = { onPercentChange(speed.options[position.roundToInt()]) },
                valueRange = 0f..speed.options.lastIndex.toFloat(),
                steps = speed.options.size - 2,
                modifier = Modifier.semantics {
                    contentDescription = title
                    stateDescription = speed.label(shown)
                },
            )
        },
        // Always laid out, so the slider keeps its width whatever the value is.
        trailingContent = {
            IconButton(
                enabled = shown != speed.default,
                onClick = {
                    position = speed.options.indexOf(speed.default).toFloat()
                    onPercentChange(speed.default)
                },
            ) {
                Icon(Icons.Rounded.RestartAlt, contentDescription = "Reset $title")
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f))
            Text(
                speed.label(shown),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Single-choice connected button group, e.g. System / Light / Dark. */
@Composable
fun <T> ConnectedChoiceRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.forEachIndexed { index, (value, label) ->
            ToggleButton(
                checked = value == selected,
                onCheckedChange = { onSelect(value) },
                modifier = Modifier
                    .weight(1f)
                    .semantics { role = Role.RadioButton },
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
            ) {
                Text(label)
            }
        }
    }
}

@Composable
private fun RowIcon(icon: ImageVector) {
    CircularAvatar(
        icon = icon,
        size = 40.dp,
        iconSize = 22.dp,
        backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
    )
}

@Composable
private fun SettingsRowImpl(
    leadingContent: @Composable () -> Unit,
    title: String,
    shapes: ListItemShapes,
    subtitle: String?,
    onClick: (() -> Unit)?,
    trailingContent: @Composable (() -> Unit)?,
    help: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) {
    val supporting: (@Composable () -> Unit)? = subtitle?.let { { Text(it) } }
    val base: (@Composable () -> Unit)? = trailingContent ?: onClick?.let {
        { Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Navigate") }
    }
    val trailing: (@Composable () -> Unit)? = if (help == null) base else {
        {
            Row(verticalAlignment = Alignment.CenterVertically) {
                help()
                base?.invoke()
            }
        }
    }
    if (onClick != null) {
        SegmentedListItem(
            onClick = onClick,
            enabled = enabled,
            shapes = shapes,
            leadingContent = leadingContent,
            supportingContent = supporting,
            trailingContent = trailing,
        ) { Text(title) }
    } else {
        SegmentedListItem(
            shapes = shapes,
            leadingContent = leadingContent,
            supportingContent = supporting,
            trailingContent = trailing,
        ) { Text(title) }
    }
}

/**
 * A small "?" button that opens a help dialog. [items] are (bold name, description) paragraphs;
 * an empty name renders a plain paragraph.
 */
@Composable
fun HelpButton(title: String, items: List<Pair<String, String>>) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(
            Icons.Rounded.HelpOutline,
            contentDescription = "About $title",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items.forEach { (name, body) ->
                        Text(
                            buildAnnotatedString {
                                if (name.isNotEmpty()) {
                                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(name) }
                                    append(": ")
                                }
                                append(body)
                            }
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Got it") } },
        )
    }
}
