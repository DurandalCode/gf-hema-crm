import json
from datetime import datetime
from zoneinfo import ZoneInfo

import pytest

from hemacrm.bot import Bot, upcoming
from hemacrm.db import DB
from hemacrm.vk import NetworkError, VKError

TZ = ZoneInfo("Europe/Moscow")
PEER = 2_000_000_001


def ts(day, hour, minute=0):
    return int(datetime(2027, 1, day, hour, minute, tzinfo=TZ).timestamp())


# 14.01.2027 — четверг
START = ts(14, 19)


class FakeVK:
    def __init__(self):
        self.sent, self.edits, self.answers = [], [], []
        self.send_error = self.edit_error = self.name_error = None

    def send(self, peer_id, text, random_id, keyboard=None):
        if self.send_error:
            raise self.send_error
        self.sent.append((text, random_id, keyboard))
        return len(self.sent)

    def edit(self, peer_id, cmid, text, keyboard=None):
        if self.edit_error:
            raise self.edit_error
        self.edits.append((cmid, text, keyboard))

    def answer(self, event, text):
        self.answers.append(text)

    def user_name(self, vk_id):
        if self.name_error:
            raise self.name_error
        return {1: "Вася Пупкин", 2: "Лена Иванова"}[vk_id]


class World:
    def __init__(self):
        self.now = ts(13, 20)
        self.db, self.vk = DB(":memory:"), FakeVK()
        self.db.set("peer_id", PEER)
        self.db.set("price", 500)
        self.db.add_slot(3, "19:00")
        self.bot = Bot(self.db, self.vk, clock=lambda: self.now)

    def press(self, user, go, training=1, peer=PEER, payload=None):
        self.bot.handle(
            {
                "type": "message_event",
                "object": {
                    "user_id": user,
                    "peer_id": peer,
                    "event_id": "e",
                    "payload": payload or {"t": training, "go": go},
                },
            }
        )
        return self.vk.answers[-1]

    def balances(self):
        return {p["name"]: p["balance"] for p in self.db.balances()}


@pytest.fixture
def w():
    world = World()
    world.bot.tick()
    return world


def test_upcoming_window():
    slots = [{"weekday": 3, "time": "19:00"}]
    assert upcoming(slots, TZ, START - 24 * 3600 - 1, 24) == []
    assert upcoming(slots, TZ, START - 24 * 3600, 24) == [START]
    assert upcoming(slots, TZ, START, 24) == []


def test_posts_once(w):
    w.bot.tick()
    w.bot.tick()
    assert len(w.vk.sent) == 1
    text, _, keyboard = w.vk.sent[0]
    assert "четверг 14.01, 19:00" in text
    assert "₽" not in text
    assert keyboard["buttons"][0][0]["action"]["type"] == "callback"


def test_does_nothing_until_configured():
    w = World()
    w.db.set("price", "")
    w.bot.tick()
    assert w.vk.sent == []


def test_vote_and_revote(w):
    assert w.press(1, 1) == "Записал, ждём!"
    assert w.press(1, 1) == "Ты уже в списке"
    w.press(2, 1)
    w.bot.tick()
    assert "Идут (2): Вася Пупкин, Лена Иванова" in w.vk.edits[-1][1]
    assert w.press(1, 0) == "Понял, не идёшь"
    w.bot.tick()
    assert "Идут (1): Лена Иванова\nНе идут (1): Вася Пупкин" in w.vk.edits[-1][1]


def test_charges_only_after_close(w):
    w.press(1, 1)
    w.press(2, 0)
    assert w.balances() == {"Вася Пупкин": 0, "Лена Иванова": 0}
    w.now = START
    w.bot.tick()
    w.bot.tick()
    assert w.balances() == {"Вася Пупкин": -500, "Лена Иванова": 0}
    assert "Запись закрыта" in w.vk.edits[-1][1]
    assert w.vk.edits[-1][2] is None


def test_late_vote_rejected_even_before_tick(w):
    w.press(1, 1)
    w.now = START
    assert w.press(1, 0) == "Запись уже закрыта"
    w.bot.tick()
    assert w.balances()["Вася Пупкин"] == -500


