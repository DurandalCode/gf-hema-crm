"""Хранилище и правила учёта.

Списания нигде не хранятся: баланс = все зачисления минус цена каждой закрытой
тренировки, где человек отмечен как «иду». Поэтому правка списка или отмена
тренировки пересчитывает долги сама, и списать дважды невозможно.
Деньги в целых рублях, время в unix-секундах.
"""

import random
import sqlite3
import time
from contextlib import contextmanager
from pathlib import Path

OPEN, CLOSED, CANCELLED = "open", "closed", "cancelled"

DEFAULTS = {
    "peer_id": "",  # беседа, куда бот постит
    "price": "",  # цена тренировки, ₽
    "timezone": "Europe/Moscow",
    "open_before_hours": "24",  # за сколько до начала постить
    "close_before_minutes": "0",  # за сколько до начала закрывать запись
}

SCHEMA = """
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS schedule (
    id INTEGER PRIMARY KEY,
    weekday INTEGER NOT NULL CHECK (weekday BETWEEN 0 AND 6),
    time TEXT NOT NULL,
    UNIQUE (weekday, time)
);
CREATE TABLE IF NOT EXISTS people (
    id INTEGER PRIMARY KEY,
    vk_id INTEGER UNIQUE,
    name TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS trainings (
    id INTEGER PRIMARY KEY,
    starts_at INTEGER NOT NULL UNIQUE,
    closes_at INTEGER NOT NULL,
    price INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'open'
        CHECK (status IN ('open', 'closed', 'cancelled')),
    peer_id INTEGER NOT NULL,
    cmid INTEGER,
    random_id INTEGER NOT NULL,
    -- пост в беседе отстаёт от базы, пока rev != synced_rev
    rev INTEGER NOT NULL DEFAULT 1,
    synced_rev INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS votes (
    training_id INTEGER NOT NULL REFERENCES trainings (id),
    person_id INTEGER NOT NULL REFERENCES people (id),
    going INTEGER NOT NULL CHECK (going IN (0, 1)),
    voted_at INTEGER NOT NULL,
    PRIMARY KEY (training_id, person_id)
);
CREATE TABLE IF NOT EXISTS payments (
    id INTEGER PRIMARY KEY,
    person_id INTEGER NOT NULL REFERENCES people (id),
    paid INTEGER NOT NULL,      -- сколько дал
    credited INTEGER NOT NULL,  -- сколько зачислено (с пакетом больше, чем дал)
    comment TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS packages (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    paid INTEGER NOT NULL CHECK (paid > 0),
    credited INTEGER NOT NULL CHECK (credited > 0)
);
"""


def new_random_id():
    return random.randint(1, 2**31 - 1)


