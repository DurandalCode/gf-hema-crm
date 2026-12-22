"""Бот: постит тренировки, принимает голоса, закрывает запись."""

import json
import logging
import math
import time
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

from .db import CANCELLED, CLOSED, OPEN, new_random_id
from .vk import AUTH_FAILED, NOT_EDITABLE, NetworkError, VKError

log = logging.getLogger("hemacrm")

DAYS = ["понедельник", "вторник", "среда", "четверг", "пятница", "суббота", "воскресенье"]
CHAT_PEER = 2_000_000_000
# Старые посты после правок задним числом заново в беседу не шлём
REPOST_WINDOW = 3 * 3600


def upcoming(schedule, tz, now, horizon_hours):
    """Времена начала тренировок от now на horizon_hours вперёд."""
    today = datetime.fromtimestamp(now, tz).date()
    result = []
    for offset in range(math.ceil(horizon_hours / 24) + 1):
        day = today + timedelta(days=offset)
        for slot in schedule:
            if slot["weekday"] != day.weekday():
                continue
            clock = datetime.strptime(slot["time"], "%H:%M").time()
            start = int(datetime.combine(day, clock, tz).timestamp())
            if now < start <= now + horizon_hours * 3600:
                result.append(start)
    return sorted(result)


def keyboard(training_id):
    def button(label, going, color):
        return {
            "action": {
                "type": "callback",
                "label": label,
                "payload": json.dumps({"t": training_id, "go": going}),
            },
            "color": color,
        }

    return {
        "inline": True,
        "buttons": [[button("Иду", 1, "positive"), button("Не иду", 0, "secondary")]],
    }


def render(training, going, not_going, tz):
    start = datetime.fromtimestamp(training["starts_at"], tz)
    title = f"⚔️ Тренировка: {DAYS[start.weekday()]} {start:%d.%m}, {start:%H:%M}"
    if training["status"] == CANCELLED:
        return f"{title}\n\n❌ Отменена"
    lines = [title, "", f"Идут ({len(going)}): {', '.join(going) or 'пока никого'}"]
    if not_going:
        lines.append(f"Не идут ({len(not_going)}): {', '.join(not_going)}")
    lines.append("")
    if training["status"] == CLOSED:
        lines.append("🔒 Запись закрыта")
    else:
        closes = datetime.fromtimestamp(training["closes_at"], tz)
        lines.append(f"Передумать можно до {closes:%H:%M} {closes:%d.%m}")
    return "\n".join(lines)


