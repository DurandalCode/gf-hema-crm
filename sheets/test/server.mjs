// Локальная «таблица» для эмулятора: node sheets/test/server.mjs
// Отвечает как Google: POST -> 302 -> GET с результатом.
import { randomUUID } from "node:crypto";
import { createServer } from "node:http";
import { createBook } from "./fake.mjs";

const book = createBook();
const results = new Map();
const port = Number(process.env.PORT ?? 8790);

createServer(async (req, res) => {
  const url = new URL(req.url, "http://x");
  if (req.method === "POST" && url.pathname === "/exec") {
    let body = "";
    for await (const chunk of req) body += chunk;
    const id = randomUUID();
    results.set(id, JSON.stringify(book.raw(body)));
    res.writeHead(302, { Location: `http://${req.headers.host}/echo?id=${id}` }).end();
  } else if (url.pathname === "/echo") {
    const id = url.searchParams.get("id");
    res.writeHead(200, { "Content-Type": "application/json" }).end(results.get(id) ?? "{}");
    results.delete(id);
  } else if (url.pathname === "/sheets") {
    const all = Object.fromEntries(Object.entries(book.sheets).map(([k, s]) => [k, s.cells]));
    res.writeHead(200, { "Content-Type": "application/json; charset=utf-8" });
    res.end(JSON.stringify(all, null, 1));
  } else {
    res.writeHead(404).end();
  }
}).listen(port, "127.0.0.1", () => {
  console.log(`http://10.0.2.2:${port}/exec#${book.key}`);
});
