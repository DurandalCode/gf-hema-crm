/**
 * Общая база приложения «Трени» в Google Таблице.
 *
 * Телефон присылает свои изменения, в ответ получает всю базу целиком.
 * У каждой записи есть id и время правки: побеждает более поздняя,
 * повторная отправка ничего не меняет. Строки не удаляются, а помечаются.
 */

var TABLES = {
  people: {
    sheet: 'Люди',
    columns: [
      ['id', 'id', 'text'],
      ['name', 'Имя', 'text'],
    ],
  },
  trainings: {
    sheet: 'Трени',
    columns: [
      ['id', 'Дата и время', 'text'],
      ['price', 'Цена', 'number'],
      ['cancelled', 'Отменена', 'bool'],
    ],
  },
  marks: {
    sheet: 'Отметки',
    columns: [
      ['id', 'id', 'text'],
      ['personId', 'id человека', 'text'],
      ['trainingId', 'Треня', 'text'],
      ['present', 'Был', 'bool'],
    ],
    showPerson: true,
  },
  payments: {
    sheet: 'Платежи',
    columns: [
      ['id', 'id', 'text'],
      ['personId', 'id человека', 'text'],
      ['paid', 'Внесено', 'number'],
      ['credited', 'Зачислено', 'number'],
      ['comment', 'Комментарий', 'text'],
      ['createdAt', 'Когда, мс', 'number'],
    ],
    showPerson: true,
  },
  settings: {
    sheet: 'Настройки',
    columns: [
      ['id', 'Настройка', 'text'],
      ['value', 'Значение', 'text'],
    ],
  },
};

// Есть в каждой таблице, идут после своих столбцов
var COMMON = [
  ['deleted', 'Удалено', 'bool'],
  ['by', 'Кто внёс', 'text'],
  ['updatedAt', 'Изменено, мс', 'number'],
];

var BALANCES = 'Балансы';
var MAX_TEXT = 500;

function columnsOf(table) {
  return TABLES[table].columns.concat(COMMON);
}

// ---------- меню ----------

function onOpen() {
  SpreadsheetApp.getUi()
    .createMenu('Трени')
    .addItem('1. Подготовить таблицу', 'setup')
    .addItem('2. Получить код подключения', 'showCode')
    .addSeparator()
    .addItem('Пересчитать балансы', 'recalculate')
    .addItem('Сменить ключ (отключит все телефоны)', 'resetKey')
    .addToUi();
}

function setup() {
  prepareSheets();
  SpreadsheetApp.getUi().alert(
    'Готово. Теперь разверни скрипт как веб-приложение, а потом возьми код подключения.'
  );
}

function prepareSheets() {
  var book = SpreadsheetApp.getActiveSpreadsheet();
  Object.keys(TABLES).forEach(function (table) {
    var spec = TABLES[table];
    var titles = columnsOf(table).map(function (c) {
      return c[1];
    });
    if (spec.showPerson) titles.push('Человек');
    var sheet = book.getSheetByName(spec.sheet) || book.insertSheet(spec.sheet);
    sheet.getRange(1, 1, 1, titles.length).setValues([titles]).setFontWeight('bold');
    sheet.setFrozenRows(1);
  });
  if (!book.getSheetByName(BALANCES)) book.insertSheet(BALANCES);
  if (!props().getProperty('KEY')) props().setProperty('KEY', newKey());
  recalculate();
}

function showCode() {
  var ui = SpreadsheetApp.getUi();
  if (!props().getProperty('KEY')) {
    ui.alert('Сначала пункт 1: «Подготовить таблицу».');
    return;
  }
  var answer = ui.prompt(
    'Вставь URL веб-приложения',
    'Он заканчивается на /exec. Его показали после «Развернуть».',
    ui.ButtonSet.OK_CANCEL
  );
  if (answer.getSelectedButton() !== ui.Button.OK) return;
  var url = answer.getResponseText().trim();
  if (!/^https:\/\/script\.google\.com\/.+\/exec$/.test(url)) {
    ui.alert('Не похоже на адрес веб-приложения: нужен https://script.google.com/…/exec');
    return;
  }
  ui.alert(
    'Код подключения',
    url + '#' + props().getProperty('KEY') +
      '\n\nСкопируй целиком и вставь в приложении. Кто знает код, видит и меняет всю базу.',
    ui.ButtonSet.OK
  );
}

