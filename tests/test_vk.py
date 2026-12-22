"""Клиент и бот целиком против поддельного сервера ВК."""

import json
import threading
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
from zoneinfo import ZoneInfo

import pytest

from hemacrm.bot import Bot
from hemacrm.db import DB
from hemacrm.vk import VK, NetworkError, VKError

PEER = 2_000_000_001


@pytest.fixture
def server():
    calls, polls = [], []

    class Handler(BaseHTTPRequestHandler):
        def reply(self, data):
            body = json.dumps(data).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            query = {k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()}
            calls.append(("poll", query))
            self.reply(polls.pop(0))

        def do_POST(self):
            raw = self.rfile.read(int(self.headers["Content-Length"])).decode()
            params = {k: v[0] for k, v in parse_qs(raw).items()}
            method = self.path.rsplit("/", 1)[1]
            calls.append((method, params))
            port = self.server.server_port
            if params["access_token"] != "good":
                self.reply({"error": {"error_code": 5, "error_msg": "auth"}})
                return
            self.reply(
                {
                    "response": {
                        "groups.getById": {"groups": [{"id": 77}]},
                        "groups.getLongPollServer": {
                            "server": f"http://127.0.0.1:{port}/lp",
                            "key": "secret",
                            "ts": "1",
                        },
                        "messages.send": [{"peer_id": PEER, "conversation_message_id": 5}],
                        "messages.edit": 1,
                        "messages.sendMessageEventAnswer": 1,
                        "users.get": [{"first_name": "Вася", "last_name": "Пупкин"}],
                    }[method]
                }
            )

        def log_message(self, *args):
            pass

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    httpd.calls, httpd.polls = calls, polls
    httpd.url = f"http://127.0.0.1:{httpd.server_port}/method/"
    yield httpd
    httpd.shutdown()
    httpd.server_close()


def test_full_round(server, tmp_path):
    db = DB(tmp_path / "x.db")
    db.set("peer_id", PEER)
    db.set("price", 500)
    start = datetime.now(ZoneInfo("Europe/Moscow")) + timedelta(hours=3)
    db.add_slot(start.weekday(), f"{start:%H:%M}")
    vk = VK("good", server.url)
    bot = Bot(db, vk)
    group_id = vk.group_id()
    assert group_id == 77
    bot.tick()

    sent = next(p for m, p in server.calls if m == "messages.send")
    payload = json.loads(sent["keyboard"])["buttons"][0][0]["action"]["payload"]
    server.polls.append(
        {
            "ts": "2",
            "updates": [
                {
                    "type": "message_event",
                    "object": {
                        "user_id": 1,
                        "peer_id": PEER,
                        "event_id": "abc",
                        "payload": json.loads(payload),
                    },
                }
            ],
        }
    )
    bot.step(group_id)

    methods = [m for m, _ in server.calls]
    assert "messages.sendMessageEventAnswer" in methods
    edit = next(p for m, p in server.calls if m == "messages.edit")
    assert edit["cmid"] == "5"
    assert "Вася Пупкин" in edit["message"]
    assert db.get("longpoll_ts") == "2"


def test_longpoll_failures(server):
    vk = VK("good", server.url)
    server.polls += [{"failed": 1, "ts": 9}, {"failed": 2}, {"failed": 3}]
    assert vk.poll(77, "3") == ([], 9)
    assert vk.poll(77, "9") == ([], "9")
    assert vk.poll(77, "9") == ([], None)
    assert [m for m, _ in server.calls].count("groups.getLongPollServer") == 2


def test_errors_do_not_leak_secrets(server):
    with pytest.raises(VKError) as e:
        VK("bad", server.url).group_id()
    assert e.value.code == 5
    with pytest.raises(NetworkError) as e:
        VK("bad-secret", "http://127.0.0.1:1/").group_id()
    assert "secret" not in str(e.value)
