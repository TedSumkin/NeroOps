import { diaryDatabase } from "./session";
import { withDiary, type DiaryStorage } from "./privateStore";
import type { Entry, QueueItem } from "./types";

function diary<T>(action: (storage: DiaryStorage) => Promise<T>) {
  return withDiary(diaryDatabase(), action);
}

type Changes = Parameters<DiaryStorage["write"]>[0];

function putQueueItem(item: QueueItem): Changes {
  return [
    ["queue", item.id, item],
    ["entries", item.id, {
      ...item.entry,
      sync_status: item.status,
      sync_error: item.error,
      sync_review: item.reviewId,
    }],
  ];
}

export function cacheEntries(entries: Entry[], deletedIds: string[] = []): Promise<void> {
  return diary(async storage => {
    const queued = new Set(await storage.keys("queue"));
    const changes: Changes = [];
    for (const id of deletedIds) {
      if (!queued.has(id)) changes.push(["entries", id]);
    }
    for (const entry of entries) {
      if (!queued.has(entry.id))
        changes.push(["entries", entry.id, { ...entry, sync_status: "synced" }]);
    }
    await storage.write(changes);
  });
}

export function cacheEntry(entry: Entry): Promise<void> {
  return diary(storage => storage.write([["entries", entry.id, entry]]));
}

export function removeCachedEntry(id: string): Promise<void> {
  return diary(storage => storage.write([["entries", id]]));
}

export async function getCachedEntries(): Promise<Entry[]> {
  const entries = await diary(storage => storage.all<Entry>("entries"));
  return entries.sort(
    (left, right) => new Date(right.occurred_at).getTime() - new Date(left.occurred_at).getTime(),
  );
}

export function enqueue(item: QueueItem, meta?: { key: string; value: unknown }): Promise<void> {
  // A recorded dose and the handled reminder must commit or roll back together.
  const changes = putQueueItem(item);
  if (meta) changes.push(["meta", meta.key, meta.value]);
  return diary(storage => storage.write(changes));
}

export function getQueue(): Promise<QueueItem[]> {
  return diary(storage => storage.all<QueueItem>("queue"));
}

export function queuedEntry(id: string): Promise<QueueItem | undefined> {
  return diary(storage => storage.get<QueueItem>("queue", id));
}

export function updateQueue(item: QueueItem): Promise<boolean> {
  return diary(async storage => {
    const current = await storage.get<QueueItem>("queue", item.id);
    // A snapshot taken at the start of a sync must not recreate a draft
    // the owner has since discarded or put under manual review.
    if (!current || current.reviewId) return false;
    await storage.write(putQueueItem(item));
    return true;
  });
}

export async function resolveReview(item: QueueItem, server: Entry | null, makeCopy: boolean) {
  if (!item.reviewId || (server && (server.id !== item.id || server.pet_id !== item.entry.pet_id)))
    throw new Error("Проверьте, что открыт нужный дневник.");
  return diary(async storage => {
    const current = await storage.get<QueueItem>("queue", item.id);
    if (current?.reviewId !== item.reviewId) throw new Error("Сверка уже изменилась.");
    const changes: Changes = [
      ["queue", item.id],
      ["entries", item.id, server ? { ...server, sync_status: "synced" } : undefined],
    ];
    if (makeCopy) {
      const { pet_id, type, occurred_at, note, payload } = item.entry;
      const id = crypto.randomUUID();
      changes.push(...putQueueItem({
        id, status: "pending",
        entry: { id, pet_id, type, occurred_at, note, payload, attachments: [] },
        files: item.files.map((file) => ({ ...file, id: crypto.randomUUID() })),
      }));
    }
    await storage.write(changes);
  });
}

export function completeQueueItem(id: string, serverEntry: Entry): Promise<void> {
  return diary(storage => storage.write([
    ["queue", id],
    ["entries", serverEntry.id, { ...serverEntry, sync_status: "synced" }],
  ]));
}

export function discardQueueItem(id: string): Promise<void> {
  return diary(storage => storage.write([["queue", id], ["entries", id]]));
}

export function setMeta<T>(key: string, value: T): Promise<void> {
  return diary(storage => storage.write([["meta", key, value]]));
}

export function getMeta<T>(key: string): Promise<T | undefined> {
  return diary(storage => storage.get<T>("meta", key));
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
export function changeWalk(petId: string, action: WalkAction): Promise<void> {
  const now = Date.now();
  const key = `walk:${petId}`;
  return diary(async storage => {
    const draft = await storage.get<WalkDraft>("meta", key);
    const stale = new Error("Прогулка изменилась в другой вкладке. Проверьте её ещё раз.");
    if (action.type === "start") {
      if (draft) throw stale;
      return storage.write([["meta", key, { id: crypto.randomUUID(), started: now }]]);
    }
    if (!draft || draft.id !== action.draft.id || draft.ended !== action.draft.ended) throw stale;
    if (action.type === "stop") {
      if (draft.ended !== undefined) throw stale;
      if (now < draft.started) throw new Error("Время окончания раньше начала. Проверьте часы.");
      return storage.write([["meta", key, { ...draft, ended: now }]]);
    }
    const changes: Changes = [["meta", key]];
    if (action.type === "save") {
      if (draft.ended === undefined) throw stale;
      if (!Number.isInteger(action.minutes) || action.minutes < 1 || action.minutes > 1440)
        throw new Error("Укажите от 1 до 1440 минут.");
      changes.push(...putQueueItem({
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
      }));
    }
    await storage.write(changes);
  });
}
