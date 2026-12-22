import re
import sqlite3

import pytest

from hemacrm.db import DB
from hemacrm.web import create_app

PASSWORD = "test-password"
PEER = 2_000_000_001


class Site:
    def __init__(self, path):
        self.path = path
        self.app = create_app(path, PASSWORD, clock=lambda: 5000)
        self.app.config["LOGIN_DELAY"] = 0
        self.client = self.app.test_client()
        self.db = DB(path)

    def post(self, url, **data):
        return self.client.post(url, data=data, follow_redirects=True).text

    def get(self, url):
        return self.client.get(url).text

    def balance(self, person_id=1):
        return {p["id"]: p["balance"] for p in self.db.balances()}[person_id]


@pytest.fixture
def site(tmp_path):
    s = Site(tmp_path / "x.db")
    s.db.set("price", 500)
    s.db.save_vk_person(1, "Вася Пупкин")
    s.db.create_training(starts_at=2000, closes_at=2000, price=500, peer_id=PEER)
    s.db.set_vote(1, 1, True)
    s.db.close_due(3000)
    s.post("/login", password=PASSWORD)
    return s


def test_every_route_needs_login(tmp_path):
    s = Site(tmp_path / "x.db")
    for rule in s.app.url_map.iter_rules():
        if rule.endpoint in ("login", "static"):
            continue
        url = re.sub(r"<[^>]+>", "1", rule.rule)
        method = "POST" if "POST" in rule.methods else "GET"
        response = s.client.open(url, method=method)
        assert response.location == "/login", url


def test_wrong_password(tmp_path):
    s = Site(tmp_path / "x.db")
    assert "Неверный пароль" in s.post("/login", password="нет")
    assert s.client.get("/").location == "/login"


def test_password_change_logs_out(site):
    cookie = site.client.get_cookie("session").value
    other = create_app(site.path, "another-password").test_client()
    other.set_cookie("session", cookie)
    assert other.get("/").location == "/login"


def test_cookie_flags(tmp_path):
    app = create_app(tmp_path / "x.db", PASSWORD, https=True)
    header = app.test_client().post("/login", data={"password": PASSWORD}).headers["Set-Cookie"]
    assert "Secure" in header and "HttpOnly" in header and "SameSite=Lax" in header


def test_people_page(site):
    page = site.get("/")
    assert "Вася Пупкин" in page
    assert "Всего должны 500" in page


def test_pay_quick_and_custom(site):
    site.post("/people/1/pay", quick="500")
    assert site.balance() == 0
    site.post("/people/1/pay", amount="1500", action="pay", comment="за три")
    assert site.balance() == 1500
    site.post("/people/1/pay", amount="300", action="charge")
    assert site.balance() == 1200
    assert "за три" in site.get("/people/1")


def test_double_tap_pays_once(site):
    nonce = re.search(r'name="nonce" value="(\w+)"', site.get("/people/1"))[1]
    site.post("/people/1/pay", quick="500", nonce=nonce)
    site.post("/people/1/pay", quick="500", nonce=nonce)
    assert site.balance() == 0


@pytest.mark.parametrize("amount", ["", "0", "-5", "abc", "1.5", "99999999", "²"])
def test_bad_amount(site, amount):
    page = site.post("/people/1/pay", amount=amount, action="pay")
    assert "Сумма: нужно целое число" in page
    assert site.balance() == -500


def test_package(site):
    site.post("/settings/packages", name="4 трени", paid="1800", credited="2000")
    assert "4 трени" in site.get("/people/1")
    site.post("/people/1/pay", package="1")
    assert site.balance() == 1500
    site.post("/settings/packages/1/delete")
    assert site.balance() == 1500
    assert "больше нет" in site.post("/people/1/pay", package="1")


def test_delete_payment_only_of_this_person(site):
    site.post("/people/1/pay", quick="500")
    other = site.db.add_person("Другой")["id"]
    site.post(f"/people/{other}/payments/1/delete")
    assert site.balance() == 0
    site.post("/people/1/payments/1/delete")
    assert site.balance() == -500


def test_fix_roster(site):
    site.post("/trainings/1/mark", person="1", going="0")
    assert site.balance() == 0
    site.post("/trainings/1/mark", person="1", going="1")
    assert site.balance() == -500
    site.post("/trainings/1/guest", name="Гость")
    assert site.balance(2) == -500


def test_cancel_and_restore(site):
    site.post("/trainings/1/cancel")
    assert site.balance() == 0
    site.post("/trainings/1/restore")
    assert site.balance() == -500
    assert site.db.training(1)["status"] == "closed"


def test_restore_future_training_reopens(site):
    site.db.create_training(starts_at=9000, closes_at=9000, price=500, peer_id=PEER)
    site.post("/trainings/2/cancel")
    site.post("/trainings/2/restore")
    assert site.db.training(2)["status"] == "open"


def test_settings_are_all_or_nothing(site):
    page = site.post("/settings", price="700", timezone="Марс/Олимп")
    assert "Не знаю часовой пояс" in page
    assert site.db.get("price") == "500"
    site.post("/settings", price="700", timezone="Asia/Omsk", peer_id=str(PEER))
    assert site.db.get("price") == "700"
    assert site.db.get("timezone") == "Asia/Omsk"


def test_schedule(site):
    site.post("/settings/slots", day="3", time="19:00")
    assert "чт 19:00" in site.get("/settings")
    assert "Время нужно" in site.post("/settings/slots", day="3", time="25:00")
    site.post("/settings/slots/1/delete")
    assert site.db.schedule() == []


def test_names_are_escaped(site):
    page = site.post("/people", name="<script>alert(1)</script>")
    assert "<script>alert" not in page
    assert "&lt;script&gt;" in page


def test_missing_pages(site):
    assert site.client.get("/people/99").status_code == 404
    assert site.client.get("/trainings/99").status_code == 404
    assert site.client.post("/people/99/pay", data={"quick": "5"}).status_code == 404


def test_old_database_is_migrated(tmp_path):
    path = tmp_path / "old.db"
    conn = sqlite3.connect(path)
    conn.executescript(
        """
        CREATE TABLE people (id INTEGER PRIMARY KEY, vk_id INTEGER UNIQUE, name TEXT NOT NULL);
        CREATE TABLE payments (
            id INTEGER PRIMARY KEY, person_id INTEGER NOT NULL, paid INTEGER NOT NULL,
            credited INTEGER NOT NULL, comment TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL
        );
        INSERT INTO people VALUES (1, NULL, 'Старый');
        INSERT INTO payments VALUES (1, 1, 100, 100, '', 1), (2, 1, 100, 100, '', 1);
        """
    )
    conn.close()
    db = DB(path)
    db.add_payment(1, 50, nonce="a")
    db.add_payment(1, 50, nonce="a")
    db.close()
    db = DB(path)
    assert db.balances()[0]["balance"] == 250
