package dev.durandal.treni

import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class Connection(val url: String, val key: String) {
    companion object {
        /** Код из меню таблицы: «адрес#ключ». */
        fun parse(code: String, allowHttp: Boolean = false): Connection? {
            val (url, key) = code.trim().split("#").takeIf { it.size == 2 } ?: return null
            val secure = url.startsWith("https://") || (allowHttp && url.startsWith("http://"))
            return if (secure && url.endsWith("/exec") && key.length >= 32) Connection(url, key) else null
        }
    }
}

/** Всё, что лежит на телефоне. dirty это «таблица/id» ещё не отправленных строк. */
@Serializable
data class Local(
    val data: Data = Data(),
    val dirty: Set<String> = emptySet(),
    val connection: Connection? = null,
    val author: String = "",
    val lastSync: Long = 0,
)

@Serializable
private data class Request(val key: String, val changes: Data)

@Serializable
private data class Response(
    val ok: Boolean,
    val error: String = "",
    val message: String = "",
    val data: Data? = null,
)

sealed interface SyncState {
    data object Idle : SyncState
    data object Running : SyncState
    data class Failed(val message: String, val retry: Boolean) : SyncState
}

/** Соответствие строк и таблиц в одном месте. */
private inline fun Data.mapTables(map: TableMapper): Data = Data(
    people = map.table("people", people) { it.people },
    trainings = map.table("trainings", trainings) { it.trainings },
    marks = map.table("marks", marks) { it.marks },
    payments = map.table("payments", payments) { it.payments },
    settings = map.table("settings", settings) { it.settings },
)

private interface TableMapper {
    fun <R : Row> table(name: String, rows: List<R>, pick: (Data) -> List<R>): List<R>
}

private fun Data.only(keys: Set<String>) = mapTables(object : TableMapper {
    override fun <R : Row> table(name: String, rows: List<R>, pick: (Data) -> List<R>) =
        rows.filter { "$name/${it.id}" in keys }
})

private fun Data.versions(): Map<String, Long> = buildMap {
    mapTables(object : TableMapper {
        override fun <R : Row> table(name: String, rows: List<R>, pick: (Data) -> List<R>): List<R> {
            rows.forEach { put("$name/${it.id}", it.updatedAt) }
            return rows
        }
    })
}

/**
 * Вливает ответ таблицы. Правки, сделанные во время обмена, остаются и уйдут позже.
 * Строка, которой в таблице нет (её удалили руками или таблица новая), отправится заново.
 */
fun Local.applySync(sent: Map<String, Long>, server: Data): Local {
    val local = data.versions()
    val onServer = server.versions()
    val stillDirty = local.keys.filterTo(mutableSetOf()) { key ->
        (key in dirty && sent[key] != local[key]) || key !in onServer
    }
    val merged = data.mapTables(object : TableMapper {
        override fun <R : Row> table(name: String, rows: List<R>, pick: (Data) -> List<R>): List<R> {
            val kept = rows.filter { "$name/${it.id}" in stillDirty }
            val keptIds = kept.mapTo(mutableSetOf()) { it.id }
            return pick(server).filter { it.id !in keptIds } + kept
        }
    })
    return copy(data = merged, dirty = stillDirty)
}

