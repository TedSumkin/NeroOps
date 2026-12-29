import { afterEach, expect, it, vi } from "vitest";
import { fetchAllEntries } from "./api";
import { cacheEntries } from "./db";

vi.mock("./db", () => ({
  cacheEntries: vi.fn(),
  getCachedEntries: async () => [
    { id: "0", sync_status: "synced" },
    { id: "200", sync_status: "synced" },
    { id: "local", sync_status: "pending" },
  ],
}));

const history = Array.from({ length: 201 }, (_, index) => ({ id: String(index) }));

afterEach(() => {
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

it("restarts pagination when another device deletes a row between pages", async () => {
  const remaining = history.slice(1);
  const fetchPage = vi.fn()
    .mockResolvedValueOnce(Response.json({ items: history.slice(0, 200), total: 201 }))
    .mockResolvedValueOnce(Response.json({ items: [], total: 200 }))
    .mockResolvedValueOnce(Response.json({ items: remaining, total: 200 }));
  vi.stubGlobal("fetch", fetchPage);

  await fetchAllEntries();

  expect(fetchPage.mock.calls.map(([url]) => url)).toEqual([
    "/api/v1/entries?limit=200&offset=0",
    "/api/v1/entries?limit=200&offset=200",
    "/api/v1/entries?limit=200&offset=0",
  ]);
  expect(cacheEntries).toHaveBeenCalledExactlyOnceWith(remaining, ["0"]);
});

it("keeps the cache when both attempts return inconsistent IDs at the same total", async () => {
  vi.stubGlobal("fetch", vi.fn(async (url: string) => {
    if (url.endsWith("/ids")) return Response.json(history.map((entry) => entry.id));
    const items = url.endsWith("offset=0") ? history.slice(0, 200) : [{ id: "replacement" }];
    return Response.json({ items, total: 201 });
  }));

  await expect(fetchAllEntries()).rejects.toThrow("История изменилась");
  expect(cacheEntries).not.toHaveBeenCalled();
});
