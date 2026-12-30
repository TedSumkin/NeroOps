import { afterEach, expect, it, vi } from "vitest";
import { fetchAllEntries, fetchBootstrap } from "./api";
import { cacheEntries, setMeta } from "./db";

vi.mock("./db", () => ({
  cacheEntries: vi.fn(),
  setMeta: vi.fn(),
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

it("does not mix differing revisions even when all UUIDs remain the same", async () => {
  vi.stubGlobal("fetch", vi.fn(async (url: string) => {
    if (url.endsWith("/ids")) return Response.json(history.map((entry) => entry.id));
    const first = url.endsWith("offset=0");
    const items = first ? history.slice(0, 200) : history.slice(200);
    return Response.json({ items, total: 201, revision: first ? 3 : 4 });
  }));
  await expect(fetchAllEntries()).rejects.toThrow("История изменилась");
  expect(cacheEntries).not.toHaveBeenCalled();
});

it("retries if a change happened after the last page but before the identity snapshot", async () => {
  vi.stubGlobal("fetch", vi.fn(async (url: string) => {
    if (url.endsWith("/ids")) return Response.json(history.map((entry) => entry.id),
      { headers: { "X-Diary-Revision": "4" } });
    const items = url.endsWith("offset=0") ? history.slice(0, 200) : history.slice(200);
    return Response.json({ items, total: 201, revision: 3 });
  }));
  await expect(fetchAllEntries()).rejects.toThrow("История изменилась");
  expect(cacheEntries).not.toHaveBeenCalled();
});

it("sends the original strong version with all changes and handles 204", async () => {
  const { updateEntry, deleteEntry, updatePet, uploadAttachment } = await import("./api");
  const fetch = vi.fn()
    .mockResolvedValueOnce(Response.json({ version: 3 }))
    .mockResolvedValueOnce(Response.json({ version: 4 }))
    .mockResolvedValueOnce(Response.json({}, { headers: { ETag: '"5"' } }))
    .mockResolvedValueOnce(new Response(null, { status: 204 }));
  vi.stubGlobal("fetch", fetch);
  await updateEntry("id", { note: null, occurred_at: "2026-01-09T01:00:00Z", payload: {} }, 2);
  await updatePet({ name: "Name", species: "dog", breed: null, birth_date: null }, 3);
  expect(await uploadAttachment("id", "photo", new Blob(["image"]), "pic.png", 4)).toEqual(5);
  await deleteEntry("id", 5);
  expect(fetch.mock.calls.map(([, init]) => init.headers["If-Match"])).toEqual(['"2"', '"3"', '"4"', '"5"']);
});

it.each([412, 428])("preserves edits and provides a recovery action for %s", async (status) => {
  const { updateEntry } = await import("./api");
  vi.stubGlobal("fetch", async () => new Response("proxy", { status }));
  await expect(updateEntry("id", { note: "my draft", occurred_at: "", payload: {} }, 2))
    .rejects.toThrow(/обновите/i);
});

it.each([
  ["Europe/Moscow", "Europe/Moscow"],
  [undefined, null],
  ["Bad/Zone", null],
  [123, null],
])("saves a usable diary timezone or falls back to device time for %s", async (timezone, expected) => {
  vi.stubGlobal("fetch", async () => Response.json({
    pet: { id: "pet" }, timezone, recent_entries: [], entry_types: [],
  }));
  await fetchBootstrap();
  expect(setMeta).toHaveBeenCalledWith("timezone", expected);
});
