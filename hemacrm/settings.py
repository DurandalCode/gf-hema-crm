"""Проверка настроек, общая для команд и админки. Ошибки — ValueError с текстом."""

from datetime import datetime
from zoneinfo import ZoneInfo

from .bot import CHAT_PEER

SHORT_DAYS = ["пн", "вт", "ср", "чт", "пт", "сб", "вс"]
LABELS = {
    "peer_id": "Номер беседы",
    "price": "Цена тренировки, ₽",
    "open_before_hours": "За сколько часов постить",
    "close_before_minutes": "За сколько минут до начала закрывать запись",
    "timezone": "Часовой пояс",
}
MAX_MONEY = 1_000_000
LIMITS = {
    "price": (0, MAX_MONEY),
    "open_before_hours": (1, 24 * 14),
    "close_before_minutes": (0, 24 * 60),
}


def parse_int(value, low, high, label):
    value = value.strip()
    if not (value.isascii() and value.isdecimal() and low <= int(value[:20]) <= high):
        raise ValueError(f"{label}: нужно целое число от {low} до {high}")
    return int(value)


def check_setting(key, value):
    value = value.strip()
    if key == "timezone":
        try:
            ZoneInfo(value)
        except (KeyError, ValueError, OSError):
            raise ValueError(f"Не знаю часовой пояс {value}") from None
        return value
    if key == "peer_id":
        low, high = CHAT_PEER + 1, 2 * CHAT_PEER
    else:
        low, high = LIMITS[key]
    return str(parse_int(value, low, high, LABELS[key]))


def check_time(value):
    try:
        return datetime.strptime(value, "%H:%M").strftime("%H:%M")
    except ValueError:
        raise ValueError("Время нужно в виде 19:00") from None