class DB:
    def __init__(self, path):
        if str(path) != ":memory:":
            Path(path).parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(path, timeout=10, isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode = WAL")
        self.conn.execute("PRAGMA foreign_keys = ON")
        self.conn.executescript(SCHEMA)
        self._migrate()

    def _migrate(self):
        columns = {r["name"] for r in self._all("PRAGMA table_info(payments)")}
        if "nonce" not in columns:
            self.conn.execute("ALTER TABLE payments ADD COLUMN nonce TEXT")
        self.conn.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS payments_nonce ON payments (nonce)"
        )

    def close(self):
        self.conn.close()

    @contextmanager
    def tx(self):
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            yield
        except BaseException:
            self.conn.execute("ROLLBACK")
            raise
        self.conn.execute("COMMIT")

    def _one(self, sql, *args):
        return self.conn.execute(sql, args).fetchone()

    def _all(self, sql, *args):
        return self.conn.execute(sql, args).fetchall()

    # настройки и расписание

    def get(self, key):
        row = self._one("SELECT value FROM settings WHERE key = ?", key)
        return row["value"] if row else DEFAULTS.get(key, "")

    def set(self, key, value):
        self.conn.execute(
            "INSERT INTO settings VALUES (?, ?) "
            "ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            (key, str(value)),
        )

    def schedule(self):
        return self._all("SELECT * FROM schedule ORDER BY weekday, time")

    def add_slot(self, weekday, hhmm):
        self.conn.execute(
            "INSERT OR IGNORE INTO schedule (weekday, time) VALUES (?, ?)",
            (weekday, hhmm),
        )

    def remove_slot(self, slot_id):
        cur = self.conn.execute("DELETE FROM schedule WHERE id = ?", (slot_id,))
        return cur.rowcount > 0

    # люди

    def person(self, person_id):
        return self._one("SELECT * FROM people WHERE id = ?", person_id)

    def person_by_vk(self, vk_id):
        return self._one("SELECT * FROM people WHERE vk_id = ?", vk_id)

    def save_vk_person(self, vk_id, name):
        self.conn.execute(
            "INSERT INTO people (vk_id, name) VALUES (?, ?) "
            "ON CONFLICT (vk_id) DO UPDATE SET name = excluded.name",
            (vk_id, name),
        )
        return self.person_by_vk(vk_id)

    def add_person(self, name):
        """Человек без ВК."""
        cur = self.conn.execute("INSERT INTO people (name) VALUES (?)", (name,))
        return self.person(cur.lastrowid)

    def rename_person(self, person_id, name):
        self.conn.execute("UPDATE people SET name = ? WHERE id = ?", (name, person_id))

    # тренировки

    def training(self, training_id):
        return self._one("SELECT * FROM trainings WHERE id = ?", training_id)

    def trainings(self, limit=10):
        return self._all(
            "SELECT * FROM trainings ORDER BY starts_at DESC LIMIT ?", limit
        )

    def create_training(self, starts_at, closes_at, price, peer_id):
        """Создаёт тренировку, если на это время её ещё нет (даже отменённой)."""
        cur = self.conn.execute(
            "INSERT OR IGNORE INTO trainings "
            "(starts_at, closes_at, price, peer_id, random_id) VALUES (?, ?, ?, ?, ?)",
            (starts_at, closes_at, price, peer_id, new_random_id()),
        )
        return cur.rowcount > 0

    def close_due(self, now):
        self.conn.execute(
            "UPDATE trainings SET status = 'closed', rev = rev + 1 "
            "WHERE status = 'open' AND closes_at <= ?",
            (now,),
        )

    def cancel(self, training_id):
        cur = self.conn.execute(
            "UPDATE trainings SET status = 'cancelled', rev = rev + 1 "
            "WHERE id = ? AND status != 'cancelled'",
            (training_id,),
        )
        return cur.rowcount > 0

    def restore(self, training_id, now):
        """Возвращает отменённую тренировку."""
        self.conn.execute(
            "UPDATE trainings SET rev = rev + 1, "
            "status = CASE WHEN closes_at <= ? THEN 'closed' ELSE 'open' END "
            "WHERE id = ? AND status = 'cancelled'",
            (now, training_id),
        )

    def unsynced_trainings(self):
        return self._all(
            "SELECT * FROM trainings WHERE rev != synced_rev ORDER BY starts_at"
        )

    def mark_synced(self, training_id, rev):
        self.conn.execute(
            "UPDATE trainings SET synced_rev = ? WHERE id = ?", (rev, training_id)
        )

    def set_post(self, training_id, cmid):
        self.conn.execute(
            "UPDATE trainings SET cmid = ? WHERE id = ?", (cmid, training_id)
        )

    # голоса

    def set_vote(self, training_id, person_id, going, now=None):
        """Записывает голос. False, если он уже был таким."""
        now = int(time.time()) if now is None else now
        with self.tx():
            old = self._one(
                "SELECT going FROM votes WHERE training_id = ? AND person_id = ?",
                training_id,
                person_id,
            )
            if old and bool(old["going"]) == going:
                return False
            self.conn.execute(
                "INSERT INTO votes VALUES (?, ?, ?, ?) "
                "ON CONFLICT (training_id, person_id) DO UPDATE "
                "SET going = excluded.going, voted_at = excluded.voted_at",
                (training_id, person_id, int(going), now),
            )
            self.conn.execute(
                "UPDATE trainings SET rev = rev + 1 WHERE id = ?", (training_id,)
            )
        return True

    def voters(self, training_id, going):
        rows = self._all(
            "SELECT p.name FROM votes v JOIN people p ON p.id = v.person_id "
            "WHERE v.training_id = ? AND v.going = ? ORDER BY v.voted_at, v.rowid",
            training_id,
            int(going),
        )
        return [r["name"] for r in rows]

    def roster(self, training_id):
        """Все люди с отметкой на тренировке: going = 1, 0 или None."""
        return self._all(
            "SELECT p.id, p.name, v.going FROM people p "
            "LEFT JOIN votes v ON v.person_id = p.id AND v.training_id = ? "
            "ORDER BY p.name",
            training_id,
        )

    # деньги

    def add_payment(self, person_id, paid, credited=None, comment="", nonce=None):
        """Записывает платёж. Повтор с тем же nonce (двойное нажатие) не пройдёт."""
        self.conn.execute(
            "INSERT INTO payments "
            "(person_id, paid, credited, comment, created_at, nonce) "
            "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (nonce) DO NOTHING",
            (
                person_id,
                paid,
                paid if credited is None else credited,
                comment,
                int(time.time()),
                nonce,
            ),
        )

    def delete_payment(self, person_id, payment_id):
        self.conn.execute(
            "DELETE FROM payments WHERE id = ? AND person_id = ?",
            (payment_id, person_id),
        )

    def payments(self, person_id):
        return self._all(
            "SELECT * FROM payments WHERE person_id = ? ORDER BY created_at DESC, id DESC",
            person_id,
        )

    def charges(self, person_id):
        return self._all(
            "SELECT t.* FROM trainings t JOIN votes v ON v.training_id = t.id "
            "WHERE v.person_id = ? AND v.going = 1 AND t.status = 'closed' "
            "ORDER BY t.starts_at DESC",
            person_id,
        )

    def packages(self):
        return self._all("SELECT * FROM packages ORDER BY paid")

    def package(self, package_id):
        return self._one("SELECT * FROM packages WHERE id = ?", package_id)

    def add_package(self, name, paid, credited):
        self.conn.execute(
            "INSERT INTO packages (name, paid, credited) VALUES (?, ?, ?)",
            (name, paid, credited),
        )

    def remove_package(self, package_id):
        self.conn.execute("DELETE FROM packages WHERE id = ?", (package_id,))

    def balances(self):
        """Все люди с балансом, должники сверху."""
        return self._all(
            """
            SELECT p.id, p.name, p.vk_id,
                   COALESCE((SELECT SUM(credited) FROM payments
                             WHERE person_id = p.id), 0)
                 - COALESCE((SELECT SUM(t.price) FROM votes v
                             JOIN trainings t ON t.id = v.training_id
                             WHERE v.person_id = p.id AND v.going = 1
                               AND t.status = 'closed'), 0) AS balance
            FROM people p
            ORDER BY balance, p.name
            """
        )
