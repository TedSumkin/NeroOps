// Keep the key and the journal in the same origin and database. The browser
// persists the non-extractable CryptoKey via structured clone, never raw bytes.
type Store = "entries" | "queue" | "meta";
type Item = { id: string; iv: Uint8Array<ArrayBuffer>; data: ArrayBuffer; parts?: Blob[] };
type Change = [Store, string, unknown?];
const stores: Store[] = ["entries", "queue", "meta"];
const utf8 = new TextEncoder();

function request<T>(op: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    op.onsuccess = () => resolve(op.result);
    op.onerror = () => reject(op.error);
  });
}

function open(name: string): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const op = indexedDB.open(name, 2);
    let blocked = false;
    op.onerror = () => reject(op.error);
    op.onblocked = () => {
      blocked = true;
      reject(new Error("Закройте старые вкладки NeroOps и обновите страницу."));
    };
    op.onupgradeneeded = () => {
      const db = op.result;
      for (const store of stores) {
        if (!db.objectStoreNames.contains(store))
          db.createObjectStore(store, store === "meta" ? undefined : { keyPath: "id" });
      }
      db.createObjectStore("security").add("legacy", "format");
    };
    op.onsuccess = () => {
      const db = op.result;
      db.onversionchange = () => db.close();
      if (blocked) db.close();
      else resolve(db);
    };
  });
}

function commit(db: IDBDatabase, write: (tx: IDBTransaction) => void): Promise<void> {
  return new Promise((resolve, reject) => {
    const tx = db.transaction([...stores, "security"], "readwrite");
    tx.oncomplete = () => resolve();
    tx.onabort = () => reject(tx.error ?? new Error("Запись отменена"));
    try {
      write(tx);
    } catch (error) {
      tx.abort();
      reject(error);
    }
  });
}

type FileRef = { blob: Blob; [name: string]: unknown };
type SavedFile = { blob: { type: string; name?: string; modified?: number }; [name: string]: unknown };

function fail(message = "Не удалось открыть защищённое хранилище. Не очищайте данные приложения."): never {
  window.dispatchEvent(new CustomEvent("neroops-storage-error", { detail: message }));
  throw new Error(message);
}

export class DiaryStorage {
  // This handle lives only for the duration of a single exclusive Web Lock.
  private verified = new Set<string>();

  constructor(private db: IDBDatabase, private key: CryptoKey) {}

  private params(store: string, id: string, iv: Uint8Array<ArrayBuffer>, index = -1, parent?: Uint8Array) {
    return {
      name: "AES-GCM", iv,
      additionalData: utf8.encode(JSON.stringify([2, this.db.name, store, id, index, parent?.join(".")])),
    };
  }

  async seal(store: Store | "security", id: string, value: unknown): Promise<Item> {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const files: Blob[] = [];
    if (store === "queue") {
      const original = value as { files: FileRef[] };
      const refs: SavedFile[] = [];
      // Encrypt one attachment at a time to limit peak heap usage for large photos.
      for (const { blob, ...attributes } of original.files) {
        const nonce = crypto.getRandomValues(new Uint8Array(12));
        const body = await crypto.subtle.encrypt(
          this.params(store, id, nonce, files.length, iv), this.key, await blob.arrayBuffer());
        files.push(new Blob([nonce, body]));
        refs.push({ ...attributes, blob: { type:blob.type,
          ...(blob instanceof File ? { name:blob.name, modified:blob.lastModified } : {}) } });
      }
      value = { ...original, files:refs };
    }
    const data = await crypto.subtle.encrypt(this.params(store, id, iv), this.key,
      utf8.encode(JSON.stringify(value)));
    return { id, iv, data, ...(files.length ? {parts:files} : {}) };
  }

