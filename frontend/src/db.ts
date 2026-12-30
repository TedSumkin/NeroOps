import { diaryDatabase } from "./session";
import type { Entry, QueueItem } from "./types";


const DB_VERSION = 1;
const ENTRY_STORE = "entries";
const QUEUE_STORE = "queue";
const META_STORE = "meta";

function openDatabase(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(diaryDatabase(), DB_VERSION);
    request.onerror = () => reject(request.error);
    request.onsuccess = () => resolve(request.result);
    request.onupgradeneeded = () => {
      const db = request.result;
      if (!db.objectStoreNames.contains(ENTRY_STORE)) {
        const entries = db.createObjectStore(ENTRY_STORE, { keyPath: "id" });
        entries.createIndex("occurred_at", "occurred_at");
      }
      if (!db.objectStoreNames.contains(QUEUE_STORE)) {
        db.createObjectStore(QUEUE_STORE, { keyPath: "id" });
      }
      if (!db.objectStoreNames.contains(META_STORE)) {
        db.createObjectStore(META_STORE);
      }
    };
  });
}

function requestResult<T>(request: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

export async function cacheEntries(entries: Entry[], deletedIds: string[] = []): Promise<void> {
  const db = await openDatabase();
  const transaction = db.transaction([ENTRY_STORE, QUEUE_STORE], "readwrite");
  const store = transaction.objectStore(ENTRY_STORE);
  const pending = transaction.objectStore(QUEUE_STORE).getAllKeys();
  return new Promise<void>((resolve, reject) => {
    transaction.oncomplete = () => resolve();
    transaction.onabort = () => reject(transaction.error);
    pending.onsuccess = () => {
      const queued = new Set(pending.result);
      for (const id of deletedIds) {
        if (!queued.has(id)) store.delete(id);
      }
      for (const entry of entries) {
        if (!queued.has(entry.id)) store.put({ ...entry, sync_status: "synced" });
      }
    };
  });
}

export async function cacheEntry(entry: Entry): Promise<void> {
  const db = await openDatabase();
  await requestResult(db.transaction(ENTRY_STORE, "readwrite").objectStore(ENTRY_STORE).put(entry));
}

export async function removeCachedEntry(id: string): Promise<void> {
  const db = await openDatabase();
  await requestResult(db.transaction(ENTRY_STORE, "readwrite").objectStore(ENTRY_STORE).delete(id));
}

export async function getCachedEntries(): Promise<Entry[]> {
  const db = await openDatabase();
  const entries = await requestResult(
    db.transaction(ENTRY_STORE, "readonly").objectStore(ENTRY_STORE).getAll(),
  );
  return entries.sort(
    (left, right) => new Date(right.occurred_at).getTime() - new Date(left.occurred_at).getTime(),
  );
}

function committed(transaction: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    transaction.oncomplete = () => resolve();
    transaction.onabort = () => reject(transaction.error);
  });
}

function putQueueItem(transaction: IDBTransaction, item: QueueItem): void {
  transaction.objectStore(QUEUE_STORE).put(item);
  transaction.objectStore(ENTRY_STORE).put({
    ...item.entry,
    sync_status: item.status,
    sync_error: item.error,
    sync_review: item.reviewId,
  });
}

export async function enqueue(item: QueueItem, meta?: { key: string; value: unknown }): Promise<void> {
  const db = await openDatabase();
  const stores = [QUEUE_STORE, ENTRY_STORE];
  if (meta) stores.push(META_STORE);
  const transaction = db.transaction(stores, "readwrite");
  putQueueItem(transaction, item);
  if (meta) transaction.objectStore(META_STORE).put(meta.value, meta.key);
  return committed(transaction);
}

export async function getQueue(): Promise<QueueItem[]> {
  const db = await openDatabase();
  return requestResult(db.transaction(QUEUE_STORE, "readonly").objectStore(QUEUE_STORE).getAll());
}

export async function queuedEntry(id: string): Promise<QueueItem | undefined> {
  const db = await openDatabase();
  return requestResult(db.transaction(QUEUE_STORE).objectStore(QUEUE_STORE).get(id));
}

export async function updateQueue(item: QueueItem): Promise<boolean> {
  const db = await openDatabase();
  const transaction = db.transaction([QUEUE_STORE, ENTRY_STORE], "readwrite");
  let updated = false;
  const current = transaction.objectStore(QUEUE_STORE).get(item.id);
  current.onsuccess = () => {
    // A snapshot taken at the start of a sync must not recreate a draft
    // the owner has since discarded or put under manual review.
    if (!current.result || current.result.reviewId) return;
    putQueueItem(transaction, item);
    updated = true;
  };
  await committed(transaction);
  return updated;
}

