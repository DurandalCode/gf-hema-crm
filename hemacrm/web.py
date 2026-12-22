"""Админка под телефон. Один пользователь, один пароль."""

import hashlib
import hmac
import logging
import secrets
import time
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

from flask import (
    Flask,
    abort,
    flash,
    g,
    redirect,
    render_template,
    request,
    session,
    url_for,
)

from .db import DB, DEFAULTS
from .settings import (
    LABELS,
    MAX_MONEY,
    SHORT_DAYS,
    check_setting,
    check_time,
    parse_int,
)

log = logging.getLogger("hemacrm")

MIN_PASSWORD = 10
STATUS = {"open": "запись идёт", "closed": "закрыта", "cancelled": "отменена"}


def money(value):
    return f"{value:,}".replace(",", "\u00a0").replace("-", "−") + "\u00a0₽"


def secret_key(db_path, password):
    """Ключ для cookie. Смена пароля разлогинивает все устройства."""
    db = DB(db_path)
    if not db.get("web_secret"):
        db.set("web_secret", secrets.token_hex(32))
    secret = db.get("web_secret")
    db.close()
    return hmac.new(secret.encode(), password.encode(), hashlib.sha256).digest()


def create_app(db_path, password, https=False, clock=time.time):
    app = Flask(__name__)
    app.secret_key = secret_key(db_path, password)
    app.config.update(
        # Lax: чужой сайт не сможет отправить форму от твоего имени
        SESSION_COOKIE_SAMESITE="Lax",
        SESSION_COOKIE_HTTPONLY=True,
        SESSION_COOKIE_SECURE=https,
        PERMANENT_SESSION_LIFETIME=timedelta(days=90),
        MAX_CONTENT_LENGTH=64 * 1024,
    )
    app.jinja_env.filters["money"] = money

    @app.template_filter("when")
    def when(ts, fmt="%d.%m %H:%M"):
        start = datetime.fromtimestamp(ts, ZoneInfo(db().get("timezone")))
        return f"{SHORT_DAYS[start.weekday()]} {start:{fmt}}"

    def db():
        if "db" not in g:
            g.db = DB(db_path)
        return g.db

    @app.teardown_appcontext
    def close_db(_):
        if "db" in g:
            g.db.close()

    @app.before_request
    def require_login():
        if request.endpoint not in ("login", "static") and not session.get("ok"):
            return redirect(url_for("login"))

    @app.after_request
    def headers(response):
        response.headers["Content-Security-Policy"] = (
            "default-src 'self'; frame-ancestors 'none'; form-action 'self'"
        )
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["Referrer-Policy"] = "same-origin"
        if request.endpoint != "static":
            response.headers["Cache-Control"] = "no-store"
        return response

    @app.errorhandler(ValueError)
    def bad_input(e):
        flash(str(e), "error")
        return redirect(back())

    def back():
        """Страница, к которой относится форма: адрес без последнего действия."""
        args = request.view_args or {}
        if "person_id" in args:
            return url_for("person", person_id=args["person_id"])
        if "training_id" in args:
            return url_for("training", training_id=args["training_id"])
        if request.path.startswith("/settings"):
            return url_for("settings")
        return url_for("people")

    def name_from_form():
        name = " ".join(request.form.get("name", "").split())
        if not 1 <= len(name) <= 60:
            raise ValueError("Имя: от 1 до 60 символов")
        return name

    def get_person(person_id):
        return db().person(person_id) or abort(404)

    def get_training(training_id):
        return db().training(training_id) or abort(404)

    # вход

    @app.route("/login", methods=["GET", "POST"])
    def login():
        if request.method == "POST":
            given = request.form.get("password", "")
            if hmac.compare_digest(given.encode(), password.encode()):
                session.permanent = True
                session["ok"] = True
                return redirect(url_for("people"))
            log.warning("Неверный пароль админки")
            time.sleep(app.config.get("LOGIN_DELAY", 1))  # тормозим перебор
            flash("Неверный пароль", "error")
            return redirect(url_for("login"))
        return render_template("login.html")

    @app.post("/logout")
    def logout():
        session.clear()
        return redirect(url_for("login"))

    # люди

    @app.get("/")
    def people():
        rows = db().balances()
        debt = -sum(r["balance"] for r in rows if r["balance"] < 0)
        return render_template("people.html", people=rows, debt=debt)

    @app.post("/people")
    def person_add():
        person = db().add_person(name_from_form())
        return redirect(url_for("person", person_id=person["id"]))

    @app.get("/people/<int:person_id>")
    def person(person_id):
        row = get_person(person_id)
        balance = next(p["balance"] for p in db().balances() if p["id"] == person_id)
        price = int(db().get("price") or 0)
        quick = []
        if balance < 0:
            quick.append(("Весь долг", -balance))
        if price and price != -balance:
            quick.append(("Одна треня", price))
        return render_template(
            "person.html",
            person=row,
            balance=balance,
            quick=quick,
            packages=db().packages(),
            payments=db().payments(person_id),
            charges=db().charges(person_id),
            nonce=secrets.token_hex(8),
        )

    @app.post("/people/<int:person_id>/pay")
    def pay(person_id):
        get_person(person_id)
        form = request.form
        comment = form.get("comment", "").strip()[:200]
        if form.get("package"):
            package = db().package(parse_int(form["package"], 1, 2**31, "Пакет"))
            if not package:
                raise ValueError("Такого пакета больше нет")
            paid, credited = package["paid"], package["credited"]
            comment = comment or package["name"]
        else:
            raw = form.get("quick") or form.get("amount", "")
            paid = parse_int(raw, 1, MAX_MONEY, "Сумма")
            if form.get("action") == "charge":
                paid = -paid
            credited = paid
        db().add_payment(person_id, paid, credited, comment, form.get("nonce") or None)
        flash(f"Зачислено {money(credited)}" if credited > 0 else f"Списано {money(-credited)}")
        return redirect(back())

    @app.post("/people/<int:person_id>/payments/<int:payment_id>/delete")
    def payment_delete(person_id, payment_id):
        db().delete_payment(person_id, payment_id)
        flash("Запись удалена")
        return redirect(back())

    @app.post("/people/<int:person_id>/rename")
    def rename(person_id):
        get_person(person_id)
        db().rename_person(person_id, name_from_form())
        return redirect(back())

    # тренировки

    @app.get("/trainings")
    def trainings():
        rows = [
            (t, len(db().voters(t["id"], True))) for t in db().trainings(limit=50)
        ]
        return render_template("trainings.html", trainings=rows, status=STATUS)

    @app.get("/trainings/<int:training_id>")
    def training(training_id):
        row = get_training(training_id)
        roster = db().roster(training_id)
        return render_template(
            "training.html",
            t=row,
            status=STATUS,
            going=[p for p in roster if p["going"]],
            others=[p for p in roster if not p["going"]],
        )

    @app.post("/trainings/<int:training_id>/mark")
    def mark(training_id):
        get_training(training_id)
        person = get_person(
            parse_int(request.form.get("person", ""), 1, 2**31, "Человек")
        )
        db().set_vote(training_id, person["id"], request.form.get("going") == "1")
        return redirect(back())

    @app.post("/trainings/<int:training_id>/guest")
    def guest(training_id):
        get_training(training_id)
        person = db().add_person(name_from_form())
        db().set_vote(training_id, person["id"], True)
        return redirect(back())

    @app.post("/trainings/<int:training_id>/cancel")
    def cancel(training_id):
        get_training(training_id)
        db().cancel(training_id)
        return redirect(back())

    @app.post("/trainings/<int:training_id>/restore")
    def restore(training_id):
        get_training(training_id)
        db().restore(training_id, int(clock()))
        return redirect(back())

    # настройки

    @app.get("/settings")
    def settings():
        return render_template(
            "settings.html",
            fields=[(key, LABELS[key], db().get(key)) for key in LABELS],
            slots=db().schedule(),
            days=SHORT_DAYS,
            packages=db().packages(),
        )

    @app.post("/settings")
    def settings_save():
        # Сначала проверяем всё, потом пишем: половинчатых настроек не бывает
        values = {}
        for key in DEFAULTS:
            raw = request.form.get(key, "").strip()
            if raw:
                values[key] = check_setting(key, raw)
        with db().tx():
            for key, value in values.items():
                db().set(key, value)
        flash("Сохранено")
        return redirect(back())

    @app.post("/settings/slots")
    def slot_add():
        day = parse_int(request.form.get("day", ""), 0, 6, "День")
        db().add_slot(day, check_time(request.form.get("time", "")))
        return redirect(back())

    @app.post("/settings/slots/<int:slot_id>/delete")
    def slot_delete(slot_id):
        db().remove_slot(slot_id)
        return redirect(back())

    @app.post("/settings/packages")
    def package_add():
        paid = parse_int(request.form.get("paid", ""), 1, MAX_MONEY, "Платит")
        credited = parse_int(
            request.form.get("credited", ""), 1, MAX_MONEY, "Зачислить"
        )
        db().add_package(name_from_form(), paid, credited)
        return redirect(back())

    @app.post("/settings/packages/<int:package_id>/delete")
    def package_delete(package_id):
        db().remove_package(package_id)
        return redirect(back())

    return app


def serve(app, host, port):
    import waitress

    log.info("Админка: http://%s:%s", host, port)
    waitress.serve(app, host=host, port=port, threads=4)
