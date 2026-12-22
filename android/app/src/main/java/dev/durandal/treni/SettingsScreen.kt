package dev.durandal.treni

import android.app.TimePickerDialog
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@Composable
fun SettingsScreen(local: Local, sync: SyncState, repo: Repo, syncNow: () -> Unit) {
    val data = local.data
    val context = LocalContext.current
    var price by rememberSaveable(data.price) { mutableStateOf(data.price?.toString() ?: "") }
    var packaging by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        Title("Настройки")

        Section("Общая таблица")
        ConnectionBlock(local, sync, repo, syncNow)

        Section("Цена трени")
        Row(
            Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            MoneyField(price, "₽", Modifier.weight(1f)) { price = it }
            val sum = parseMoney(price)
            Button({ repo.setPrice(sum!!) }, Modifier.heightIn(min = 48.dp), enabled = sum != null && sum != data.price) {
                Text("Сохранить")
            }
        }
        Hint("Прошлые трени останутся по старой цене.")

        Section("Расписание")
        data.slots().forEach { slot ->
            val label = "${SHORT_DAYS[slot.day.value - 1]} ${slot.time}"
            Line(label) { Remove("Убрать $label") { repo.deleteSetting(slot.id) } }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            SHORT_DAYS.forEachIndexed { index, day ->
                TextButton({
                    TimePickerDialog(context, { _, hour, minute ->
                        repo.addSlot(index + 1, "%02d:%02d".format(hour, minute))
                    }, 19, 0, true).show()
                }) { Text("+ $day") }
            }
        }

        Section("Пакеты")
        if (data.packages().isEmpty()) Hint("Нужны, только если за несколько трен сразу есть скидка.")
        data.packages().forEach { p ->
            Line(p.name, "платит ${money(p.paid)}, зачисляем ${money(p.credited)}") {
                Remove("Удалить пакет ${p.name}") { repo.deleteSetting(p.id) }
            }
        }
        TextButton({ packaging = true }, Modifier.padding(horizontal = 4.dp)) { Text("Добавить пакет") }
    }
    if (packaging) PackageDialog({ packaging = false }, repo::addPackage)
}

@Composable
private fun ConnectionBlock(local: Local, sync: SyncState, repo: Repo, syncNow: () -> Unit) {
    var author by rememberSaveable { mutableStateOf(local.author) }
    var code by rememberSaveable { mutableStateOf("") }
    var disconnecting by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        if (local.connection == null) {
            Text("Возьми код в таблице: меню «Трени» → «Получить код подключения».")
            TextField(author, "Твоё имя, его увидят в истории") { author = it.take(60) }
            OutlinedTextField(
                code, { code = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Код подключения") }, maxLines = 4,
            )
            val connection = Connection.parse(code, allowHttp = BuildConfig.DEBUG)
            if (code.isNotEmpty() && connection == null) Text("Код неполный. Скопируй его целиком, вместе с частью после #.")
            Button(
                { repo.setAuthor(cleanName(author)); repo.connect(connection); code = ""; syncNow() },
                Modifier.heightIn(min = 48.dp),
                enabled = connection != null && cleanName(author).isNotEmpty(),
            ) { Text("Подключить") }
        } else {
            Text("Подключено, ты: ${local.author}")
            Text(
                when {
                    sync is SyncState.Running -> "Синхронизирую…"
                    sync is SyncState.Failed -> sync.message
                    local.lastSync == 0L -> "Ещё не синхронизировано"
                    else -> "Синхронизировано " + LocalDateTime
                        .ofInstant(Instant.ofEpochMilli(local.lastSync), ZoneId.systemDefault()).pretty()
                } + if (local.dirty.isEmpty()) "" else ". Не отправлено: ${local.dirty.size}",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(syncNow, Modifier.heightIn(min = 48.dp), enabled = sync !is SyncState.Running) {
                    Text("Обновить")
                }
                TextButton({ disconnecting = true }, Modifier.heightIn(min = 48.dp)) { Text("Отключить") }
            }
        }
    }
    if (disconnecting) ConfirmDialog(
        "Отключить таблицу?",
        "Данные останутся на телефоне. Если потом подключить другую таблицу, они уйдут в неё.",
        "Отключить", { disconnecting = false },
    ) { repo.connect(null) }
}

@Composable
private fun Remove(label: String, onClick: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    IconButton({ asking = true }) { Icon(Icons.Default.Clear, contentDescription = label) }
    if (asking) ConfirmDialog("$label?", "Пропадёт на всех телефонах.", "Да", { asking = false }, onClick)
}

@Composable
private fun PackageDialog(close: () -> Unit, done: (String, Long, Long) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var paid by rememberSaveable { mutableStateOf("") }
    var credited by rememberSaveable { mutableStateOf("") }
    val paidSum = parseMoney(paid)
    val creditedSum = parseMoney(credited)
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Новый пакет") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextField(name, "Название, например «4 трени»") { name = it.take(60) }
                MoneyField(paid, "Платит, ₽") { paid = it }
                MoneyField(credited, "Зачислить на баланс, ₽") { credited = it }
            }
        },
        confirmButton = {
            TextButton(
                { done(cleanName(name), paidSum!!, creditedSum!!); close() },
                enabled = cleanName(name).isNotEmpty() && paidSum != null && creditedSum != null,
            ) { Text("Добавить") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Не надо") } },
    )
}
