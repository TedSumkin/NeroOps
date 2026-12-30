import { afterEach, beforeEach, expect, it, vi } from "vitest";

function storage() {
  const map = new Map<string, string>();
  return {
    getItem: (key: string) => map.get(key) ?? null,
    setItem: (key: string, value: string) => map.set(key, value),
    removeItem: (key: string) => map.delete(key),
  };
}

const now = Date.now();
const account = { id: "alice", enabled: true, expires: Math.floor(now / 1000) + 120 };
const owner = { enabled: false };

beforeEach(() => {
  vi.stubGlobal("sessionStorage", storage());
  vi.stubGlobal("localStorage", storage());
  vi.stubGlobal("location", { reload: vi.fn() });
  vi.stubGlobal("document", { body: { hidden: false } });
  vi.useFakeTimers();
  vi.setSystemTime(now);
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

async function reload(data: typeof account | typeof owner | number) {
  vi.resetModules();
  vi.stubGlobal("fetch", async () => {
    if (data === 0) throw new TypeError("offline");
    if (typeof data === "number") return new Response(null, { status: data });
    return Response.json(data);
  });
  return (await import("./session")).restoreSession();
}

for (const login of [account, owner]) {
  const mode = login.enabled ? "account" : "owner";
  for (const code of [502, 503, 504, 0]) {
    it(`allows only a previously confirmed ${mode} during a ${code} outage`, async () => {
      await expect(reload(code)).rejects.toThrow();
      await reload(login);
      await expect(reload(code)).resolves.toMatchObject(login);
      localStorage.setItem("neroops-login", "new generation");
      await expect(reload(code)).rejects.toThrow();
    });
  }
  for (const code of [401, 403]) {
    it(`does not restore rejected ${mode} after ${code} and offline reload`, async () => {
      await reload(login);
      await expect(reload(code)).rejects.toThrow();
      await expect(reload(0)).rejects.toThrow();
      await expect(reload(503)).rejects.toThrow();
    });
  }
}

it("does not extend the offline lifetime across repeated gateway failures", async () => {
  await reload(account);
  await reload(503);
  vi.advanceTimersByTime(120000);
  await expect(reload(0)).rejects.toThrow();
});
