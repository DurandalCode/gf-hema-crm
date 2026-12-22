package dev.durandal.treni

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

@Composable
fun TrainingsScreen(data: Data, repo: Repo, open: (String) -> Unit) {
    val context = LocalContext.current
    val pending = data.pending(LocalDateTime.now())
    var skipping by rememberSaveable { mutableStateOf<String?>(null) }

    fun pickDate() {
        val today = LocalDate.now()
        DatePickerDialog(context, { _, year, month, day ->
            val date = LocalDate.of(year, month + 1, day)
            val time = data.slots().find { it.day == date.dayOfWeek }?.time ?: LocalTime.of(19, 0)
            TimePickerDialog(context, { _, hour, minute ->
                open(trainingId(date.atTime(hour, minute)))
            }, time.hour, time.minute, true).show()
        }, today.year, today.monthValue - 1, today.dayOfMonth).show()
    }

    LazyColumn {
        item {
            Title("Трени") {
                IconButton(onClick = ::pickDate) { Icon(Icons.Default.Add, contentDescription = "Добавить треню") }
            }
        }
        items(pending, key = { "pending$it" }) { id ->
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                    Text(
                        startOf(id)?.pretty() ?: id, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text("Ещё не отмечено, кто был")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ open(id) }, Modifier.heightIn(min = 48.dp)) { Text("Отметить") }
                        TextButton({ skipping = id }, Modifier.heightIn(min = 48.dp)) { Text("Трени не было") }
                    }
                }
            }
        }
        val trainings = data.activeTrainings()
        if (trainings.isEmpty() && pending.isEmpty()) item {
            Hint("Пока пусто. Задай расписание в настройках или добавь треню кнопкой «+».")
        }
        items(trainings, key = { it.id }) { t ->
            Line(
                startOf(t.id)?.pretty() ?: t.id,
                if (t.cancelled) "не было" else null,
                onClick = { open(t.id) },
            ) {
                if (!t.cancelled) Text("${data.present(t.id).size} чел.", style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    skipping?.let { id ->
        ConfirmDialog("Трени не было?", "Ни с кого ничего не спишется.", "Не было", { skipping = null }) {
            repo.setCancelled(id, true)
        }
    }
}

@Composable
fun TrainingScreen(id: String, data: Data, repo: Repo, back: () -> Unit) {
    val training = data.trainings.find { it.id == id && !it.deleted }
    val saved = data.present(id)
    // Только то, что поменял ты: правки со второго телефона видны сразу и не затираются
    var changes by rememberSaveable(id) { mutableStateOf(HashMap<String, Boolean>()) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    var cancelling by rememberSaveable { mutableStateOf(false) }
    // Порядок замораживаем, чтобы строки не прыгали под пальцем
    val order = remember(id, data.people) { data.byAttendance() }
    val price = training?.price ?: data.price
    val real = changes.filter { (person, present) -> present != (person in saved) }
    val count = order.count { changes[it.id] ?: (it.id in saved) }
    val tryBack = { if (real.isEmpty()) back() else leaving = true }

    BackHandler(onBack = tryBack)
    Column {
        Title(
            startOf(id)?.pretty() ?: id,
            when {
                training?.cancelled == true -> "трени не было, списаний нет"
                price == null -> "цена не задана, поставь её в настройках"
                else -> "по ${money(price)} с человека"
            },
            back = tryBack,
        )
        if (training?.cancelled == true) {
            Button({ repo.setCancelled(id, false) }, Modifier.padding(16.dp).heightIn(min = 48.dp)) {
                Text("Всё-таки была")
            }
            return@Column
        }
        LazyColumn(Modifier.weight(1f)) {
            items(order, key = { it.id }) { person ->
                val checked = changes[person.id] ?: (person.id in saved)
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(checked, role = Role.Checkbox) {
                            changes = HashMap(changes).apply { put(person.id, it) }
                        }
                        .heightIn(min = 56.dp).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked, onCheckedChange = null)
                    Text(person.name, style = MaterialTheme.typography.bodyLarge)
                }
            }
            item {
                TextButton({ adding = true }, Modifier.padding(horizontal = 4.dp).heightIn(min = 48.dp)) {
                    Text("Добавить человека")
                }
                if (training != null) TextButton(
                    { cancelling = true }, Modifier.padding(horizontal = 4.dp).heightIn(min = 48.dp),
                ) { Text("Трени не было", color = MaterialTheme.colorScheme.error) }
            }
        }
        Button(
            { repo.saveMarks(id, real); back() },
            Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 56.dp),
            enabled = price != null && (training == null && count > 0 || real.isNotEmpty()),
        ) { Text("Сохранить · $count чел.", style = MaterialTheme.typography.titleMedium) }
    }
    if (adding) NameDialog("Новый человек", confirm = "Добавить", close = { adding = false }) {
        val person = repo.addPerson(it)
        changes = HashMap(changes).apply { put(person, true) }
    }
    if (leaving) ConfirmDialog("Выйти без сохранения?", "Отметки не сохранятся.", "Выйти", { leaving = false }, back)
    if (cancelling) ConfirmDialog(
        "Трени не было?", "Списания за неё вернутся всем. Отметки останутся.", "Не было", { cancelling = false },
    ) { changes = HashMap(); repo.setCancelled(id, true) }
}