export async function resolveReview(item: QueueItem, server: Entry | null, makeCopy: boolean) {
  if (!item.reviewId || (server && (server.id !== item.id || server.pet_id !== item.entry.pet_id)))
    throw new Error("Проверьте, что открыт нужный дневник.");
  const db = await openDatabase();
  const transaction = db.transaction([QUEUE_STORE, ENTRY_STORE], "readwrite");
  const queue = transaction.objectStore(QUEUE_STORE);
  const entries = transaction.objectStore(ENTRY_STORE);
  const current = queue.get(item.id);
  current.onsuccess = () => {
    if (current.result?.reviewId !== item.reviewId) {
      transaction.abort();
      return;
    }
    queue.delete(item.id);
    if (server) entries.put({ ...server, sync_status: "synced" });
    else entries.delete(item.id);
    if (!makeCopy) return;
    const { pet_id, type, occurred_at, note, payload } = item.entry;
    const id = crypto.randomUUID();
    putQueueItem(transaction, {
      id, status: "pending",
      entry: { id, pet_id, type, occurred_at, note, payload, attachments: [] },
      files: item.files.map((file) => ({ ...file, id: crypto.randomUUID() })),
    });
  };
  return committed(transaction);
}

export async function completeQueueItem(id: string, serverEntry: Entry): Promise<void> {
  const db = await openDatabase();
  const transaction = db.transaction([QUEUE_STORE, ENTRY_STORE], "readwrite");
  transaction.objectStore(QUEUE_STORE).delete(id);
  transaction.objectStore(ENTRY_STORE).put({ ...serverEntry, sync_status: "synced" });
  return committed(transaction);
}

export async function discardQueueItem(id: string): Promise<void> {
  const db = await openDatabase();
  const transaction = db.transaction([QUEUE_STORE, ENTRY_STORE], "readwrite");
  transaction.objectStore(QUEUE_STORE).delete(id);
  transaction.objectStore(ENTRY_STORE).delete(id);
  return committed(transaction);
}

export async function setMeta<T>(key: string, value: T): Promise<void> {
  const db = await openDatabase();
  await requestResult(db.transaction(META_STORE, "readwrite").objectStore(META_STORE).put(value, key));
}

export async function getMeta<T>(key: string): Promise<T | undefined> {
  const db = await openDatabase();
  return requestResult(db.transaction(META_STORE, "readonly").objectStore(META_STORE).get(key));
}

export interface WalkDraft {
  id: string;
  started: number;
  ended?: number;
}

export function getWalk(petId: string): Promise<WalkDraft | undefined> {
  return getMeta<WalkDraft>(`walk:${petId}`);
}

type WalkAction =
  | { type: "start" }
  | { type: "stop" | "discard"; draft: WalkDraft }
  | { type: "save"; draft: WalkDraft; minutes: number };

// Check the snapshot and commit the draft or the finished queue item atomically.
// Another tab may already have saved, cancelled, or started a different walk.
export async function changeWalk(petId: string, action: WalkAction): Promise<void> {
  const now = Date.now();
  const key = `walk:${petId}`;
  const db = await openDatabase();
  const tx = db.transaction([META_STORE, QUEUE_STORE, ENTRY_STORE], "readwrite");
  const meta = tx.objectStore(META_STORE);
  const read = meta.get(key);
  let error = "Прогулка изменилась в другой вкладке. Проверьте её ещё раз.";
  read.onsuccess = () => {
    const draft: WalkDraft | undefined = read.result;
    if (action.type === "start") {
      if (draft) return tx.abort();
      meta.put({ id: crypto.randomUUID(), started: now }, key);
      return;
    }
    if (!draft || draft.id !== action.draft.id || draft.ended !== action.draft.ended) return tx.abort();
    if (action.type === "stop") {
      if (draft.ended !== undefined) return tx.abort();
      if (now < draft.started) {
        error = "Время окончания раньше начала. Проверьте часы.";
        return tx.abort();
      }
      meta.put({ ...draft, ended: now }, key);
      return;
    }
    if (action.type === "save") {
      if (draft.ended === undefined) return tx.abort();
      if (!Number.isInteger(action.minutes) || action.minutes < 1 || action.minutes > 1440) {
        error = "Укажите от 1 до 1440 минут.";
        return tx.abort();
      }
      putQueueItem(tx, {
        id: draft.id,
        entry: {
          id: draft.id,
          pet_id: petId,
          type: "walk",
          occurred_at: new Date(draft.started).toISOString(),
          payload: { ended_at: new Date(draft.ended).toISOString(), duration_minutes: action.minutes },
          attachments: [],
          note: null,
        },
        status: "pending",
        files: [],
      });
    }
    meta.delete(key);
  };
  try {
    await committed(tx);
  } catch (cause) {
    throw cause ?? new Error(error);
  } finally {
    db.close();
  }
}
