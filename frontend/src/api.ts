import { cacheEntries, completeQueueItem, getCachedEntries, getQueue, setMeta, updateQueue } from "./db";
import type { Bootstrap, Entry, HealthReport, Pet, QueueItem, Summary } from "./types";

function conditional(version?: number): Record<string, string> {
  return version == null ? {} : { "If-Match": `"${version}"` };
}

async function checkResponse(response: Response) {
  if (response.ok) return;
  if ([409, 410, 412, 428].includes(response.status)) {
    throw new Error("Данные изменились или устарели. Сохраните свой вариант, обновите дневник и сверьте изменения.");
  }
  if ([401, 403].includes(response.status)) throw new Error("Проверьте доступ и войдите заново.");
  const body = await response.json().catch(() => ({ detail: response.statusText }));
  throw new Error(typeof body.detail === "string" ? body.detail : JSON.stringify(body.detail));
}

async function request<T>(path: string, options?: RequestInit, readHeaders?: (headers: Headers) => void): Promise<T> {
  const response = await fetch(`/api/v1${path}`, {
    ...options,
    headers: {
      "Content-Type": "application/json",
      ...options?.headers,
    },
  });
  await checkResponse(response);
  readHeaders?.(response.headers);
  if (response.status === 204) return undefined as T;
  return response.json() as Promise<T>;
}

export async function checkHealth(): Promise<boolean> {
  try {
    await request<{ status: string }>("/health");
    return true;
  } catch {
    return false;
  }
}

export async function fetchBootstrap(): Promise<Bootstrap> {
  const bootstrap = await request<Bootstrap>("/bootstrap");
  await Promise.all([
    cacheEntries(bootstrap.recent_entries),
    setMeta("pet", bootstrap.pet),
    setMeta("entry_types", bootstrap.entry_types),
  ]);
  return bootstrap;
}

async function readEntryPages(): Promise<Map<string, Entry> | null> {
  const entries = new Map<string, Entry>();
  const limit = 200;
  let total: number | undefined;
  let pagesRead = 0;
  let revision: number | undefined;
  while (true) {
    const page = await request<{ items: Entry[]; total: number; revision?: number }>(
      `/entries?limit=${limit}&offset=${entries.size}`,
    );
    pagesRead += 1;
    if (pagesRead === 1) revision = page.revision;
    if (page.revision !== revision) return null;
    total ??= page.total;
    if (page.total !== total) return null;
    for (const entry of page.items) {
      if (entries.has(entry.id)) return null;
      entries.set(entry.id, entry);
    }
    if (entries.size === total) break;
    if (page.items.length === 0 || entries.size > total) return null;
  }
  if (pagesRead > 1) {
    // Edits between pages can shift offsets without changing the total.
    let sameRevision = true;
    const ids = await request<string[]>("/entries/ids", { cache: "no-store" }, (headers) => {
      sameRevision = revision == null || headers.get("X-Diary-Revision") === String(revision);
    });
    if (!sameRevision || ids.length !== total || new Set(ids).size !== total || ids.some((id) => !entries.has(id))) return null;
  }
  return entries;
}

export async function fetchAllEntries(): Promise<Entry[]> {
  const cached = await getCachedEntries();
  const remote = (await readEntryPages()) ?? (await readEntryPages());
  if (!remote) throw new Error("История изменилась во время загрузки. Повторите синхронизацию.");

  const deletedIds = cached
    .filter((entry) => entry.sync_status === "synced" && !remote.has(entry.id))
    .map((entry) => entry.id);
  const entries = [...remote.values()];
  await cacheEntries(entries, deletedIds);
  return entries;
}

export function createEntry(entry: Entry): Promise<Entry> {
  const { id, pet_id, type, occurred_at, note, payload } = entry;
  return request<Entry>("/entries", {
    method: "POST",
    body: JSON.stringify({ id, pet_id, type, occurred_at, note, payload }),
  });
}

export function deleteEntry(id: string, version?: number): Promise<void> {
  return request<void>(`/entries/${id}`, { method: "DELETE", headers: conditional(version) });
}

export function updateEntry(
  id: string,
  changes: Pick<Entry, "occurred_at" | "note" | "payload">,
  version?: number,
): Promise<Entry> {
  return request<Entry>(`/entries/${id}`, {
    method: "PATCH",
    headers: conditional(version),
    body: JSON.stringify(changes),
  });
}

export function updatePet(pet: Omit<Pet, "id" | "version">, version?: number): Promise<Pet> {
  return request<Pet>("/pet", {
    method: "PATCH",
    headers: conditional(version),
    body: JSON.stringify(pet),
  });
}

export function fetchSummary(from: string, to: string, signal?: AbortSignal): Promise<Summary> {
  return request<Summary>(`/reports/summary?${new URLSearchParams({ from, to })}`, { signal });
}

export function fetchHealthReport(from: string, to: string, signal?: AbortSignal): Promise<HealthReport> {
  return request<HealthReport>(`/reports/health?${new URLSearchParams({ from, to })}`, { signal });
}

export async function uploadAttachment(
  entryId: string,
  attachmentId: string,
  file: Blob,
  filename: string,
  version?: number,
): Promise<number | undefined> {
  const form = new FormData();
  form.append("file", file, filename);
  const response = await fetch(`/api/v1/entries/${entryId}/attachments`, {
    method: "POST",
    headers: { "X-Attachment-ID": attachmentId, ...conditional(version) },
    body: form,
  });
  await checkResponse(response);
  const tag = response.headers.get("ETag")?.match(/^"(\d+)"$/);
  if (tag) return Number(tag[1]);
  if (version != null) throw new Error("Нет версии вложения. Обновите дневник.");
}

export async function syncQueue(onChange?: () => void): Promise<void> {
  if (!navigator.onLine) return;
  const queue = await getQueue();
  for (const item of queue) {
    const syncing: QueueItem = { ...item, status: "syncing", error: undefined };
    await updateQueue(syncing);
    onChange?.();
    try {
      let serverEntry = await createEntry(item.entry);
      let version = serverEntry.version;
      for (const file of item.files) {
        version = await uploadAttachment(item.entry.id, file.id, file.blob, file.name, version);
      }
      if (item.files.length > 0) {
        serverEntry = await request<Entry>(`/entries/${item.entry.id}`);
      }
      await completeQueueItem(item.id, serverEntry);
    } catch (error) {
      await updateQueue({
        ...item,
        status: "failed",
        error: error instanceof Error ? error.message : "Ошибка синхронизации",
      });
    }
    onChange?.();
  }
}
