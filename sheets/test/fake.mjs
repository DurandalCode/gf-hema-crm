// Поддельные сервисы Google: настоящий Code.gs выполняется поверх них.
import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const CODE = readFileSync(new URL("../Code.gs", import.meta.url), "utf8");

class Sheet {
  cells = [];
  getLastRow() {
    for (let r = this.cells.length; r > 0; r--) {
      if (this.cells[r - 1]?.some((v) => v !== "" && v !== undefined)) return r;
    }
    return 0;
  }
  getRange(row, col, rows, cols) {
    const range = {
      getValues: () =>
        Array.from({ length: rows }, (_, r) =>
          Array.from({ length: cols }, (_, c) => this.cells[row - 1 + r]?.[col - 1 + c] ?? ""),
        ),
      setValues: (values) => {
        if (values.length !== rows || values.some((v) => v.length !== cols)) {
          throw new Error("Размер данных не совпал с диапазоном");
        }
        values.forEach((line, r) => {
          const target = (this.cells[row - 1 + r] ??= []);
          line.forEach((v, c) => (target[col - 1 + c] = parse(v)));
        });
        return range;
      },
      setFontWeight: () => range,
    };
    return range;
  }
  setFrozenRows() {}
  clearContents() {
    this.cells = [];
  }
}

// Как Таблица понимает введённое
function parse(value) {
  if (typeof value !== "string") return value;
  if (value.startsWith("'")) return value.slice(1);
  if (value.startsWith("=")) return "#FORMULA";
  if (/^\d{4}-\d\d-\d\d/.test(value)) return new Date(value);
  if (value !== "" && !isNaN(value)) return Number(value);
  return value;
}

export function createBook() {
  const sheets = {};
  const props = {};
  const book = {
    getSheetByName: (name) => sheets[name] ?? null,
    insertSheet: (name) => (sheets[name] = new Sheet()),
  };
  const context = vm.createContext({
    SpreadsheetApp: {
      getActiveSpreadsheet: () => book,
      getUi: () => ({ alert() {} }),
      flush() {},
    },
    PropertiesService: {
      getScriptProperties: () => ({
        getProperty: (k) => props[k] ?? null,
        setProperty: (k, v) => (props[k] = v),
      }),
    },
    LockService: { getScriptLock: () => ({ tryLock: () => true, releaseLock() {} }) },
    Utilities: { getUuid: () => randomUUID() },
    ContentService: {
      MimeType: { JSON: "json" },
      createTextOutput: (text) => ({ text, setMimeType() { return this; } }),
    },
  });
  vm.runInContext(CODE, context);
  context.setup();
  return {
    sheets,
    context,
    get key() {
      return props.KEY;
    },
    raw: (body) => JSON.parse(context.doPost({ postData: { contents: body } }).text),
    post(changes, key = props.KEY) {
      return this.raw(JSON.stringify({ key, changes }));
    },
  };
}
