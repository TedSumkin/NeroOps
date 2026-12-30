import { expect, test, type Page } from "@playwright/test";

async function storagePage(page: Page) {
  await page.route("**/storage-test", route =>
    route.fulfill({ contentType: "text/html", body: "<title>Storage</title>" }));
  await page.goto("/storage-test");
}

// Run against actual IndexedDB and WebCrypto, with no app sync in the background.
test("upgrades the v1 queue, blobs and pet metadata together and survives a restart", async ({ page }) => {
  await storagePage(page);
  await page.evaluate(async () => {
    await new Promise<void>((resolve, reject) => {
      const request = indexedDB.open("neroops", 1);
      request.onupgradeneeded = () => {
        const db = request.result;
        for (const store of ["entries", "queue"]) db.createObjectStore(store, { keyPath: "id" });
        db.createObjectStore("meta");
      };
      request.onsuccess = () => {
        const db = request.result;
        const tx = db.transaction(["entries", "queue", "meta"], "readwrite");
        const entry = { id: "q", note: "private note", payload: { amount: 7 } };
        tx.objectStore("entries").put(entry);
        tx.objectStore("queue").put({ id: "q", status: "failed", entry, files: [
          { id: "pdf", name: "private.pdf", blob: new Blob(["private bytes"], { type: "application/pdf" }) },
          { id: "img", name: "кадр.png", blob: new File(["image"], "кадр.png", { type: "image/png", lastModified: 55 }) },
        ] });
        tx.objectStore("meta").put({ pet: "private" }, "profile");
        tx.oncomplete = () => { db.close(); resolve(); };
        tx.onabort = () => reject(tx.error);
      };
    });
    const db = await import(location.origin + "/src/db.ts");
    await db.setMeta("reminders:one", ["private medication"]);
    await db.changeWalk("one", {type:"start"});
  });
  await page.reload();
  const result = await page.evaluate(async () => {
    const api = await import(location.origin + "/src/db.ts");
    const [queued] = await api.getQueue();
    const [a, b] = queued.files;
    const read = <T>(request: IDBRequest<T>): Promise<T> =>
      new Promise((resolve, reject) => {
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
      });
    const db = await read(indexedDB.open("neroops"));
    const raw = await Promise.all(["entries", "queue", "meta"].map(
      store => read(db.transaction(store).objectStore(store).getAll())));
    const key = db.objectStoreNames.contains("security")
      ? await read(db.transaction("security").objectStore("security").get("key")) : null;
    db.close();
    return {
      note: (await api.getCachedEntries())[0].note, profile: await api.getMeta("profile"),
      timer: !!(await api.getWalk("one"))?.started,
      reminders: await api.getMeta("reminders:one"),
      queue: [queued.entry.note, queued.status, a.name, a.blob.type, await a.blob.text(),
        b.blob.name, b.blob.lastModified, await b.blob.text()],
      parts: await Promise.all((raw[1][0].parts || []).map(async (part: Blob) =>
        part.size > 28 && !(await part.text()).includes("private bytes"))),
      sealed: raw.every(rows => rows.length && rows.every(row =>
        row.data instanceof ArrayBuffer && row.iv instanceof Uint8Array &&
        !JSON.stringify(row).includes("private") && !row.files && !row.payload)),
      key: [key?.algorithm?.name, key?.extractable],
      version: db.version,
    };
  });
  expect(result).toEqual({
    note: "private note", profile: {pet:"private"}, reminders:["private medication"], timer:true,
    queue:["private note","failed","private.pdf","application/pdf","private bytes","кадр.png",55,"image"],
    parts:[true,true], sealed:true, key:["AES-GCM", false], version:2,
  });
});