function resetKey() {
  props().setProperty('KEY', newKey());
  SpreadsheetApp.getUi().alert('Ключ сменён. Возьми новый код и вставь его на своих телефонах.');
}

function recalculate() {
  var book = SpreadsheetApp.getActiveSpreadsheet();
  writeBalances(book, readAll(book));
}

function props() {
  return PropertiesService.getScriptProperties();
}

function newKey() {
  return (Utilities.getUuid() + Utilities.getUuid()).replace(/-/g, '');
}

// ---------- обмен с телефонами ----------

function doGet() {
  return json({ ok: true, message: 'Скрипт работает' });
}

function doPost(e) {
  try {
    var request = JSON.parse(e.postData.contents);
    var key = props().getProperty('KEY');
    if (!key || request.key !== key) {
      return json({ ok: false, error: 'bad_key', message: 'Неверный код подключения' });
    }
    // Двое телефонов разом не перезапишут друг друга
    var lock = LockService.getScriptLock();
    if (!lock.tryLock(20000)) {
      return json({ ok: false, error: 'busy', message: 'Таблица занята, попробуй ещё раз' });
    }
    try {
      return json({ ok: true, data: sync(request.changes || {}) });
    } finally {
      SpreadsheetApp.flush();
      lock.releaseLock();
    }
  } catch (err) {
    return json({ ok: false, error: 'failed', message: String((err && err.message) || err) });
  }
}

function sync(changes) {
  var book = SpreadsheetApp.getActiveSpreadsheet();
  var db = readAll(book);
  var now = Date.now();
  var changed = {};
  // Сначала проверяем всё, потом пишем
  Object.keys(TABLES).forEach(function (table) {
    changed[table] = merge(table, db[table], changes[table] || [], now);
  });
  var names = personNames(db);
  var any = false;
  Object.keys(TABLES).forEach(function (table) {
    if (changed[table].length) {
      any = true;
      writeRows(book, table, db[table], changed[table], names);
    }
  });
  if (any) writeBalances(book, db);

  var result = {};
  Object.keys(TABLES).forEach(function (table) {
    result[table] = db[table].rows;
  });
  return result;
}

/** Вливает изменения в таблицу в памяти, возвращает номера изменённых записей. */
function merge(table, data, incoming, now) {
  var touched = {};
  incoming.forEach(function (raw) {
    var row = clean(table, raw);
    row.updatedAt = Math.min(row.updatedAt, now); // часы телефона могут спешить
    var index = data.index[row.id];
    if (index === undefined) {
      index = data.rows.length;
      data.rows.push(row);
      data.index[row.id] = index;
      data.lines.push(null);
    } else if (row.updatedAt >= data.rows[index].updatedAt) {
      data.rows[index] = row;
    } else {
      return;
    }
    touched[index] = true;
  });
  return Object.keys(touched).map(Number);
}

/** Оставляет только известные поля правильных типов. */
function clean(table, raw) {
  var row = {};
  columnsOf(table).forEach(function (column) {
    row[column[0]] = convert(raw[column[0]], column[2], TABLES[table].sheet + ', ' + column[1]);
  });
  if (!row.id) throw new Error(TABLES[table].sheet + ': запись без id');
  return row;
}

function convert(value, type, where) {
  if (type === 'bool') return value === true || String(value).toUpperCase() === 'TRUE';
  if (type === 'number') {
    if (value === '' || value === undefined || value === null) return 0;
    if (!isFinite(Number(value)) || value instanceof Date) {
      throw new Error(where + ': «' + value + '» не число, поправь в таблице');
    }
    return Math.round(Number(value));
  }
  return value === undefined || value === null ? '' : String(value).slice(0, MAX_TEXT);
}

// ---------- чтение и запись листов ----------