  async unseal<T>(store: Store | "security", id: string, row: Item): Promise<T> {
    try {
      if (row.id !== id) throw new Error();
      const decoded = await crypto.subtle.decrypt(this.params(store, id, row.iv), this.key, row.data);
      const value = JSON.parse(new TextDecoder().decode(decoded));
      if (store === "queue") {
        const files: FileRef[] = [];
        if (value.files.length !== (row.parts?.length ?? 0)) throw new Error();
        for (const { blob, ...attributes } of value.files as SavedFile[]) {
          const bytes = new Uint8Array(await row.parts![files.length].arrayBuffer());
          const body = await crypto.subtle.decrypt(
            this.params(store, id, bytes.subarray(0,12), files.length, row.iv), this.key, bytes.subarray(12));
          files.push({ ...attributes, blob: blob.name === undefined
            ? new Blob([body], {type:blob.type})
            : new File([body], blob.name, {type:blob.type,lastModified:blob.modified}) });
        }
        value.files = files;
      }
      return value;
    } catch {
      return fail();
    }
  }

  async get<T>(store: Store, id: string): Promise<T | undefined> {
    const row = await request(this.db.transaction(store).objectStore(store).get(id));
    if (row === undefined) return undefined;
    const value = await this.unseal<T>(store, id, row);
    this.verified.add(store + ":" + id);
    return value;
  }

  async all<T>(store: Store): Promise<T[]> {
    const rows: Item[] = await request(this.db.transaction(store).objectStore(store).getAll());
    const values: T[] = [];
    for (const row of rows) values.push(await this.unseal<T>(store, row.id, row));
    return values;
  }

  keys(store: Store) {
    return request(this.db.transaction(store).objectStore(store).getAllKeys());
  }

  async write(changes: Change[], initialize = false) {
    const ready: [Store, string, Item | undefined][] = [];
    for (const [store, id, value] of changes) {
      // A delayed acknowledgement or refresh must not replace damaged local
      // work. Authenticate the old queue item and every file before deleting it.
      if (!initialize && store !== "entries" && !this.verified.has(store + ":" + id))
        await this.get(store, id);
      ready.push([store, id, value === undefined ? undefined : await this.seal(store, id, value)]);
    }
    const proof = initialize ? await this.seal("security", "proof", "ready") : undefined;
    await commit(this.db, tx => {
      if (proof) {
        const security = tx.objectStore("security");
        security.add(this.key, "key");
        security.add(proof, "proof");
        security.put("sealed", "format");
      }
      for (const [store, id, item] of ready) {
        const target = tx.objectStore(store);
        if (!item) target.delete(id);
        else if (store === "meta") target.put(item, id);
        else target.put(item);
      }
    });
  }
}

async function unlock(db: IDBDatabase): Promise<DiaryStorage> {
  const security = db.transaction("security").objectStore("security");
  const [format, key, proof] = await Promise.all(
    ["format", "key", "proof"].map(id => request(security.get(id))));
  if (format === "legacy" && !key && !proof) {
    const diary = new DiaryStorage(db, await crypto.subtle.generateKey(
      { name:"AES-GCM", length:256 }, false, ["encrypt","decrypt"]));
    const changes: Change[] = [];
    for (const store of stores) {
      const source = db.transaction(store).objectStore(store);
      const [ids, values] = await Promise.all([request(source.getAllKeys()), request(source.getAll())]);
      ids.forEach((id, i) => changes.push([store, String(id), values[i]]));
    }
    // The upgrade flag remains legacy if encryption, quota or the final IDB
    // transaction fails. A subsequent open retries with all original data.
    await diary.write(changes, true);
    return diary;
  }
  if (format !== "sealed" || !key || key.extractable || !proof) return fail();
  const diary = new DiaryStorage(db, key);
  if (await diary.unseal("security", "proof", proof) !== "ready") return fail();
  return diary;
}

// WebCrypto yields outside IndexedDB callbacks. A per-diary Web Lock keeps
// read/compare/write atomic across tabs and also serializes the initial upgrade.
export async function withDiary<T>(name: string, action: (diary: DiaryStorage) => Promise<T>): Promise<T> {
  if (!navigator.locks || !crypto.subtle)
    return fail("Для защиты дневника откройте NeroOps по HTTPS в современном браузере.");
  return navigator.locks.request("neroops-storage:" + name, async () => {
    const db = await open(name).catch((error) => fail(error.message));
    try {
      const diary = await unlock(db).catch(() => fail());
      return await action(diary);
    } finally {
      db.close();
    }
  });
}
