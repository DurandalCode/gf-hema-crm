import assert from "node:assert/strict";
import test from "node:test";
import { createBook } from "./fake.mjs";

const T = "2026-12-17T19:00";
const person = (id, name, updatedAt = 1) => ({ id, name, updatedAt, by: "Данила" });
const base = () => ({
  people: [person("p1", "Вася")],
  trainings: [{ id: T, price: 500, updatedAt: 1 }],
  marks: [{ id: `${T}|p1`, trainingId: T, personId: "p1", present: true, updatedAt: 1 }],
});

test("без верного ключа не отвечает", () => {
  const book = createBook();
  assert.equal(book.post({}, "нет").error, "bad_key");
  assert.equal(book.post({}, undefined).ok, true);
  assert.equal(book.raw('{"changes":{}}').error, "bad_key");
  assert.equal(book.raw("мусор").ok, false);
});

test("возвращает всё, что записано, в тех же типах", () => {
  const book = createBook();
  book.post(base());
  const { data } = book.post({});
  assert.deepEqual(data.people, [
    { id: "p1", name: "Вася", deleted: false, by: "Данила", updatedAt: 1 },
  ]);
  assert.equal(data.trainings[0].id, T);
  assert.equal(data.marks[0].present, true);
});

test("повторная отправка не создаёт дублей", () => {
  const book = createBook();
  const pay = { payments: [{ id: "x", personId: "p1", paid: 500, credited: 500, updatedAt: 1 }] };
  book.post(pay);
  assert.equal(book.post(pay).data.payments.length, 1);
});

test("побеждает поздняя правка", () => {
  const book = createBook();
  book.post({ people: [person("p1", "Новое", 20)] });
  assert.equal(book.post({ people: [person("p1", "Старое", 10)] }).data.people[0].name, "Новое");
  assert.equal(book.post({ people: [person("p1", "Ещё новее", 30)] }).data.people[0].name, "Ещё новее");
});

test("спешащие часы не блокируют чужие правки", () => {
  const book = createBook();
  book.post({ people: [person("p1", "Из будущего", Date.now() + 1e10)] });
  const later = Date.now() + 5;
  assert.equal(book.post({ people: [person("p1", "Правка", later)] }).data.people[0].name, "Правка");
});

test("текст не становится формулой, числом или датой", () => {
  const book = createBook();
  for (const name of ["=1+1", "'кавычка", "007", "2026-12-17"]) {
    book.post({ people: [person(name, name)] });
  }
  const names = book.post({}).data.people.map((p) => p.name);
  assert.deepEqual(names, ["=1+1", "'кавычка", "007", "2026-12-17"]);
});

test("балансы на листе", () => {
  const book = createBook();
  book.post({
    ...base(),
    payments: [
      { id: "a", personId: "p1", paid: 1800, credited: 2000, updatedAt: 1 },
      { id: "b", personId: "p1", paid: 500, credited: 500, deleted: true, updatedAt: 1 },
    ],
  });
  assert.deepEqual(book.sheets["Балансы"].cells[1], ["Вася", 1500, 2000, 500]);
  book.post({ trainings: [{ id: T, price: 500, cancelled: true, updatedAt: 2 }] });
  assert.deepEqual(book.sheets["Балансы"].cells[1], ["Вася", 2000, 2000, 0]);
});

test("правка суммы руками доезжает, мусор называет строку", () => {
  const book = createBook();
  book.post({ payments: [{ id: "a", personId: "p1", paid: 5, credited: 5, updatedAt: 1 }] });
  book.sheets["Платежи"].cells[1][3] = 700;
  assert.equal(book.post({}).data.payments[0].credited, 700);
  book.sheets["Платежи"].cells[1][3] = "семьсот";
  assert.match(book.post({}).message, /«Платежи», строка 2, Зачислено/);
});

test("пустые строки посередине не ломают запись", () => {
  const book = createBook();
  book.post({ people: [person("a", "А"), person("b", "Б"), person("c", "В")] });
  book.sheets["Люди"].cells[2] = [];
  book.post({ people: [person("c", "В2", 2), person("d", "Г")] });
  assert.deepEqual(book.post({}).data.people.map((p) => p.name), ["А", "В2", "Г"]);
});

test("битая запись не пишет ничего", () => {
  const book = createBook();
  const answer = book.post({ people: [person("a", "А")], payments: [{ credited: 5 }] });
  assert.equal(answer.ok, false);
  assert.equal(book.post({}).data.people.length, 0);
});

test("повторная подготовка не трогает данные и ключ", () => {
  const book = createBook();
  const key = book.key;
  book.post(base());
  book.context.setup();
  assert.equal(book.key, key);
  assert.equal(book.post({}).data.people.length, 1);
});
