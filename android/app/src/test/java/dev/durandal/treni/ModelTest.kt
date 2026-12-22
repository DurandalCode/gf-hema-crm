package dev.durandal.treni

import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelTest {
    private val a = "2026-12-15T19:30"
    private val b = "2026-12-17T19:00"

    private fun mark(t: String, p: String, present: Boolean = true) = Mark(markId(t, p), t, p, present)

    @Test
    fun balanceIsPaymentsMinusAttended() {
        val data = Data(
            trainings = listOf(Training(a, 500), Training(b, 700)),
            marks = listOf(mark(a, "p"), mark(b, "p"), mark(a, "q", present = false)),
            payments = listOf(Payment("1", "p", 1800, 2000), Payment("2", "p", 9, 9, deleted = true)),
        )
        assertEquals(800L, data.balances()["p"])
        assertNull(data.balances()["q"])
        assertEquals(listOf(b, a), data.charges("p").map { it.id })
    }

    @Test
    fun debtorsGoFirstAndPeopleWithoutHistoryAreFine() {
        val data = Data(
            people = listOf(Person("1", "Богач"), Person("2", "Новичок"), Person("3", "Должник"), Person("4", "Аня")),
            trainings = listOf(Training(a, 500)),
            marks = listOf(mark(a, "3")),
            payments = listOf(Payment("x", "1", 100, 100)),
        )
        assertEquals(
            listOf("Должник" to -500L, "Аня" to 0L, "Новичок" to 0L, "Богач" to 100L),
            data.debtorsFirst().map { it.first.name to it.second },
        )
    }

    @Test
    fun cancelledTrainingIsFree() {
        val data = Data(trainings = listOf(Training(a, 500, cancelled = true)), marks = listOf(mark(a, "p")))
        assertEquals(0L, data.balances()["p"])
        assertEquals(emptyList<Training>(), data.charges("p"))
    }

    @Test
    fun pendingShowsOnlyPastUnmarked() {
        val slots = listOf(Setting("slot:2 19:30"), Setting("slot:4 19:00"), Setting("slot:мусор"))
        val now = LocalDateTime.parse("2026-12-17T19:00")
        assertEquals(listOf(b, a), Data(settings = slots).pending(now, ZoneOffset.UTC))
        assertEquals(listOf(a), Data(settings = slots).pending(now.minusMinutes(1), ZoneOffset.UTC).filter { it >= a })
        assertEquals(listOf(b), Data(settings = slots, trainings = listOf(Training(a, 1))).pending(now, ZoneOffset.UTC))
    }

    @Test
    fun newSlotDoesNotAskAboutThePast() {
        val since = LocalDateTime.parse("2026-12-16T10:00").toInstant(ZoneOffset.UTC).toEpochMilli()
        val data = Data(settings = listOf(Setting("slot:2 19:30", updatedAt = since)))
        assertEquals(emptyList<String>(), data.pending(LocalDateTime.parse("2026-12-17T20:00"), ZoneOffset.UTC))
    }

    @Test
    fun regularsComeFirst() {
        val data = Data(
            people = listOf(Person("1", "Аня"), Person("2", "Яша"), Person("3", "Удалён", deleted = true)),
            trainings = listOf(Training(a, 1)),
            marks = listOf(mark(a, "2"), mark(a, "3")),
        )
        assertEquals(listOf("Яша", "Аня"), data.byAttendance().map { it.name })
    }

    @Test
    fun packagesSurviveManualGarbage() {
        val data = Data(settings = listOf(Setting("package:1", "4 трени | 1800 | 2000"), Setting("package:2", "ой")))
        assertEquals(listOf(Package("package:1", "4 трени", 1800, 2000)), data.packages())
    }

    @Test
    fun connectionCode() {
        val key = "a".repeat(64)
        assertEquals(key, Connection.parse(" https://script.google.com/x/exec#$key\n")?.key)
        assertNull(Connection.parse("http://script.google.com/x/exec#$key"))
        assertNull(Connection.parse("https://script.google.com/x/dev#$key"))
        assertNull(Connection.parse("https://script.google.com/x/exec"))
    }
}