class Bot:
    def __init__(self, db, vk, clock=time.time):
        self.db = db
        self.vk = vk
        self.now = lambda: int(clock())

    @property
    def tz(self):
        return ZoneInfo(self.db.get("timezone"))

    # расписание

    def tick(self):
        self.db.close_due(self.now())
        self.create_due()
        self.sync_posts()

    def create_due(self):
        peer_id, price = self.db.get("peer_id"), self.db.get("price")
        if not peer_id or not price:
            return
        now = self.now()
        close_before = int(self.db.get("close_before_minutes")) * 60
        horizon = int(self.db.get("open_before_hours"))
        for start in upcoming(self.db.schedule(), self.tz, now, horizon):
            if start - close_before > now:
                self.db.create_training(
                    start, start - close_before, int(price), int(peer_id)
                )

    def sync_posts(self):
        """Приводит посты в беседе к тому, что в базе. Сбой повторится на след. круге."""
        for training in self.db.unsynced_trainings():
            try:
                self.sync_post(training)
            except VKError as e:
                if e.code == AUTH_FAILED:
                    raise
                log.warning("Пост тренировки %s не обновлён: %s", training["id"], e)
            except NetworkError as e:
                log.warning("Пост тренировки %s не обновлён: %s", training["id"], e)

    def sync_post(self, t):
        # Не успели запостить до отмены или закрытия: постить уже нечего
        if t["cmid"] is None and t["status"] != OPEN:
            self.db.mark_synced(t["id"], t["rev"])
            return
        text = render(
            t, self.db.voters(t["id"], True), self.db.voters(t["id"], False), self.tz
        )
        kb = keyboard(t["id"]) if t["status"] == OPEN else None
        if t["cmid"] is None:
            # random_id из базы: повтор после сбоя не создаст второй пост
            self.db.set_post(t["id"], self.vk.send(t["peer_id"], text, t["random_id"], kb))
        else:
            try:
                self.vk.edit(t["peer_id"], t["cmid"], text, kb)
            except VKError as e:
                if e.code not in NOT_EDITABLE:
                    raise
                if self.now() < t["starts_at"] + REPOST_WINDOW:
                    cmid = self.vk.send(t["peer_id"], text, new_random_id(), kb)
                    self.db.set_post(t["id"], cmid)
        self.db.mark_synced(t["id"], t["rev"])

    # события

    def handle(self, update):
        if update["type"] == "message_event":
            self.on_button(update["object"])
        elif update["type"] == "message_new":
            self.on_message(update["object"]["message"])

    def on_message(self, message):
        if message["peer_id"] > CHAT_PEER and "/id" in message.get("text", ""):
            self.vk.send(
                message["peer_id"],
                f"ID этой беседы: {message['peer_id']}",
                new_random_id(),
            )

    def on_button(self, event):
        reply = self.vote(event)
        try:
            self.vk.answer(event, reply)
        except (VKError, NetworkError) as e:
            # Голос уже записан, не дошла только подсказка
            log.warning("Не показали подсказку: %s", e)

    def vote(self, event):
        payload = event.get("payload")
        if isinstance(payload, str):
            try:
                payload = json.loads(payload)
            except ValueError:
                payload = None
        # Содержимое кнопки можно подделать, поэтому не доверяем ему
        if (
            not isinstance(payload, dict)
            or type(payload.get("t")) is not int
            or payload.get("go") not in (0, 1)
        ):
            return "Не понял кнопку"
        training = self.db.training(payload["t"])
        if not training or training["peer_id"] != event["peer_id"]:
            return "Не нашёл такую тренировку"
        if training["status"] == CANCELLED:
            return "Тренировка отменена"
        if training["status"] == CLOSED or self.now() >= training["closes_at"]:
            return "Запись уже закрыта"
        going = bool(payload["go"])
        person = self.ensure_person(event["user_id"])
        changed = self.db.set_vote(training["id"], person["id"], going, self.now())
        if going:
            return "Записал, ждём!" if changed else "Ты уже в списке"
        return "Понял, не идёшь" if changed else "Уже отмечено, что не идёшь"

    def ensure_person(self, vk_id):
        person = self.db.person_by_vk(vk_id)
        placeholder = f"id{vk_id}"
        if person and person["name"] != placeholder:
            return person
        try:
            name = self.vk.user_name(vk_id)
        except (VKError, NetworkError) as e:
            log.warning("Не узнали имя %s: %s", placeholder, e)
            name = placeholder
        return self.db.save_vk_person(vk_id, name)

    # главный цикл

    def step(self, group_id):
        ts = self.db.get("longpoll_ts") or None
        updates, new_ts = self.vk.poll(group_id, ts)
        for update in updates:
            try:
                self.handle(update)
            except Exception:
                log.exception("Сбой на событии %s", update.get("type"))
        # ts в базе: нажатия за время перезапуска не теряются
        self.db.set("longpoll_ts", new_ts or "")
        self.tick()

    def run(self):
        for key in ("peer_id", "price"):
            if not self.db.get(key):
                log.warning("Не задано %s: тренировки пока не постим", key)
        group_id = None
        while True:
            try:
                if group_id is None:
                    group_id = self.vk.group_id()
                    log.info("Бот запущен, сообщество %s", group_id)
                    self.tick()
                self.step(group_id)
            except VKError as e:
                if e.code == AUTH_FAILED:
                    raise SystemExit("ВК не принял токен, проверь VK_TOKEN") from None
                log.error("%s", e)
                time.sleep(5)
            except NetworkError as e:
                log.warning("Нет связи с ВК (%s), пробую снова", e)
                self.db.close_due(self.now())
                time.sleep(5)
