package dev.durandal.treni

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

/** Строка общей базы. Поля называются так же, как в sheets/Code.gs. */
interface Row {
    val id: String
    val deleted: Boolean
    val updatedAt: Long
}

@Serializable
data class Person(
    override val id: String,
    val name: String,
    override val deleted: Boolean = false,
    val by: String = "",
    override val updatedAt: Long = 0,
) : Row

/** id это местные дата и время начала, поэтому два телефона не создадут дубль. */
@Serializable
data class Training(
    override val id: String,
    val price: Long,
    val cancelled: Boolean = false,
    override val deleted: Boolean = false,
    val by: String = "",
    override val updatedAt: Long = 0,
) : Row

@Serializable
data class Mark(
    override val id: String,
    val trainingId: String,
    val personId: String,
    val present: Boolean,
    override val deleted: Boolean = false,
    val by: String = "",
    override val updatedAt: Long = 0,
) : Row

@Serializable
data class Payment(
    override val id: String,
    val personId: String,
    val paid: Long,
    val credited: Long,
    val comment: String = "",
    val createdAt: Long = 0,
    override val deleted: Boolean = false,
    val by: String = "",
    override val updatedAt: Long = 0,
) : Row

@Serializable
data class Setting(
    override val id: String,
    val value: String = "",
    override val deleted: Boolean = false,
    val by: String = "",
    override val updatedAt: Long = 0,
) : Row

data class Slot(val id: String, val day: DayOfWeek, val time: LocalTime, val since: Long)

data class Package(val id: String, val name: String, val paid: Long, val credited: Long)

const val PRICE = "price"
const val SLOT = "slot:"
const val PACKAGE = "package:"

val SHORT_DAYS = listOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")
private val ID_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

fun trainingId(start: LocalDateTime): String = start.format(ID_FORMAT)

fun markId(trainingId: String, personId: String) = "$trainingId|$personId"

fun startOf(trainingId: String): LocalDateTime? =
    runCatching { LocalDateTime.parse(trainingId, ID_FORMAT) }.getOrNull()

/** Вся база и правила учёта. Списания не хранятся, а считаются из отметок. */
@Serializable
data class Data(
    val people: List<Person> = emptyList(),
    val trainings: List<Training> = emptyList(),
    val marks: List<Mark> = emptyList(),
    val payments: List<Payment> = emptyList(),
    val settings: List<Setting> = emptyList(),
) {
    fun activePeople() = people.filter { !it.deleted }

    fun activeTrainings() = trainings.filter { !it.deleted }.sortedByDescending { it.id }

    fun present(trainingId: String): Set<String> =
        marks.filter { it.trainingId == trainingId && it.present && !it.deleted }
            .mapTo(mutableSetOf()) { it.personId }

    /** Тренировки, за которые человек должен. */
    fun charges(personId: String): List<Training> {
        val attended = marks.filter { it.personId == personId && it.present && !it.deleted }
            .mapTo(mutableSetOf()) { it.trainingId }
        return activeTrainings().filter { !it.cancelled && it.id in attended }
    }

    fun paymentsOf(personId: String) =
        payments.filter { it.personId == personId && !it.deleted }.sortedByDescending { it.createdAt }

    fun balances(): Map<String, Long> {
        val price = trainings.filter { !it.cancelled && !it.deleted }.associate { it.id to it.price }
        val result = mutableMapOf<String, Long>()
        payments.filter { !it.deleted }.forEach { result.merge(it.personId, it.credited, Long::plus) }
        marks.filter { it.present && !it.deleted }.forEach {
            result.merge(it.personId, -(price[it.trainingId] ?: 0L), Long::plus)
        }
        return result
    }

    /** Люди с балансами, должники сверху. */
    fun debtorsFirst(): List<Pair<Person, Long>> {
        val balances = balances()
        return activePeople().map { it to (balances[it.id] ?: 0L) }
            .sortedWith(compareBy({ it.second }, { it.first.name.lowercase() }))
    }

    val price: Long? get() = settings.find { it.id == PRICE && !it.deleted }?.value?.toLongOrNull()

    fun slots(): List<Slot> = settings.filter { it.id.startsWith(SLOT) && !it.deleted }.mapNotNull { s ->
        // «slot:4 19:00»
        val parts = s.id.removePrefix(SLOT).split(" ")
        runCatching {
            Slot(s.id, DayOfWeek.of(parts[0].toInt()), LocalTime.parse(parts[1]), s.updatedAt)
        }.getOrNull()
    }.sortedWith(compareBy({ it.day }, { it.time }))

    fun packages(): List<Package> = settings.filter { it.id.startsWith(PACKAGE) && !it.deleted }.mapNotNull { s ->
        // «4 трени | 1800 | 2000»
        val parts = s.value.split("|").map { it.trim() }
        if (parts.size != 3) return@mapNotNull null
        val paid = parts[1].toLongOrNull() ?: return@mapNotNull null
        val credited = parts[2].toLongOrNull() ?: return@mapNotNull null
        Package(s.id, parts[0], paid, credited)
    }.sortedBy { it.paid }

    /** Прошедшие за неделю тренировки из расписания, которые ещё не отметили. */
    fun pending(now: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): List<String> {
        val known = trainings.filter { !it.deleted }.mapTo(mutableSetOf()) { it.id }
        return slots().flatMap { slot ->
            val since = Instant.ofEpochMilli(slot.since).atZone(zone).toLocalDate()
            (0L..7L).map { now.toLocalDate().minusDays(it) }
                .filter { it.dayOfWeek == slot.day && it >= since }
                .map { it.atTime(slot.time) }
        }
            .filter { it <= now && it > now.minusDays(7) }
            .map(::trainingId)
            .filter { it !in known }
            .sortedDescending()
    }

    /** Кто чаще бывал на последних тренировках, тот выше. */
    fun byAttendance(): List<Person> {
        val recent = activeTrainings().filter { !it.cancelled }.take(6).mapTo(mutableSetOf()) { it.id }
        val visits = marks.filter { it.present && !it.deleted && it.trainingId in recent }
            .groupingBy { it.personId }.eachCount()
        return activePeople().sortedWith(compareBy({ -(visits[it.id] ?: 0) }, { it.name.lowercase() }))
    }
}
