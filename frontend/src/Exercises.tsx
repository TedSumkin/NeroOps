import { useEffect, useState } from "react";
import { request } from "./api";
import { getMeta, setMeta } from "./db";
import "./exercises.css";

type Exercise = { id: string; pet_id: string; name: string; videos: string[]; version: number };

function videoHost(value: string) {
  try {
    const url = new URL(value);
    const rawHost = value.slice(8).split(/[/:?#]/, 1)[0];
    if (url.hostname.toLowerCase() !== rawHost.toLowerCase() || /[\[\]]/.test(url.pathname)
      || url.hash.slice(1).includes("#") || [...value].length > 2048 || !/^https:\/\/[a-z\d.-]+(:\d+)?([/?#]|$)/i.test(value)
      || /[\s\\<>"{}|^\x60]|%(?![\da-fA-F]{2})/.test(value) || url.port === "0"
      || url.hostname.split(".").some(label => !label || label.length > 63 || label.startsWith("-") || label.endsWith("-"))) return;
    return url.hostname;
  } catch {
    return;
  }
}

function verify(items: Exercise[], pet: string) {
  if (!Array.isArray(items) || items.some(item => item.pet_id !== pet ||
    !/^[\da-f-]{36}$/.test(item.id) || !(item.version > 0) ||
    !item.name?.trim() || !Array.isArray(item.videos) || item.videos.some(video => !videoHost(video)))) {
    throw new Error("Проверьте данные справочника.");
  }
  return items;
}

type Selection = { names: string[]; select: (names: string[]) => void };

export function Exercises({ pet, selection }: { pet: string; selection?: Selection }) {
  const [open, setOpen] = useState(false);
  const [items, setItems] = useState<Exercise[]>();
  const [live, setLive] = useState(false);
  const [tick, setTick] = useState(0);
  const [draft, setDraft] = useState<Partial<Exercise>>();
  const [videos, setVideos] = useState("");
  const [removing, setRemoving] = useState<Exercise>();
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const cache = "exercises:" + pet;

  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    const { signal } = controller;
    const reload = () => setTick(value => value + 1);
    async function load() {
      setLive(false);
      try {
        if (!navigator.onLine) throw new Error();
        const result = await request<Exercise[]>("/exercises", { cache: "no-store", signal });
        if (signal.aborted) return;
        setItems(verify(result, pet));
        setLive(true);
        await setMeta(cache, result).catch(() => undefined);
      } catch {
        const stored = await getMeta<Exercise[]>(cache).catch(() => undefined);
        if (signal.aborted) return;
        try {
          setItems(stored && verify(stored, pet));
        } catch {
          setItems(undefined);
        }
        setMessage(stored ? "Сохранённая копия. Для изменений нужна связь с сервером."
          : "Нет связи со справочником. Проверьте подключение и версию сервера.");
      }
    }
    setMessage("");
    void load();
    window.addEventListener("online", reload);
    window.addEventListener("offline", reload);
    return () => {
      controller.abort();
      window.removeEventListener("online", reload);
      window.removeEventListener("offline", reload);
    };
  }, [open, tick, cache, pet]);

  function edit(item?: Exercise) {
    setMessage("");
    setDraft(item ?? { name: "" });
    setVideos(item?.videos.join("\n") ?? "");
  }

  async function write(item: Partial<Exercise>, deleting = false) {
    if (busy || !live) return;
    const name = item.name?.trim();
    const links = videos.split("\n").map(value => value.trim()).filter(Boolean);
    if (!deleting) {
      if (!name) return setMessage("Введите название упражнения.");
      if (links.length > 10 || new Set(links).size !== links.length || !links.every(videoHost)) {
        return setMessage("Укажите до 10 разных ссылок, только HTTPS, по одной в строке.");
      }
    }
    setMessage("");
    setBusy(true);
    try {
      const path = "/exercises" + (item.id ? "/" + item.id : "");
      const saved = await request<Exercise | undefined>(path, {
        method: deleting ? "DELETE" : item.id ? "PUT" : "POST",
        headers: item.version ? { "If-Match": '"' + item.version + '"' } : {},
        body: deleting ? undefined : JSON.stringify({ pet_id: pet, name, videos: links }),
      });
      const updated = (items ?? []).filter(row => row.id !== item.id);
      if (saved) updated.push(...verify([saved], pet));
      setItems(updated.sort((a, b) => a.name.localeCompare(b.name, "ru")));
      setDraft(undefined);
      setRemoving(undefined);
      await setMeta(cache, updated).catch(() => undefined);
      setTick(value => value + 1);
    } catch (error) {
      setMessage(error instanceof Error ? error.message : "Не удалось изменить справочник.");
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className={"exercise-list" + (selection ? "" : " settings-card")}>
      <button type="button" className="secondary-button" aria-expanded={open}
        disabled={busy} onClick={() => setOpen(!open)}>Упражнения</button>
      {!open && selection && selection.names.length > 0 && <p>{selection.names.join(" · ")}</p>}
      {open && (
        <>
          {message && <p role="status">{message}</p>}
          {!live && !message && <p role="status">Загружаю справочник…</p>}
          {!live && message && <button type="button" onClick={() => setTick(tick + 1)}>Обновить</button>}
          {items?.length === 0 && <p>Упражнений пока нет</p>}
          {selection && <p>Добавьте команды к тренировке. Справочник доступен в разделе «Ещё».</p>}
          {!selection && draft && (
            <form onSubmit={event => { event.preventDefault(); void write(draft); }}>
              <label className="form-field">
                <span>Название упражнения</span>
                <input maxLength={120} required value={draft.name} disabled={busy}
                  onChange={event => setDraft({ ...draft, name: event.target.value })} />
              </label>
              <label className="form-field">
                <span>Ссылки на видео</span>
                <textarea rows={3} placeholder="До 10 ссылок HTTPS, каждая с новой строки"
                  value={videos} disabled={busy} onChange={event => setVideos(event.target.value)} />
              </label>
              <div className="exercise-actions">
                <button type="submit" disabled={!live || busy}>Сохранить упражнение</button>
                <button type="button" disabled={busy} onClick={() => { setDraft(undefined); setTick(tick + 1); }}>Отмена</button>
              </div>
            </form>
          )}
          {!selection && !draft && !removing && (
            <button type="button" disabled={!live || busy} onClick={() => edit()}>Добавить упражнение</button>
          )}
          {!selection && removing && (
            <div>
              <p>Удалить «{removing.name}» из справочника? Сохранённые тренировки останутся без изменений.</p>
              <div className="exercise-actions">
                <button type="button" disabled={!live || busy} onClick={() => void write(removing, true)}>Да, удалить</button>
                <button type="button" disabled={busy} onClick={() => { setRemoving(undefined); setTick(tick + 1); }}>Отмена</button>
              </div>
            </div>
          )}
          {!draft && !removing && items?.map(item => (
            <article key={item.id}>
              {selection ? (
                <label>
                  <input type="checkbox" checked={selection.names.includes(item.name)}
                    onChange={event => selection.select(event.target.checked
                      ? [...selection.names, item.name]
                      : selection.names.filter(value => value !== item.name))} />
                  {item.name}
                </label>
              ) : <strong>{item.name}</strong>}
              {item.videos.map((video, index) => (
                <a key={video} href={video} target="_blank" rel="noopener noreferrer">
                  Видео {index + 1} · {videoHost(video)} ↗
                </a>
              ))}
              {!selection && (
                <div className="exercise-actions">
                  <button type="button" disabled={!live || busy} onClick={() => edit(item)}>Изменить упражнение</button>
                  <button type="button" disabled={!live || busy} onClick={() => setRemoving(item)}>Удалить упражнение</button>
                </div>
              )}
            </article>
          ))}
        </>
      )}
    </section>
  );
}
