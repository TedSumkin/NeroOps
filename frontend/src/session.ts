type Login = { enabled: boolean; id?: string; email?: string; expires?: number };
const marker = "neroops-login";
const previous = "neroops-offline-tab";
let identity: Login | undefined;
let generation: string | null;
let locked = false;

function forget() {
  sessionStorage.removeItem(previous);
  if (generation === localStorage.getItem(marker)) localStorage.removeItem(marker);
}

function lock() {
  if (locked) return;
  locked = true;
  document.body.hidden = true;
  forget();
  location.reload();
}

export function currentAccount() {
  return identity;
}

export function diaryDatabase() {
  return identity?.id ? "neroops-" + identity.id : "neroops";
}

// Switching accounts always reloads the document. Old effects and in-flight
// requests retain their original DB name and cannot follow a replacement cookie.
export function switchAccount() {
  locked = true;
  document.body.hidden = true;
  sessionStorage.removeItem(previous);
  localStorage.setItem(marker, crypto.randomUUID());
  location.reload();
}

export function protectedUrl(path: string) {
  if (!identity?.id) return path;
  const url = new URL(path, location.origin);
  url.searchParams.set("account", identity.id);
  return url.pathname + url.search + url.hash;
}

export async function diaryFetch(path: string, init?: RequestInit) {
  if (locked) throw new Error("Войдите заново.");
  if (!identity?.id) {
    const reply = await fetch(path, init);
    if (identity && [401, 403].includes(reply.status)) lock();
    return reply;
  }
  const headers = new Headers(init?.headers);
  headers.set("X-NeroOps-Client", "web");
  headers.set("X-NeroOps-Account", identity.id);
  const reply = await fetch(path, { ...init, headers, cache: "no-store", redirect: "error" });
  if ([401, 403].includes(reply.status)) {
    lock();
    throw new Error("Войдите заново.");
  }
  return reply;
}

export async function accountAction(action: string, data: Record<string, string> = {}) {
  const result = await fetch("/api/v1/auth/" + action, {
    method: "POST", cache: "no-store", redirect: "error",
    headers: {
      "Content-Type": "application/json",
      "X-NeroOps-Client": "web",
      ...(identity?.id ? { "X-NeroOps-Account": identity.id } : {}),
    },
    body: JSON.stringify(data),
  });
  if (result.ok) return;
  if (result.status === 429) throw new Error("Много попыток. Повторите через 15 минут.");
  if ([401, 403].includes(result.status) && identity?.id) return lock();
  if (result.status === 401) throw new Error("Проверьте почту и пароль.");
  if (result.status === 400) throw new Error(action === "change-password" ?
    "Проверьте текущий пароль." : "Проверьте код или запросите новый.");
  if (result.status === 422) throw new Error("Проверьте адрес и длину пароля.");
  throw new Error("Не удалось выполнить запрос. Повторите позже.");
}

async function checkSession(): Promise<Login | null> {
  let result: Response;
  try {
    result = await fetch("/api/v1/auth/status", { cache: "no-store", redirect: "error" });
  } catch (error) {
    if (error instanceof TypeError) return null;
    throw error;
  }
  if ([502, 503, 504].includes(result.status)) return null;
  if ([401, 403].includes(result.status)) {
    forget();
    throw new Error("Войдите заново.");
  }
  // Old owner servers predate /auth. Never fall back to their cache for a
  // known email deployment during an outage.
  if (result.status === 404 && (!generation || generation === "owner")) return { enabled: false };
  if (!result.ok) throw new Error("Не удалось проверить доступ.");
  return result.json();
}

export async function stillSignedIn(): Promise<boolean> {
  if (!identity?.id || locked) return false;
  try {
    const login = await checkSession();
    if (!login) return false;
    if (!login.enabled || login.id !== identity.id || !login.expires ||
        login.expires <= Date.now() / 1000 || generation !== localStorage.getItem(marker)) {
      lock();
      return false;
    }
    return true;
  } catch {
    if (generation !== localStorage.getItem(marker)) lock();
    return false;
  }
}

export async function restoreSession(): Promise<Login> {
  generation = localStorage.getItem(marker);
  const login = await checkSession();
  if (generation !== localStorage.getItem(marker)) {
    location.reload();
    throw new Error("Сеанс изменился.");
  }
  if (login === null) {
    const saved = JSON.parse(sessionStorage.getItem(previous) || "null");
    if (generation === "owner") identity = { enabled: false };
    else if (generation && saved?.generation === generation && saved.enabled === true &&
        saved.id && saved.expires > Date.now() / 1000) identity = saved;
    else throw new Error("Не удалось проверить доступ.");
    return identity!;
  }
  sessionStorage.removeItem(previous);
  if (login.enabled === false) {
    generation = "owner";
    localStorage.setItem(marker, generation);
  } else if (login.enabled === true) {
    if (!generation || generation === "owner") {
      generation = crypto.randomUUID();
      localStorage.setItem(marker, generation);
    }
    if (login.id) {
      if (!login.expires || login.expires <= Date.now() / 1000) throw new Error("Сеанс истёк.");
      sessionStorage.setItem(previous, JSON.stringify({
        id: login.id, enabled: true, expires: login.expires, generation,
      }));
    }
  } else {
    throw new Error("Не удалось проверить доступ.");
  }
  identity = login;
  return login;
}