for (const damage of ["key", "swap", "bytes"]) {
  test(`refuses ${damage} damage without erasing or replacing the queue`, async ({ page }) => {
    await storagePage(page);
    const result = await page.evaluate(async damage => {
      const api = await import(location.origin + "/src/db.ts");
      for (const id of ["a", "b"]) await api.enqueue({ id, status:"pending", entry:{id, note:id}, files:[] });
      const read = <T>(request: IDBRequest<T>): Promise<T> => new Promise((resolve, reject) => {
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
      });
      const db = await read(indexedDB.open("neroops"));
      const all = () => read(db.transaction("queue").objectStore("queue").getAll());
      const [a, b] = await all();
      if (!db.objectStoreNames.contains("security")) return "unprotected";
      if (damage === "key") {
        const key = await crypto.subtle.generateKey({name:"AES-GCM",length:256},false,["encrypt","decrypt"]);
        await read(db.transaction("security","readwrite").objectStore("security").put(key,"key"));
      } else {
        if (damage === "swap") { a.data = b.data; a.iv = b.iv; }
        else new Uint8Array(a.data)[0] ^= 1;
        await read(db.transaction("queue","readwrite").objectStore("queue").put(a));
      }
      const rejected = await api.getQueue().then(() => false, () => true);
      const count = (await all()).length;
      db.close();
      return [rejected, count];
    }, damage);
    expect(result).toEqual([true,2]);
  });
}

test("refuses a blocked upgrade and retries after the v1 tab closes", async ({ page }) => {
  await storagePage(page);
  const result = await page.evaluate(async () => {
    const db = await import(location.origin + "/src/db.ts");
    const old = await new Promise<IDBDatabase>((resolve,reject) => {
      const op = indexedDB.open("neroops",1);
      op.onupgradeneeded = () => op.result.createObjectStore("meta");
      op.onerror = () => reject(op.error);
      op.onsuccess = () => resolve(op.result);
    });
    const blocked = await db.setMeta("pet", "early").then(() => false, () => true);
    old.close();
    const before = await db.getMeta("pet");
    await db.setMeta("pet","ready");
    const legacy = await new Promise<string>((resolve) => {
      const op = indexedDB.open("neroops",1);
      op.onerror = () => resolve(op.error?.name ?? "error");
      op.onsuccess = () => resolve("opened");
    });
    return [blocked, before === undefined, await db.getMeta("pet"), legacy];
  });
  expect(result).toEqual([true,true,"ready","VersionError"]);
});

test("leaves the complete legacy snapshot for retry when the migration hits quota", async ({ page }) => {
  await storagePage(page);
  const result = await page.evaluate(async () => {
    const api = await import(location.origin + "/src/db.ts");
    const read = <T>(op: IDBRequest<T>) => new Promise<T>((resolve, reject) => {
      op.onsuccess = () => resolve(op.result);
      op.onerror = () => reject(op.error);
    });
    const legacy = indexedDB.open("neroops", 1);
    legacy.onupgradeneeded = () => {
      legacy.result.createObjectStore("meta").put("original profile", "pet");
      legacy.result.createObjectStore("queue", {keyPath:"id"}).add({
        id:"a", entry:{id:"a"}, files:[{id:"b", blob:new Blob(["old file"])}],
      });
    };
    (await read(legacy)).close();
    const original = IDBObjectStore.prototype.put;
    IDBObjectStore.prototype.put = function(value: any, key?: IDBValidKey) {
      if (this.name === "meta") throw new DOMException("test", "QuotaExceededError");
      return original.call(this, value, key);
    };
    const failed = await api.getQueue().then(() => false, () => true);
    IDBObjectStore.prototype.put = original;
    const db = await read(indexedDB.open("neroops"));
    const previous = await read(db.transaction("queue").objectStore("queue").get("a"));
    const marker = await read(db.transaction("security").objectStore("security").get("format"));
    db.close();
    const [item] = await api.getQueue();
    return [failed, marker, await previous.files[0].blob.text(), await api.getMeta("pet"),
      await item.files[0].blob.text()];
  });
  expect(result).toEqual([true, "legacy", "old file", "original profile", "old file"]);
});

