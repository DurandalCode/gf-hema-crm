"""Минимальный клиент VK API: ровно то, что нужно боту."""

import json

import requests

API_URL = "https://api.vk.com/method/"
API_VERSION = "5.199"

AUTH_FAILED = 5
# Слишком старое сообщение / сообщение нельзя править
NOT_EDITABLE = {909, 920}


class VKError(Exception):
    def __init__(self, code, message):
        super().__init__(f"VK {code}: {message}")
        self.code = code


class NetworkError(Exception):
    """Без текста исходной ошибки: в нём бывает URL с секретным ключом."""


class VK:
    def __init__(self, token, api_url=API_URL):
        self.token = token
        self.api_url = api_url
        self.http = requests.Session()
        self._lp = None

    def _json(self, method, url, timeout, **kwargs):
        try:
            response = self.http.request(method, url, timeout=timeout, **kwargs)
            response.raise_for_status()
            return response.json()
        except (requests.RequestException, ValueError) as e:
            raise NetworkError(type(e).__name__) from None

    def call(self, method, **params):
        params |= {"access_token": self.token, "v": API_VERSION}
        data = self._json("POST", self.api_url + method, 15, data=params)
        if "error" in data:
            raise VKError(data["error"]["error_code"], data["error"]["error_msg"])
        return data["response"]

    def group_id(self):
        response = self.call("groups.getById")
        groups = response["groups"] if isinstance(response, dict) else response
        return groups[0]["id"]

    def user_name(self, vk_id):
        user = self.call("users.get", user_ids=vk_id)[0]
        return f"{user['first_name']} {user['last_name']}".strip()

    def send(self, peer_id, text, random_id, keyboard=None):
        """Отправляет сообщение, возвращает его номер в беседе (cmid)."""
        params = {"peer_ids": peer_id, "message": text, "random_id": random_id}
        if keyboard:
            params["keyboard"] = json.dumps(keyboard, ensure_ascii=False)
        result = self.call("messages.send", **params)[0]
        if result.get("error"):
            error = result["error"]
            if isinstance(error, dict):
                raise VKError(error.get("code", 0), error.get("description", ""))
            raise VKError(0, error)
        return result["conversation_message_id"]

    def edit(self, peer_id, cmid, text, keyboard=None):
        params = {"peer_id": peer_id, "cmid": cmid, "message": text}
        if keyboard:
            params["keyboard"] = json.dumps(keyboard, ensure_ascii=False)
        self.call("messages.edit", **params)

    def answer(self, event, text):
        """Всплывающая подсказка нажавшему кнопку."""
        self.call(
            "messages.sendMessageEventAnswer",
            event_id=event["event_id"],
            user_id=event["user_id"],
            peer_id=event["peer_id"],
            event_data=json.dumps(
                {"type": "show_snackbar", "text": text[:90]}, ensure_ascii=False
            ),
        )

    def poll(self, group_id, ts=None, wait=25):
        """Ждёт события. Возвращает (события, новый ts)."""
        if self._lp is None:
            self._lp = self.call("groups.getLongPollServer", group_id=group_id)
        ts = ts or self._lp["ts"]
        data = self._json(
            "GET",
            self._lp["server"],
            wait + 10,
            params={"act": "a_check", "key": self._lp["key"], "ts": ts, "wait": wait},
        )
        failed = data.get("failed")
        if failed == 1:
            return [], data["ts"]
        if failed:
            self._lp = None
            # 2: протух только ключ, ts ещё годится. Иначе начинаем с нового ts.
            return [], ts if failed == 2 else None
        return data["updates"], data["ts"]
