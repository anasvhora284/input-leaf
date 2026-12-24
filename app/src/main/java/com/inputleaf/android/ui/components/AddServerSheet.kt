package com.inputleaf.android.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.inputleaf.android.network.ConnectionMethod
import com.inputleaf.android.network.ConnectionProbe
import com.inputleaf.android.network.ProbeResult
import com.inputleaf.android.network.SetupStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

val ConnectionMethod.icon: ImageVector
    get() = when (this) {
        ConnectionMethod.WIFI -> Icons.Rounded.Wifi
        ConnectionMethod.TUNNEL -> Icons.Rounded.VpnLock
        ConnectionMethod.USB -> Icons.Rounded.Usb
    }

private sealed interface TestState {
    data object Idle : TestState
    data class Testing(val host: String) : TestState
    data class Done(val host: String, val method: ConnectionMethod, val result: ProbeResult) : TestState
}

/**
 * Add a server by hand: pick how the phone reaches the PC, follow that method's steps,
 * test the address, then save and connect.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AddServerSheet(
    initialMethod: ConnectionMethod,
    canConnect: Boolean,
    onSave: (address: String, connect: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var method by remember { mutableStateOf(initialMethod) }
    var address by remember { mutableStateOf(if (initialMethod == ConnectionMethod.USB) "127.0.0.1" else "") }
    var test by remember { mutableStateOf<TestState>(TestState.Idle) }
    val valid = ConnectionProbe.isValidAddress(address)
    val invalid = address.isNotBlank() && !valid

    fun pick(m: ConnectionMethod) {
        method = m
        test = TestState.Idle
        if (m == ConnectionMethod.USB) {
            address = "127.0.0.1"
        } else if (ConnectionMethod.of(address) == ConnectionMethod.USB) {
            address = ""
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ExpressiveSheetHeader(
                icon = Icons.Rounded.AddLink,
                title = "Add Server",
                description = "Choose how this phone reaches your PC.",
            )

            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                val methods = ConnectionMethod.entries
                methods.forEachIndexed { index, m ->
                    MethodRow(
                        method = m,
                        selected = m == method,
                        shapes = ListItemDefaults.segmentedShapes(index, methods.size),
                        onClick = { pick(m) },
                    )
                }
            }

            AnimatedContent(
                targetState = method,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "setupSteps",
            ) { m -> SetupStepsCard(m) }

            OutlinedTextField(
                value = address,
                onValueChange = {
                    address = it
                    test = TestState.Idle
                },
                label = { Text("PC address") },
                placeholder = {
                    Text(
                        when (method) {
                            ConnectionMethod.TUNNEL -> "100.x.y.z or pc.tailnet.ts.net"
                            ConnectionMethod.USB -> "127.0.0.1"
                            ConnectionMethod.WIFI -> "192.168.1.20 or my-pc.local"
                        },
                    )
                },
                leadingIcon = { Icon(method.icon, contentDescription = null) },
                trailingIcon = if (address.isNotEmpty()) {
                    {
                        IconButton(onClick = { address = ""; test = TestState.Idle }) {
                            Icon(Icons.Rounded.Cancel, contentDescription = "Clear")
                        }
                    }
                } else {
                    null
                },
                isError = invalid,
                supportingText = { Text(if (invalid) "Enter an IPv4 address or a name" else "Port 24800") },
                singleLine = true,
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )

            AnimatedContent(
                targetState = test,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "testResult",
                modifier = Modifier.animateContentSize(),
            ) { state -> TestResultCard(state) }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val host = address.trim()
                        val m = method
                        test = TestState.Testing(host)
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { ConnectionProbe.probe(host) }
                            // The address or method may have changed while the probe ran.
                            if (address.trim() == host && method == m) test = TestState.Done(host, m, result)
                        }
                    },
                    enabled = valid && test !is TestState.Testing,
                    modifier = Modifier.weight(1f),
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.Rounded.NetworkCheck, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Test")
                }
                Button(
                    onClick = { onSave(address.trim(), true) },
                    enabled = valid && canConnect,
                    modifier = Modifier.weight(1f),
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.Rounded.AddLink, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Save & connect")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MethodRow(
    method: ConnectionMethod,
    selected: Boolean,
    shapes: androidx.compose.material3.ListItemShapes,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    SegmentedListItem(
        onClick = onClick,
        shapes = shapes,
        colors = if (selected) {
            ListItemDefaults.segmentedColors(
                containerColor = colors.primaryContainer,
                contentColor = colors.onPrimaryContainer,
                supportingContentColor = colors.onPrimaryContainer,
            )
        } else {
            ListItemDefaults.segmentedColors()
        },
        leadingContent = {
            CircularAvatar(
                icon = method.icon,
                size = 44.dp,
                iconSize = 22.dp,
                backgroundColor = if (selected) colors.primary else colors.secondaryContainer,
                shape = if (selected) MaterialShapes.Cookie9Sided.toShape() else MaterialShapes.Circle.toShape(),
            )
        },
        supportingContent = { Text(method.tagline) },
        trailingContent = { RadioButton(selected = selected, onClick = null) },
    ) {
        Text(method.title)
    }
}

@Composable
private fun SetupStepsCard(method: ConnectionMethod) {
    val context = LocalContext.current
    val tailscaleLaunch = remember(method) {
        if (method == ConnectionMethod.TUNNEL) {
            context.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE)
        } else {
            null
        }
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                "Set up",
                style = MaterialTheme.typography.labelLargeEmphasized,
                color = MaterialTheme.colorScheme.primary,
            )
            ConnectionProbe.steps(method).forEachIndexed { index, step ->
                StepRow(number = index + 1, step = step)
            }
            if (tailscaleLaunch != null) {
                FilledTonalButton(
                    onClick = { context.startActivity(tailscaleLaunch) },
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Open Tailscale")
                }
            }
        }
    }
}

@Composable
private fun StepRow(number: Int, step: SetupStep) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Surface(
            modifier = Modifier.size(26.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text("$number", style = MaterialTheme.typography.labelLarge)
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(step.text, style = MaterialTheme.typography.bodyMedium)
            step.command?.let { CommandBox(it) }
        }
    }
}

@Composable
private fun CommandBox(command: String) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000)
            copied = false
        }
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                command,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("adb command", command))
                copied = true
            }) {
                Icon(
                    if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = if (copied) "Copied" else "Copy command",
                    tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TestResultCard(state: TestState) {
    if (state is TestState.Idle) {
        Spacer(Modifier.height(0.dp))
        return
    }
    val colors = MaterialTheme.colorScheme
    val ok = state is TestState.Done && state.result == ProbeResult.OK
    val (container, content, accent, onAccent) = when {
        state is TestState.Testing -> listOf(colors.surfaceContainerHigh, colors.onSurface, colors.primary, colors.onPrimary)
        ok -> listOf(colors.tertiaryContainer, colors.onTertiaryContainer, colors.tertiary, colors.onTertiary)
        else -> listOf(colors.errorContainer, colors.onErrorContainer, colors.error, colors.onError)
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (state) {
                is TestState.Testing -> ContainedLoadingIndicator(
                    modifier = Modifier.size(48.dp),
                    containerColor = accent,
                    indicatorColor = onAccent,
                )
                else -> CircularAvatar(
                    icon = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                    size = 48.dp,
                    iconSize = 26.dp,
                    backgroundColor = accent,
                    iconTint = onAccent,
                    shape = if (ok) MaterialShapes.Cookie9Sided.toShape() else MaterialShapes.Circle.toShape(),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                when (state) {
                    is TestState.Testing -> {
                        Text("Checking…", style = MaterialTheme.typography.labelLargeEmphasized)
                        Spacer(Modifier.height(2.dp))
                        Text("${state.host} · port 24800", style = MaterialTheme.typography.bodySmall)
                    }
                    is TestState.Done -> {
                        Text(state.result.title, style = MaterialTheme.typography.labelLargeEmphasized)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            ConnectionProbe.hint(state.method, state.result),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TestState.Idle -> Unit
                }
            }
        }
    }
}