def test_close_before_minutes():
    w = World()
    w.db.set("close_before_minutes", 120)
    w.bot.tick()
    w.now = ts(14, 17)
    assert w.press(1, 1) == "Запись уже закрыта"


def test_prepaid_and_price_change(w):
    w.press(1, 1)
    person = w.db.person_by_vk(1)
    w.db.add_payment(person["id"], 2000)
    w.db.set("price", 700)
    w.now = START
    w.bot.tick()
    assert w.balances()["Вася Пупкин"] == 1500


def test_package_credits_more_than_paid(w):
    w.press(1, 0)
    w.db.add_payment(w.db.person_by_vk(1)["id"], 1800, credited=2000)
    assert w.balances()["Вася Пупкин"] == 2000


def test_fix_attendance_after_close(w):
    w.press(1, 1)
    w.now = START
    w.bot.tick()
    guest = w.db.add_person("Гость без ВК")
    w.db.set_vote(1, guest["id"], True)
    w.db.set_vote(1, w.db.person_by_vk(1)["id"], False)
    assert w.balances() == {"Гость без ВК": -500, "Вася Пупкин": 0}


def test_cancel_refunds_and_is_not_recreated(w):
    w.press(1, 1)
    w.now = START
    w.bot.tick()
    w.db.cancel(1)
    w.bot.tick()
    assert w.balances()["Вася Пупкин"] == 0
    assert "Отменена" in w.vk.edits[-1][1]


def test_cancel_before_start(w):
    w.db.cancel(1)
    w.bot.tick()
    assert len(w.vk.sent) == 1
    assert w.press(1, 1) == "Тренировка отменена"


def test_send_retry_keeps_random_id():
    w = World()
    w.vk.send_error = NetworkError("Timeout")
    w.bot.tick()
    random_id = w.db.training(1)["random_id"]
    w.vk.send_error = None
    w.bot.tick()
    assert [s[1] for s in w.vk.sent] == [random_id]


def test_failed_edit_is_retried(w):
    w.press(1, 1)
    w.vk.edit_error = NetworkError("Timeout")
    w.bot.tick()
    w.vk.edit_error = None
    w.bot.tick()
    assert "Вася" in w.vk.edits[-1][1]


def test_too_old_post_is_replaced(w):
    w.press(1, 1)
    w.vk.edit_error = VKError(909, "too old")
    w.bot.tick()
    w.bot.tick()
    assert len(w.vk.sent) == 2
    assert "Вася" in w.vk.sent[1][0]
    assert w.db.training(1)["cmid"] == 2


def test_old_training_is_not_reposted(w):
    w.now = START + 7 * 24 * 3600 - 25 * 3600
    w.bot.tick()
    w.vk.edit_error = VKError(909, "too old")
    w.db.cancel(1)
    w.bot.tick()
    assert len(w.vk.sent) == 1


def test_change_during_sync_is_not_lost(w):
    w.press(1, 1)
    original = w.vk.edit

    def edit_and_cancel(*args):
        original(*args)
        w.db.cancel(1)

    w.vk.edit = edit_and_cancel
    w.bot.tick()
    w.vk.edit = original
    w.bot.tick()
    assert "Отменена" in w.vk.edits[-1][1]


@pytest.mark.parametrize(
    "payload",
    ["мусор", "[]", {"t": "1", "go": 1}, {"t": 1, "go": 5}, {"t": 99, "go": 1}, {"go": 1}],
)
def test_bad_payload(w, payload):
    w.press(1, 1, payload=payload)
    assert w.db.voters(1, True) == []


def test_foreign_chat_rejected(w):
    assert w.press(1, 1, peer=PEER + 1) == "Не нашёл такую тренировку"


def test_payload_as_string(w):
    assert w.press(1, 1, payload=json.dumps({"t": 1, "go": 1})) == "Записал, ждём!"


def test_vote_survives_unknown_name(w):
    w.vk.name_error = NetworkError("Timeout")
    w.press(1, 1)
    assert w.db.voters(1, True) == ["id1"]
    w.vk.name_error = None
    w.press(1, 1)
    assert w.db.voters(1, True) == ["Вася Пупкин"]
