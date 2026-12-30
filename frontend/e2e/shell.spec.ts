import { expect, test } from "@playwright/test";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { once } from "node:events";

test("falls back to the cached shell on 502 while preserving API and auth errors", async ({ page }) => {
  const worker = readFileSync("public/sw.js");
  let status = 200;
  const server = createServer((request, response) => {
    if (request.url === "/sw.js") {
      response.writeHead(200, { "Content-Type": "text/javascript" });
      response.end(worker);
      return;
    }
    response.writeHead(status, { "Content-Type": "text/html", "Cache-Control": "no-store" });
    const shell = '<h1>Diary</h1><link rel="preload" href="/assets/app.js" as="script">';
    response.end(status === 200 ? shell : "Error");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const address = server.address();
    if (!address || typeof address === "string") throw new Error("Missing HTTP port");
    await page.goto(`http://127.0.0.1:${address.port}/`);
    await page.evaluate(async () => {
      await navigator.serviceWorker.register("/sw.js");
      await navigator.serviceWorker.ready;
    });
    status = 502;
    await page.reload();
    await expect(page.getByRole("heading")).toHaveText("Diary");
    const fetchStatus = (url: string) =>
      page.evaluate(async (path) => (await fetch(path)).status, url);
    expect(await fetchStatus("/assets/app.js")).toBe(200);
    expect(await fetchStatus("/api/v1/health")).toBe(502);
    for (const code of [401, 403]) {
      status = code;
      expect(await fetchStatus("/")).toBe(code);
    }
  } finally {
    server.close();
    server.closeAllConnections();
  }
});

test("updating the installed shell keeps the old queue and its binary files", async ({ page }) => {
  let worker = readFileSync("public/sw.js", "utf8").replace("neroops-shell-v3", "neroops-shell-v2");
  const server = createServer((request, response) => {
    if (request.url === "/sw.js") {
      response.writeHead(200, { "Content-Type": "text/javascript", "Cache-Control": "no-store" });
      response.end(worker);
      return;
    }
    response.writeHead(200, { "Content-Type": "text/html" });
    response.end("<h1>Queue</h1>");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const address = server.address();
    if (!address || typeof address === "string") throw new Error("Missing HTTP port");
    await page.goto(`http://127.0.0.1:${address.port}/`);
    await page.evaluate(async () => {
      await navigator.serviceWorker.register("/sw.js");
      await navigator.serviceWorker.ready;
      await new Promise<void>((resolve, reject) => {
        const request = indexedDB.open("neroops", 1);
        request.onupgradeneeded = () => {
          for (const name of ["queue", "entries"]) request.result.createObjectStore(name, { keyPath: "id" });
          request.result.createObjectStore("meta");
        };
        request.onerror = () => reject(request.error);
        request.onsuccess = () => {
          const db = request.result;
          const tx = db.transaction("queue", "readwrite");
          tx.objectStore("queue").put({
            id: "unchanged", entry: { note: "Тест" }, status: "failed",
            files: [{ id: "file", blob: new Blob(["image bytes"]) }],
          });
          tx.oncomplete = () => { db.close(); resolve(); };
          tx.onabort = () => reject(tx.error);
        };
      });
    });
    await expect.poll(() => page.evaluate(() => caches.keys())).toContain("neroops-shell-v2");
    worker = readFileSync("public/sw.js", "utf8");
    await page.evaluate(async () => { await (await navigator.serviceWorker.ready).update(); });
    await expect.poll(() => page.evaluate(() => caches.keys())).toEqual(["neroops-shell-v3"]);
    await page.reload();
    const item = await page.evaluate(async () => new Promise((resolve, reject) => {
      const db = indexedDB.open("neroops", 1);
      db.onsuccess = () => {
        const read = db.result.transaction("queue").objectStore("queue").get("unchanged");
        read.onsuccess = async () => resolve([read.result.entry.note, await read.result.files[0].blob.text()]);
        read.onerror = () => reject(read.error);
      };
    }));
    expect(item).toEqual(["Тест", "image bytes"]);
  } finally {
    server.close();
    server.closeAllConnections();
  }
});
