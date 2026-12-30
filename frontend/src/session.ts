type Login = { enabled: boolean; id?: string; email?: string; expires?: number };
const marker = "neroops-login";
const previous = "neroops-offline-tab";
let identity: Login | undefined;

export function currentAccount() {
  return identity;
}

export function diaryDatabase() {
  return identity?.id ? "neroops-" + identity.id : "neroops";
}

// Switching accounts always reloads the document. Old effects and in-flight
// requests retain their original DB name and cannot follow a replacement cookie.
export function switchAccount() {
  sessionStorage.removeItem(previous);
  localStorage.setItem(marker, crypto.randomUUID());
  location.reload();
}

export function protectedUrl(path: string) {
  return identity?.id ? path + "?account=" + encodeURIComponent(identity.id) : path;
}

export async function diaryFetch(path: string, init?: RequestInit) {
  if (!identity?.id) return fetch(path, init);
  const headers = new Headers(init?.headers);
  headers.set("X-NeroOps-Client", "web");
  headers.set("X-NeroOps-Account", identity.id);
  const reply = await fetch(path, { ...init, headers, cache: "no-store", redirect: "error" });
  if ([401, 403].includes(reply.status)) {
    sessionStorage.removeItem(previous);
    location.reload();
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
  if (result.status === 401 && identity?.id) return switchAccount();
  if (result.status === 401) throw new Error("Проверьте почту и пароль.");
  if (result.status === 400) throw new Error(action === "change-password" ?
    "Проверьте текущий пароль." : "Проверьте код или запросите новый.");
  if (result.status === 422) throw new Error("Проверьте адрес и длину пароля.");
  throw new Error("Не удалось выполнить запрос. Повторите позже.");
}

export async function restoreSession(): Promise<Login> {
  const generation = localStorage.getItem(marker);
  let login: Login;
  try {
    const result = await fetch("/api/v1/auth/status", { cache: "no-store", redirect: "error" });
    // Old owner servers predate /auth. A known email deployment never falls
    // back to the owner's cache on a missing endpoint.
    if (result.status === 404 && (!generation || generation === "owner")) login = { enabled: false };
    else {
      if (!result.ok) throw new Error("Не удалось проверить доступ.");
      login = await result.json();
    }
  } catch (error) {
    const saved = JSON.parse(sessionStorage.getItem(previous) || "null");
    if (error instanceof TypeError && saved?.generation === generation &&
        saved.expires > Date.now() / 1000) {
      identity = saved;
      return saved;
    }
    if (error instanceof TypeError && generation === "owner") return { enabled: false };
    throw error;
  }
  if (generation !== localStorage.getItem(marker)) {
    location.reload();
    throw new Error("Сеанс изменился.");
  }
  sessionStorage.removeItem(previous);
  if (login.enabled === false) {
    localStorage.setItem(marker, "owner");
  } else if (login.enabled === true) {
    if (!generation || generation === "owner") localStorage.setItem(marker, crypto.randomUUID());
    if (login.id) {
      if (!login.expires || login.expires <= Date.now() / 1000) throw new Error("Сеанс истёк.");
      sessionStorage.setItem(previous, JSON.stringify({
        id: login.id, enabled: true, expires: login.expires, generation: localStorage.getItem(marker),
      }));
    }
  } else {
    throw new Error("Не удалось проверить доступ.");
  }
  identity = login;
  return login;
}