function readAll(book) {
  var db = {};
  Object.keys(TABLES).forEach(function (table) {
    db[table] = readTable(book, table);
  });
  return db;
}

function readTable(book, table) {
  var sheet = sheetOf(book, TABLES[table].sheet);
  var columns = columnsOf(table);
  var data = { rows: [], lines: [], index: {}, nextLine: Math.max(sheet.getLastRow(), 1) + 1 };
  if (data.nextLine === 2) return data;
  var values = sheet.getRange(2, 1, data.nextLine - 2, columns.length).getValues();
  values.forEach(function (cells, i) {
    if (cells[0] === '') return; // пустая или чужая строка
    var row = {};
    columns.forEach(function (column, c) {
      row[column[0]] = convert(
        cells[c],
        column[2],
        'Лист «' + TABLES[table].sheet + '», строка ' + (i + 2) + ', ' + column[1]
      );
    });
    if (data.index[row.id] !== undefined) return;
    data.index[row.id] = data.rows.length;
    data.rows.push(row);
    data.lines.push(i + 2);
  });
  return data;
}

function writeRows(book, table, data, indexes, names) {
  var sheet = sheetOf(book, TABLES[table].sheet);
  var added = [];
  indexes
    .sort(function (a, b) {
      return a - b;
    })
    .forEach(function (index) {
      var cells = toCells(table, data.rows[index], names);
      if (data.lines[index] === null) {
        data.lines[index] = data.nextLine + added.length;
        added.push(cells);
      } else {
        sheet.getRange(data.lines[index], 1, 1, cells.length).setValues([cells]);
      }
    });
  if (added.length) {
    sheet.getRange(data.nextLine, 1, added.length, added[0].length).setValues(added);
  }
}

function toCells(table, row, names) {
  var cells = columnsOf(table).map(function (column) {
    return column[2] === 'text' ? asText(row[column[0]]) : row[column[0]];
  });
  if (TABLES[table].showPerson) cells.push(asText(names[row.personId] || ''));
  return cells;
}

/** Апостроф: таблица не превратит текст в формулу, дату или число. */
function asText(value) {
  return value === '' ? '' : "'" + value;
}

function sheetOf(book, name) {
  var sheet = book.getSheetByName(name);
  if (!sheet) throw new Error('Нет листа «' + name + '». Меню «Трени» → «Подготовить таблицу»');
  return sheet;
}

// ---------- балансы для просмотра с компьютера ----------

function personNames(db) {
  var names = {};
  db.people.rows.forEach(function (p) {
    names[p.id] = p.name;
  });
  return names;
}

function balances(db) {
  var credited = {};
  var charged = {};
  var price = {};
  db.payments.rows.forEach(function (p) {
    if (!p.deleted) credited[p.personId] = (credited[p.personId] || 0) + p.credited;
  });
  db.trainings.rows.forEach(function (t) {
    if (!t.cancelled && !t.deleted) price[t.id] = t.price;
  });
  db.marks.rows.forEach(function (m) {
    if (m.present && !m.deleted) {
      charged[m.personId] = (charged[m.personId] || 0) + (price[m.trainingId] || 0);
    }
  });
  return db.people.rows
    .filter(function (p) {
      return !p.deleted;
    })
    .map(function (p) {
      var plus = credited[p.id] || 0;
      var minus = charged[p.id] || 0;
      return { name: p.name, credited: plus, charged: minus, balance: plus - minus };
    })
    .sort(function (a, b) {
      return a.balance - b.balance || (a.name < b.name ? -1 : 1);
    });
}

function writeBalances(book, db) {
  var sheet = sheetOf(book, BALANCES);
  var cells = [['Имя', 'Баланс', 'Зачислено', 'Списано']].concat(
    balances(db).map(function (b) {
      return [asText(b.name), b.balance, b.credited, b.charged];
    })
  );
  sheet.clearContents();
  sheet.getRange(1, 1, cells.length, 4).setValues(cells);
}

function json(value) {
  return ContentService.createTextOutput(JSON.stringify(value)).setMimeType(
    ContentService.MimeType.JSON
  );
}