test("cannot remove a damaged file while its upload acknowledgement is in flight", async ({ page }) => {
  await storagePage(page);
  const result = await page.evaluate(async () => {
    const api = await import(location.origin + "/src/db.ts");
    const read = <T>(op: IDBRequest<T>) => new Promise<T>((resolve, reject) => {
      op.onsuccess = () => resolve(op.result);
      op.onerror = () => reject(op.error);
    });
    const entry = {id:"a", pet_id:"dog"};
    await api.enqueue({id:"a", entry, status:"syncing", files:[
      {id:"photo", blob:new Blob(["file bytes"])},
    ]});
    const db = await read(indexedDB.open("neroops"));
    const queue = () => db.transaction("queue","readwrite").objectStore("queue");
    const item = await read(queue().get("a"));
    item.parts[0] = new Blob(["truncated"]);
    await read(queue().put(item));
    const rejected = await api.completeQueueItem("a", entry).then(() => false, () => true);
    const count = await read(queue().count());
    db.close();
    return [rejected, count];
  });
  expect(result).toEqual([true, 1]);
});

test("persists a sealed dose, queue item and handled reminder together across reload", async ({ page }) => {
  await storagePage(page);
  await page.evaluate(async () => {
    const api = await import(location.origin + "/src/db.ts");
    const reminder = {id:"reminder", name:"private drug"};
    const key = "reminders:dog";
    await api.setMeta(key, [reminder]);
    const entry = {id:"dose", pet_id:"dog", type:"medication", payload:{name:reminder.name}};
    await api.enqueue({id:entry.id, entry, status:"pending", files:[]}, {
      key, value:[{...reminder, handled:"2030-05-05"}],
    });
  });
  await page.reload();
  const state = await page.evaluate(async () => {
    const api = await import(location.origin + "/src/db.ts");
    const read = <T>(op: IDBRequest<T>) => new Promise<T>((resolve, reject) => {
      op.onsuccess = () => resolve(op.result);
      op.onerror = () => reject(op.error);
    });
    const db = await read(indexedDB.open("neroops"));
    const key = "reminders:dog";
    const rows = await Promise.all(["entries", "queue", "meta"].map(store =>
      read(db.transaction(store).objectStore(store).get(store === "meta" ? key : "dose"))));
    db.close();
    return {
      encrypted: rows.every(row => row.data instanceof ArrayBuffer && row.iv instanceof Uint8Array &&
        !JSON.stringify(row).includes("private drug") && !JSON.stringify(row).includes("2030-05-05")),
      reminder: await api.getMeta(key),
      cached: (await api.getCachedEntries())[0].payload.name,
      queued: (await api.getQueue())[0].entry.payload.name,
    };
  });
  expect(state).toEqual({
    encrypted:true, reminder:[{id:"reminder",name:"private drug",handled:"2030-05-05"}],
    cached:"private drug", queued:"private drug",
  });
});

for (const store of ["queue", "meta"]) {
  test(`rolls back the entire dose if ${store} rejects the write`, async ({ page }) => {
    await storagePage(page);
    const result = await page.evaluate(async (store) => {
      const api = await import(location.origin + "/src/db.ts");
      const key = "reminders:dog";
      const original = [{id:"reminder",name:"private drug"}];
      await api.setMeta(key, original);
      const put = IDBObjectStore.prototype.put;
      IDBObjectStore.prototype.put = function(value: any, key?: IDBValidKey) {
        if (this.name === store) throw new DOMException("test", "QuotaExceededError");
        return put.call(this, value, key);
      };
      let rejected = false;
      try {
        const entry = {id:"dose", pet_id:"dog", type:"medication", payload:{name:"private drug"}};
        await api.enqueue({id:"dose", entry, status:"pending", files:[]}, {
          key, value:[{...original[0], handled:"2030-05-05"}],
        });
      } catch {
        rejected = true;
      } finally {
        IDBObjectStore.prototype.put = put;
      }
      return [rejected, await api.getMeta(key), await api.getQueue(), await api.getCachedEntries()];
    }, store);
    expect(result).toEqual([true, [{id:"reminder",name:"private drug"}], [], []]);
  });
}
