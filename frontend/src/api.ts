import { diaryFetch } from "./session";
import { validDiaryZone } from "./utils";
import { cacheEntries, completeQueueItem, getCachedEntries, getQueue, setMeta, updateQueue } from "./db";
import type { Bootstrap, Entry, HealthReport, Pet, QueueItem, Summary } from "./types";

function conditional(version?: number): Record<string, string> {
  return version == null ? {} : { "If-Match": `"${version}"` };
}

class SyncConflict extends Error {}

async function checkResponse(response: Response) {
  if (response.ok) return;
  if (response.status === 409 && response.url.includes("/api/v1/exercises")) {
    throw new Error("Упражнение с таким названием уже есть.");
  }
  if ([409, 410, 412, 428].includes(response.status)) {
    throw new SyncConflict("Данные изменились или устарели. Сохраните свой вариант, обновите дневник и сверьте изменения.");
  }
  if ([401, 403].includes(response.status)) throw new Error("Проверьте доступ и войдите заново.");
  const body = await response.json().catch(() => ({ detail: response.statusText }));
  throw new Error(typeof body.detail === "string" ? body.detail : JSON.stringify(body.detail));
}

export async function request<T>(path: string, options?: RequestInit, readHeaders?: (headers: Headers) => void): Promise<T> {
  const response = await diaryFetch(`/api/v1${path}`, {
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
    setMeta("timezone", validDiaryZone(bootstrap.timezone) ?? null),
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

export async function updateEntry(
  id: string,
  changes: Pick<Entry, "occurred_at" | "note" | "payload">,
  version?: number,
): Promise<Entry> {
  // A timeout does not tell us whether the server committed the edit.
  // Only the winning promise can update local data and dismiss the modal.
  const controller = new AbortController();
  let timer: ReturnType<typeof setTimeout> | undefined;
  const deadline = new Promise<never>((_, reject) => {
    timer = setTimeout(() => {
      reject(new Error("Нет подтверждения. Сервер мог сохранить изменения. Скопируйте правки и сверьте запись после обновления дневника."));
      controller.abort();
    }, 20_000);
  });
  try {
    return await Promise.race([
      request<Entry>(`/entries/${id}`, {
        method: "PATCH",
        headers: conditional(version),
        body: JSON.stringify(changes),
        signal: controller.signal,
      }),
      deadline,
    ]);
  } finally {
    clearTimeout(timer);
  }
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
  const response = await diaryFetch(`/api/v1/entries/${entryId}/attachments`, {
    method: "POST",
    headers: { "X-Attachment-ID": attachmentId, ...conditional(version) },
    body: form,
  });
  await checkResponse(response);
  const tag = response.headers.get("ETag")?.match(/^"(\d+)"$/);
  if (tag) return Number(tag[1]);
  if (version != null) throw new Error("Нет версии вложения. Обновите дневник.");
}

function pauseReason(bootstrap: Bootstrap, item: QueueItem): string | undefined {
  if (bootstrap.pet.id !== item.entry.pet_id) return "Откройте исходный дневник для отправки записи.";
  if (bootstrap.capabilities?.safe_retries !== true) return "Обновите сервер. Запись осталась на устройстве.";
}

export async function serverVersion(item: QueueItem): Promise<Entry | null> {
  const bootstrap = await request<Bootstrap>("/bootstrap", { cache: "no-store" });
  const pause = pauseReason(bootstrap, item);
  if (pause) throw new Error(pause);
  const response = await diaryFetch(`/api/v1/entries/${encodeURIComponent(item.id)}`, { cache: "no-store" });
  if (response.status === 404) return null;
  await checkResponse(response);
  const entry: Entry = await response.json();
  if (entry.id !== item.id || entry.pet_id !== item.entry.pet_id)
    throw new Error("Проверьте, что открыт нужный дневник.");
  return entry;
}

export async function syncQueue(bootstrap: Bootstrap, onChange?: () => void): Promise<void> {
  if (!navigator.onLine) return;
  const queue = await getQueue();
  for (const item of queue) {
    if (item.reviewId) continue;
    const pause = pauseReason(bootstrap, item);
    if (pause) {
      await updateQueue({ ...item, error: pause });
      onChange?.();
      continue;
    }
    // Deletions before the migration have no tombstone. A new server
    // cannot tell a lost response on the old API from a deleted record.
    if (item.status !== "pending" && !item.safeAttempt) {
      await updateQueue({
        ...item, status: "failed", reviewId: crypto.randomUUID(),
        error: "Результат отправки до обновления неизвестен. Сверьте запись.",
      });
      onChange?.();
      continue;
    }
    const syncing: QueueItem = { ...item, status: "syncing", error: undefined, safeAttempt: true };
    if (!await updateQueue(syncing)) continue;
    onChange?.();
    try {
      let serverEntry = await createEntry(item.entry);
      let version = serverEntry.version;
      for (const file of item.files) {
        version = await uploadAttachment(item.entry.id, file.id, file.blob, file.name, version);
      }
      if (item.files.length > 0) {
        const response = await diaryFetch(`/api/v1/entries/${encodeURIComponent(item.id)}`, { cache: "no-store" });
        if (response.status === 404) throw new SyncConflict("Запись исчезла после отправки. Сверьте её. Файлы остались на устройстве.");
        await checkResponse(response);
        serverEntry = await response.json() as Entry;
      }
      if (serverEntry.id !== item.id || serverEntry.pet_id !== item.entry.pet_id)
        throw new SyncConflict("Сервер вернул другую запись. Проверьте, что открыт нужный дневник.");
      if (item.files.some((file) => !serverEntry.attachments?.some((attachment) => attachment.id === file.id)))
        throw new SyncConflict("Сервер не подтвердил все вложения. Сверьте запись. Файлы остались на устройстве.");
      await completeQueueItem(item.id, serverEntry);
    } catch (error) {
      await updateQueue({
        ...syncing,
        status: "failed",
        reviewId: error instanceof SyncConflict ? crypto.randomUUID() : undefined,
        error: error instanceof Error ? error.message : "Ошибка синхронизации",
      });
    }
    onChange?.();
  }
}
