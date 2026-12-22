package dev.durandal.treni

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch

@Composable
fun PeopleScreen(data: Data, repo: Repo, open: (String) -> Unit) {
    var adding by rememberSaveable { mutableStateOf(false) }
    val people = data.debtorsFirst()
    val debt = -people.sumOf { minOf(it.second, 0L) }
    LazyColumn {
        item {
            Title("Люди", if (debt > 0) "Всего должны ${money(debt)}" else "Долгов нет") {
                IconButton(onClick = { adding = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Добавить человека")
                }
            }
        }
        if (people.isEmpty()) item { Hint("Пока никого. Нажми «+» и добавь тех, кто ходит на трени.") }
        items(people, key = { it.first.id }) { (person, balance) ->
            Line(person.name, onClick = { open(person.id) }) {
                Text(
                    money(balance), color = balanceColor(balance),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (balance < 0) FontWeight.SemiBold else null,
                )
            }
        }
    }
    if (adding) NameDialog("Новый человек", confirm = "Добавить", close = { adding = false }) { repo.addPerson(it) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PersonScreen(
    id: String,
    data: Data,
    repo: Repo,
    snackbar: SnackbarHostState,
    back: () -> Unit,
    openTraining: (String) -> Unit,
) {
    val person = data.activePeople().find { it.id == id }
    if (person == null) {
        Column { Title("Человек удалён", back = back) }
        return
    }
    val balance = data.balances()[id] ?: 0L
    val scope = rememberCoroutineScope()
    var amount by rememberSaveable { mutableStateOf("") }
    var comment by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var lastTap by remember { mutableLongStateOf(0) }

    fun pay(paid: Long, credited: Long = paid, note: String = comment.trim()) {
        // Случайное двойное нажатие не должно стать двумя платежами
        val now = System.currentTimeMillis()
        if (now - lastTap < 1000) return
        lastTap = now
        val payment = repo.pay(id, paid, credited, note)
        amount = ""
        comment = ""
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val text = if (credited < 0) "Списано ${money(-credited)}" else "Зачислено ${money(credited)}"
            val result = snackbar.showSnackbar(text, "Отменить", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) repo.deletePayment(payment)
        }
    }

    LazyColumn {
        item {
            Title(person.name, back = back) {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Ещё")
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem({ Text("Переименовать") }, onClick = { menu = false; renaming = true })
                    DropdownMenuItem({ Text("Удалить") }, onClick = { menu = false; deleting = true })
                }
            }
            Text(
                money(balance), Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold,
                color = balanceColor(balance),
            )
            Text(
                if (balance < 0) "долг" else if (balance > 0) "предоплата" else "в расчёте",
                Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Section("Оплата")
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 2,
            ) {
                val price = data.price ?: 0L
                if (balance < 0) PayButton("Весь долг", -balance, Modifier.weight(1f), main = true) { pay(-balance) }
                if (price > 0 && price != -balance) {
                    PayButton("Одна треня", price, Modifier.weight(1f), main = balance >= 0) { pay(price) }
                }
                data.packages().forEach { p ->
                    PayButton(p.name, p.paid, Modifier.weight(1f)) {
                        pay(p.paid, p.credited, comment.trim().ifEmpty { p.name })
                    }
                }
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                MoneyField(amount, "Другая сумма, ₽") { amount = it }
                TextField(comment, "Комментарий") { comment = it.take(200) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val sum = parseMoney(amount)
                    OutlinedButton({ pay(sum!!) }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = sum != null) {
                        Text("Зачислить")
                    }
                    OutlinedButton({ pay(-sum!!) }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = sum != null) {
                        Text("Списать")
                    }
                }
            }
        }
        val payments = data.paymentsOf(id)
        if (payments.isNotEmpty()) item { Section("Платежи") }
        items(payments, key = { it.id }) { p ->
            val date = LocalDateTime.ofInstant(Instant.ofEpochMilli(p.createdAt), ZoneId.systemDefault())
            val details = listOf(
                p.comment,
                if (p.paid != p.credited) "внесено ${money(p.paid)}" else "",
                if (p.by.isNotEmpty()) "внёс: ${p.by}" else "",
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            Line(date.pretty(), details) {
                Text(money(p.credited), style = MaterialTheme.typography.bodyLarge)
                IconButton(onClick = { removing = p.id }) {
                    Icon(Icons.Default.Clear, contentDescription = "Удалить платёж ${money(p.credited)}")
                }
            }
        }
        val charges = data.charges(id)
        if (charges.isNotEmpty()) item { Section("Трени") }
        items(charges, key = { it.id }) { t ->
            Line(startOf(t.id)?.pretty() ?: t.id, onClick = { openTraining(t.id) }) {
                Text(money(-t.price), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }

    if (renaming) NameDialog("Переименовать", person.name, "Сохранить", { renaming = false }) { repo.renamePerson(id, it) }
    if (deleting) {
        if (balance != 0L) ConfirmDialog(
            "Баланс не нулевой", "Сначала закрой баланс ${money(balance)}, потом удаляй.", "Понятно", { deleting = false },
        ) {} else ConfirmDialog(
            "Удалить ${person.name}?", "Человек пропадёт из списков на всех телефонах.", "Удалить", { deleting = false },
        ) { repo.deletePerson(id); back() }
    }
    removing?.let { paymentId ->
        val payment = payments(data, id, paymentId)
        ConfirmDialog(
            "Удалить платёж?", "${money(payment?.credited ?: 0)} исчезнет из баланса на всех телефонах.",
            "Удалить", { removing = null },
        ) { repo.deletePayment(paymentId) }
    }
}

private fun payments(data: Data, personId: String, id: String) = data.paymentsOf(personId).find { it.id == id }

@Composable
private fun PayButton(label: String, sum: Long, modifier: Modifier, main: Boolean = false, onClick: () -> Unit) {
    val content: @Composable () -> Unit = {
        Text("$label\n${money(sum)}", textAlign = TextAlign.Center)
    }
    if (main) Button(onClick, modifier.heightIn(min = 60.dp)) { content() }
    else OutlinedButton(onClick, modifier.heightIn(min = 60.dp)) { content() }
}
