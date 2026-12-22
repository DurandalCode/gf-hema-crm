package dev.durandal.treni

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

const val MAX_MONEY = 1_000_000L

fun money(value: Long): String {
    val digits = Math.abs(value).toString().reversed().chunked(3).joinToString("\u00A0").reversed()
    return (if (value < 0) "−" else "") + digits + "\u00A0₽"
}

fun parseMoney(text: String): Long? = text.trim().toLongOrNull()?.takeIf { it in 1..MAX_MONEY }

fun cleanName(text: String) = text.trim().replace(Regex("\\s+"), " ").take(60)

@Composable
fun balanceColor(value: Long): Color = when {
    value < 0 -> MaterialTheme.colorScheme.error
    value > 0 -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
fun Title(text: String, subtitle: String? = null, back: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = if (back == null) 16.dp else 4.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null) IconButton(onClick = back) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
        }
        Column(Modifier.weight(1f)) {
            Text(
                text, Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
            )
            if (subtitle != null) Text(
                subtitle, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        actions()
    }
}

@Composable
fun Section(text: String) = Text(
    text, Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp).semantics { heading() },
    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
)

@Composable
fun Hint(text: String) = Text(
    text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
fun Line(
    text: String,
    small: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = 56.dp).padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (!small.isNullOrEmpty()) Text(
                small, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailing()
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
fun MoneyField(value: String, label: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) =
    OutlinedTextField(
        value, { text -> onChange(text.filter(Char::isDigit).take(7)) }, modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )

@Composable
fun TextField(value: String, label: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) =
    OutlinedTextField(
        value, onChange, modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
    )

@Composable
fun NameDialog(title: String, initial: String = "", confirm: String, close: () -> Unit, done: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = { TextField(name, "Имя") { name = it } },
        confirmButton = {
            TextButton(enabled = cleanName(name).isNotEmpty(), onClick = { done(cleanName(name)); close() }) {
                Text(confirm)
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Не надо") } },
    )
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, close: () -> Unit, done: () -> Unit) = AlertDialog(
    onDismissRequest = close,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = { TextButton(onClick = { done(); close() }) { Text(confirm) } },
    dismissButton = { TextButton(onClick = close) { Text("Не надо") } },
)
