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