class Repo(
    dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val post: (url: String, body: String) -> String = ::httpPost,
    private val onChange: () -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = File(dir, "data.json")
    private val lock = Any()
    private val syncMutex = Mutex()

    private val _state = MutableStateFlow(load())
    val state: StateFlow<Local> = _state.asStateFlow()

    private val _sync = MutableStateFlow<SyncState>(SyncState.Idle)
    val sync: StateFlow<SyncState> = _sync.asStateFlow()

    private fun load(): Local =
        if (file.exists()) json.decodeFromString(file.readText()) else Local()

    /** Сначала на диск целиком, потом на экран: обрыв не оставит полфайла. */
    private fun update(change: (Local) -> Local) = synchronized(lock) {
        val next = change(_state.value)
        if (next == _state.value) return@synchronized
        val temp = File(file.path + ".tmp")
        temp.outputStream().use {
            it.write(json.encodeToString(next).toByteArray())
            it.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("Не удалось сохранить данные")
        _state.value = next
    }

    private inner class Edit(var local: Local) {
        val now = clock()
        val by = local.author

        fun <R : Row> put(table: String, rows: List<R>, row: R, set: Data.(List<R>) -> Data) {
            local = local.copy(
                data = local.data.set(rows.filter { it.id != row.id } + row),
                dirty = local.dirty + "$table/${row.id}",
            )
        }

        /** Новее прежней версии, даже если часы телефона отстают. */
        fun stamp(old: Row?) = maxOf(now, (old?.updatedAt ?: 0) + 1)

        fun person(id: String, change: (Person) -> Person) {
            val old = local.data.people.find { it.id == id }
            val row = change(old ?: Person(id, "")).copy(by = by, updatedAt = stamp(old))
            put("people", local.data.people, row) { copy(people = it) }
        }

        fun training(id: String, change: (Training) -> Training) {
            val old = local.data.trainings.find { it.id == id }
            val row = change(old ?: Training(id, local.data.price ?: 0)).copy(by = by, updatedAt = stamp(old))
            put("trainings", local.data.trainings, row) { copy(trainings = it) }
        }

        fun mark(trainingId: String, personId: String, present: Boolean) {
            val id = markId(trainingId, personId)
            val old = local.data.marks.find { it.id == id }
            val row = Mark(id, trainingId, personId, present, by = by, updatedAt = stamp(old))
            put("marks", local.data.marks, row) { copy(marks = it) }
        }

        fun payment(id: String, change: (Payment?) -> Payment) {
            val old = local.data.payments.find { it.id == id }
            // by не трогаем при удалении: важно, кто внёс
            val row = change(old).copy(updatedAt = stamp(old))
            put("payments", local.data.payments, row) { copy(payments = it) }
        }

        fun setting(id: String, value: String, deleted: Boolean = false) {
            val old = local.data.settings.find { it.id == id }
            val row = Setting(id, value, deleted, by, stamp(old))
            put("settings", local.data.settings, row) { copy(settings = it) }
        }
    }

    private fun edit(block: Edit.() -> Unit) {
        update { Edit(it).apply(block).local }
        onChange()
    }

    // люди

    fun addPerson(name: String): String {
        val id = UUID.randomUUID().toString()
        edit { person(id) { it.copy(name = name) } }
        return id
    }

    fun renamePerson(id: String, name: String) = edit { person(id) { it.copy(name = name) } }

    fun deletePerson(id: String) = edit { person(id) { it.copy(deleted = true) } }

    // тренировки

    /** Пишет только изменённые отметки, чтобы не затереть правки со второго телефона. */
    fun saveMarks(trainingId: String, changes: Map<String, Boolean>) = edit {
        val known = local.data.trainings.find { it.id == trainingId }
        if (known == null || known.deleted) training(trainingId) { it.copy(deleted = false, cancelled = false) }
        changes.forEach { (personId, present) -> mark(trainingId, personId, present) }
    }

    fun setCancelled(trainingId: String, cancelled: Boolean) =
        edit { training(trainingId) { it.copy(cancelled = cancelled) } }

    // деньги

    fun pay(personId: String, paid: Long, credited: Long = paid, comment: String = ""): String {
        val id = UUID.randomUUID().toString()
        edit { payment(id) { Payment(id, personId, paid, credited, comment, createdAt = now, by = by) } }
        return id
    }

    fun deletePayment(id: String) = edit {
        if (local.data.payments.any { it.id == id }) payment(id) { it!!.copy(deleted = true) }
    }

    // настройки

    fun setPrice(price: Long) = edit { setting(PRICE, price.toString()) }

    fun addSlot(day: Int, time: String) =
        edit { setting("$SLOT$day $time", "${SHORT_DAYS[day - 1]} $time") }

    fun addPackage(name: String, paid: Long, credited: Long) = edit {
        setting("$PACKAGE${UUID.randomUUID()}", "${name.replace("|", "/")} | $paid | $credited")
    }

    fun deleteSetting(id: String) = edit {
        local.data.settings.find { it.id == id }?.let { setting(id, it.value, deleted = true) }
    }

    fun setAuthor(name: String) = update { it.copy(author = name) }

    fun connect(connection: Connection?) {
        update { it.copy(connection = connection, lastSync = 0) }
        _sync.value = SyncState.Idle
        if (connection != null) onChange()
    }

    // обмен

    suspend fun sync(): SyncState = syncMutex.withLock {
        val before = _state.value
        val connection = before.connection ?: return@withLock SyncState.Idle
        _sync.value = SyncState.Running
        val result = try {
            val changes = before.data.only(before.dirty)
            val body = json.encodeToString(Request(connection.key, changes))
            val text = withContext(Dispatchers.IO) { post(connection.url, body) }
            val response = json.decodeFromString<Response>(text)
            if (response.ok && response.data != null) {
                update {
                    // Пока ждали ответа, могли подключить другую таблицу
                    if (it.connection != connection) it
                    else it.applySync(changes.versions(), response.data).copy(lastSync = clock())
                }
                SyncState.Idle
            } else {
                SyncState.Failed(response.message.ifEmpty { "Таблица ответила ошибкой" }, response.error == "busy")
            }
        } catch (e: CancellationException) {
            _sync.value = SyncState.Idle
            throw e
        } catch (e: SerializationException) {
            SyncState.Failed("Таблица ответила непонятно. Проверь, что у веб-приложения доступ «Все»", false)
        } catch (e: IOException) {
            SyncState.Failed("Нет связи с таблицей", true)
        }
        _sync.value = result
        result
    }
}

fun LocalDateTime.pretty(): String =
    "%s %02d.%02d, %02d:%02d".format(SHORT_DAYS[dayOfWeek.value - 1], dayOfMonth, monthValue, hour, minute)
