package dev.durandal.treni

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Два телефона против настоящего Code.gs на поддельной таблице. Нужен node. */
class SyncTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var server: Process
    private lateinit var output: BufferedReader
    private lateinit var connection: Connection
    private val t = "2026-12-17T19:00"

    private inner class Phone(name: String) {
        var online = true
        var clock = System.currentTimeMillis()
        var duringPost: () -> Unit = {}
        val dir: File = folder.newFolder(name)
        val repo = open()

        fun open() = Repo(dir, clock = { clock }, post = { url, body ->
            if (!online) throw IOException()
            httpPost(url, body).also { duringPost() }
        })

        init {
            repo.setAuthor(name)
            repo.connect(connection)
        }

        fun sync() = runBlocking { repo.sync() }
        val data get() = repo.state.value.data
        val dirty get() = repo.state.value.dirty
        fun balance(id: String) = data.balances()[id] ?: 0
    }

    @Before
    fun start() {
        server = ProcessBuilder("node", "../../sheets/test/server.mjs")
            .apply { environment()["PORT"] = "8791" }.redirectErrorStream(true).start()
        output = server.inputStream.bufferedReader()
        val code = output.readLine().replace("10.0.2.2", "127.0.0.1")
        connection = Connection.parse(code, allowHttp = true) ?: error(code)
    }

    @After
    fun stop() {
        server.destroy()
        server.waitFor(5, TimeUnit.SECONDS)
    }

    @Test
    fun offlineWorkOfBothPhonesMeets() {
        val a = Phone("А")
        val b = Phone("Б")
        a.repo.setPrice(500)
        val vasya = a.repo.addPerson("Вася")
        a.sync()
        b.sync()
        assertEquals("Вася", b.data.people.single().name)

        a.online = false
        b.online = false
        a.repo.saveMarks(t, mapOf(vasya to true))
        b.repo.saveMarks(t, mapOf(vasya to true))
        a.repo.pay(vasya, 300)
        b.repo.pay(vasya, 1000)
        assertTrue((a.sync() as SyncState.Failed).retry)
        assertEquals(3, a.dirty.size)

        a.online = true
        b.online = true
        a.sync()
        b.sync()
        a.sync()
        assertEquals(1, a.data.trainings.size)
        assertEquals(800L, a.balance(vasya))
        assertEquals(800L, b.balance(vasya))
        assertEquals(setOf("А", "Б"), a.data.payments.map { it.by }.toSet())
        assertEquals(emptySet<String>(), a.dirty + b.dirty)
    }

    @Test
    fun editDuringSyncIsKept() {
        val a = Phone("А")
        val id = a.repo.addPerson("Вася")
        a.duringPost = { a.duringPost = {}; a.repo.renamePerson(id, "Василий") }
        a.sync()
        assertEquals("Василий", a.data.people.single().name)
        assertEquals(1, a.dirty.size)
        a.sync()
        assertEquals("Василий", a.data.people.single().name)
        assertEquals(0, a.dirty.size)
    }

    @Test
    fun slowClockStillWins() {
        val a = Phone("А")
        val b = Phone("Б")
        val id = a.repo.addPerson("Вася")
        a.sync()
        b.sync()
        b.clock -= 3_600_000
        b.repo.renamePerson(id, "Василий")
        b.sync()
        a.sync()
        assertEquals("Василий", a.data.people.single().name)
    }

    @Test
    fun differentMarksOfOneTrainingAreMerged() {
        val a = Phone("А")
        val b = Phone("Б")
        val x = a.repo.addPerson("Икс")
        val y = a.repo.addPerson("Игрек")
        a.sync()
        b.sync()
        a.repo.saveMarks(t, mapOf(x to true))
        b.repo.saveMarks(t, mapOf(y to true))
        a.sync()
        b.sync()
        a.sync()
        assertEquals(setOf(x, y), a.data.present(t))
        assertEquals(setOf(x, y), b.data.present(t))
    }

    @Test
    fun survivesRestartAndNewTable() {
        val a = Phone("А")
        a.repo.addPerson("Вася")
        a.sync()
        val reopened = a.open()
        assertEquals(a.repo.state.value, reopened.state.value)

        // Пустая таблица получает всё, что есть на телефоне
        val fresh = a.repo.state.value.applySync(emptyMap(), Data())
        assertEquals("Вася", fresh.data.people.single().name)
        assertEquals(1, fresh.dirty.size)
    }

    @Test
    fun wrongKeyKeepsData() {
        val a = Phone("А")
        a.repo.connect(connection.copy(key = "b".repeat(64)))
        a.repo.addPerson("Вася")
        val result = a.sync() as SyncState.Failed
        assertEquals(false, result.retry)
        assertEquals(1, a.dirty.size)
    }
}
