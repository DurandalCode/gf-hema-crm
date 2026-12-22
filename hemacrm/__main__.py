"""Команды: запуск бота и настройка, пока нет админки."""

import argparse
import logging
import os
from datetime import datetime
from zoneinfo import ZoneInfo

from .bot import CHAT_PEER, DAYS, Bot
from .db import DB, DEFAULTS
from .vk import VK

SHORT_DAYS = ["пн", "вт", "ср", "чт", "пт", "сб", "вс"]


def check_setting(key, value):
    if key == "timezone":
        try:
            ZoneInfo(value)
        except (KeyError, ValueError, OSError):
            raise SystemExit(f"Не знаю часовой пояс {value}") from None
        return value
    if not value.isdecimal():
        raise SystemExit(f"{key}: нужно целое неотрицательное число")
    if key == "peer_id" and int(value) <= CHAT_PEER:
        raise SystemExit(f"peer_id беседы должен быть больше {CHAT_PEER}")
    if key == "open_before_hours" and int(value) == 0:
        raise SystemExit("open_before_hours должен быть больше 0")
    return value


def parser():
    p = argparse.ArgumentParser(prog="hemacrm")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("run", help="запустить бота")
    sub.add_parser("status", help="настройки, расписание, тренировки, балансы")
    c = sub.add_parser("set", help="поменять настройку")
    c.add_argument("key", choices=list(DEFAULTS))
    c.add_argument("value")
    c = sub.add_parser("slot-add", help="добавить тренировку в расписание")
    c.add_argument("day", choices=SHORT_DAYS)
    c.add_argument("time", help="ЧЧ:ММ")
    c = sub.add_parser("slot-del", help="убрать из расписания")
    c.add_argument("id", type=int)
    c = sub.add_parser("pay", help="записать оплату (минус для ручного списания)")
    c.add_argument("person", type=int)
    c.add_argument("amount", type=int)
    c.add_argument("--comment", default="")
    c = sub.add_parser("cancel", help="отменить тренировку")
    c.add_argument("training", type=int)
    return p


def show_status(db):
    print("Настройки:")
    for key in DEFAULTS:
        print(f"  {key} = {db.get(key) or '(не задано)'}")
    print("Расписание:")
    for s in db.schedule():
        print(f"  #{s['id']} {DAYS[s['weekday']]} {s['time']}")
    print("Последние тренировки:")
    tz = ZoneInfo(db.get("timezone"))
    for t in db.trainings():
        start = datetime.fromtimestamp(t["starts_at"], tz)
        count = len(db.voters(t["id"], True))
        print(f"  #{t['id']} {start:%d.%m.%Y %H:%M} {t['status']}, идут: {count}")
    print("Балансы:")
    for p in db.balances():
        print(f"  #{p['id']} {p['name']}: {p['balance']} ₽")


def main(argv=None):
    args = parser().parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    db = DB(os.environ.get("HEMA_DB", "data/hema.db"))

    if args.cmd == "run":
        token = os.environ.get("VK_TOKEN")
        if not token:
            raise SystemExit("Не задан VK_TOKEN")
        try:
            Bot(db, VK(token)).run()
        except KeyboardInterrupt:
            pass
    elif args.cmd == "status":
        show_status(db)
    elif args.cmd == "set":
        db.set(args.key, check_setting(args.key, args.value))
    elif args.cmd == "slot-add":
        try:
            hhmm = datetime.strptime(args.time, "%H:%M").strftime("%H:%M")
        except ValueError:
            raise SystemExit("Время нужно в виде 19:00") from None
        db.add_slot(SHORT_DAYS.index(args.day), hhmm)
    elif args.cmd == "slot-del":
        if not db.remove_slot(args.id):
            raise SystemExit("Нет такого в расписании")
    elif args.cmd == "pay":
        if not db.person(args.person):
            raise SystemExit("Нет такого человека, номера в status")
        db.add_payment(args.person, args.amount, comment=args.comment)
    elif args.cmd == "cancel":
        if not db.cancel(args.training):
            raise SystemExit("Нет такой тренировки или она уже отменена")


if __name__ == "__main__":
    main()
