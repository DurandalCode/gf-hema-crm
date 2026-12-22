"""Команды: запуск бота и настройка, пока нет админки."""

import argparse
import logging
import os
import threading
from datetime import datetime
from zoneinfo import ZoneInfo

from .bot import DAYS, Bot
from .db import DB, DEFAULTS
from .settings import SHORT_DAYS, check_setting, check_time
from .vk import VK
from .web import MIN_PASSWORD, create_app, serve


def parser():
    p = argparse.ArgumentParser(prog="hemacrm")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("run", help="запустить бота и админку")
    sub.add_parser("web", help="запустить только админку, без ВК")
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


def make_admin(db_path):
    password = os.environ.get("ADMIN_PASSWORD", "")
    if len(password) < MIN_PASSWORD:
        return None
    return create_app(
        db_path, password, https=os.environ.get("ADMIN_HTTPS") == "1"
    )


def main(argv=None):
    args = parser().parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    db_path = os.environ.get("HEMA_DB", "data/hema.db")
    host = os.environ.get("ADMIN_HOST", "127.0.0.1")
    port = int(os.environ.get("ADMIN_PORT", "8080"))
    db = DB(db_path)

    if args.cmd == "run":
        token = os.environ.get("VK_TOKEN")
        if not token:
            raise SystemExit("Не задан VK_TOKEN")
        app = make_admin(db_path)
        if app:
            threading.Thread(target=serve, args=(app, host, port), daemon=True).start()
        else:
            logging.warning(
                "Админка выключена: ADMIN_PASSWORD не задан или короче %s символов",
                MIN_PASSWORD,
            )
        try:
            Bot(db, VK(token)).run()
        except KeyboardInterrupt:
            pass
    elif args.cmd == "web":
        app = make_admin(db_path)
        if not app:
            raise SystemExit(f"Нужен ADMIN_PASSWORD от {MIN_PASSWORD} символов")
        serve(app, host, port)
    elif args.cmd == "status":
        show_status(db)
    elif args.cmd == "set":
        try:
            db.set(args.key, check_setting(args.key, args.value))
        except ValueError as e:
            raise SystemExit(str(e)) from None
    elif args.cmd == "slot-add":
        try:
            db.add_slot(SHORT_DAYS.index(args.day), check_time(args.time))
        except ValueError as e:
            raise SystemExit(str(e)) from None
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
