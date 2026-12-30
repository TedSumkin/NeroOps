import { Icon } from "./Icon";
import { useCallback, useEffect, useState } from "react";
import { enqueue, getMeta, setMeta } from "./db";
import { diaryDatabase } from "./session";
import type { QueueItem } from "./types";
import { calendar, occurrence, reminder, type Reminder } from "./reminders";
import { formatDateTime, toLocalDateTimeInput } from "./utils";
import "./reminders.css";

export type Dose = { item: Reminder; day: string };
type Change = (items: Reminder[]) => Reminder[];

async function notify(id: string) {
  const options = { body: "Откройте дневник и проверьте напоминание.", tag: id };
  const registration = await navigator.serviceWorker?.getRegistration();
  if (registration?.active) return registration.showNotification("NeroOps", options);
  new Notification("NeroOps", options);
}

function permission() {
  return "Notification" in window ? Notification.permission : "unsupported";
}

export function useReminders(petId?: string) {
  const [snapshot, setSnapshot] = useState<{ petId: string; items: Reminder[] }>();
  const items = snapshot && snapshot.petId === petId ? snapshot.items : [];
  const [now, setNow] = useState(new Date());
  const [problem, setProblem] = useState("");
  const [access, setAccess] = useState(permission);
  const channelKey = diaryDatabase() + ":reminders:" + petId;
  const refresh = useCallback(async (change?: Change, pending?: QueueItem) => {
    if (!petId) return false;
    const key = "reminders:" + petId;
    try {
      // Keep the entire read/modify/notify cycle serialized between tabs.
      await navigator.locks.request(channelKey, async () => {
        const saved = await getMeta<Reminder[]>(key) ?? [];
        if ((await getMeta<{ id: string }>("pet"))?.id !== petId) {
          if (change) throw new Error();
          return;
        }
        const next = change ? change(saved) : saved;
        const instant = new Date();
        let dirty = !!change;
        setAccess(permission());
        const due = next.filter(item => occurrence(item, instant).notify);
        let warning = "";
        if (pending) {
          // A crash must not leave a queued dose with a still actionable reminder.
          await enqueue(pending, { key, value: next });
        } else if (permission() === "granted" && due.length) {
          try {
            // A single generic notification covers concurrent reminders.
            await notify("neroops-reminder-" + due[0].id);
            for (const item of due) item.notified = occurrence(item, instant).due;
            dirty = true;
          } catch {
            warning = "Браузер не показал уведомление. Проверьте разрешения.";
          }
        }
        if (!pending && dirty) await setMeta(key, next);
        setSnapshot({ petId, items: next });
        setProblem(warning);
        setNow(instant);
      });
      if (change && "BroadcastChannel" in window) {
        const channel = new BroadcastChannel(channelKey);
        channel.postMessage("changed");
        channel.close();
      }
      return true;
    } catch (error) {
      if (pending) throw error;
      setProblem("Не удалось обновить напоминания. Проверьте хранилище и версию браузера.");
      return false;
    }
  }, [petId, channelKey]);
  useEffect(() => {
    if (!petId) return;
    const load = () => { void refresh(); };
    const timer = setInterval(load, 15_000);
    const channel = "BroadcastChannel" in window ? new BroadcastChannel(channelKey) : null;
    if (channel) channel.onmessage = load;
    window.addEventListener("focus", load);
    document.addEventListener("visibilitychange", load);
    load();
    return () => {
      clearInterval(timer);
      channel?.close();
      window.removeEventListener("focus", load);
      document.removeEventListener("visibilitychange", load);
    };
  }, [petId, channelKey, refresh]);
  const handle = ({ item, day }: Dose, pending?: QueueItem) => refresh(rows => {
    const current = rows.find(row => row.id === item.id);
    if (!current || current.name !== item.name || occurrence(current, new Date()).due !== day) {
      throw new Error("Напоминание уже обработано или изменено. Проверьте дневник.");
    }
    return rows.map(row => row === current ? { ...row, handled: day } : row);
  }, pending);
  const recordDose = async (dose: Dose, pending: QueueItem) => {
    if (pending.entry.pet_id !== petId || !await handle(dose, pending)) {
      throw new Error("Проверьте, что открыт нужный дневник.");
    }
  };
  return { items, now, problem, access, refresh, handle, recordDose };
}

function download(item: Reminder) {
  const url = URL.createObjectURL(new Blob([calendar(item, new Date())], { type: "text/calendar" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = "NeroOps.ics";
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 30_000);
}

export function MedicationReminders({ schedule, record }: {
  schedule: ReturnType<typeof useReminders>;
  record: (dose: Dose) => void;
}) {
  const { items, now, problem, access, refresh, handle } = schedule;
  const [open, setOpen] = useState(false);
  const [draft, setDraft] = useState<Reminder>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const rows = items.map(item => ({ item, ...occurrence(item, now) }))
    .sort((a, b) => Number(!!b.due) - Number(!!a.due) ||
      (a.next?.getTime() ?? Infinity) - (b.next?.getTime() ?? Infinity));
  const first = rows[0];
  const dueCount = rows.filter(row => row.due).length;
  const edit = (item?: Reminder) => {
    setError("");
    if (item) setDraft(item);
    else setDraft({ id: "", name: "", start: toLocalDateTimeInput(new Date(Date.now() + 3600000)),
      daily: false, enabled: true });
  };
  const save = async () => {
    if (!draft || busy) return;
    setBusy(true);
    try {
      const entry = reminder(draft.name, draft.start, draft.daily);
      const original = items.find(item => item.id === draft.id);
      const rename = original && original.start === draft.start && original.daily === draft.daily;
      if (!rename && new Date(entry.start) <= new Date()) throw new Error("Выберите время в будущем.");
      const ok = await refresh(rows => {
        const current = rows.find(item => item.id === draft.id);
        if (draft.id && !current) throw new Error();
        const saved = current && rename ? { ...current, name: entry.name } :
          { ...entry, enabled: current?.enabled ?? true };
        return [saved, ...rows.filter(item => item.id !== draft.id)];
      });
      if (ok) setDraft(undefined);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "Проверьте поля напоминания.");
    } finally { setBusy(false); }
  };
  return <section className="reminder-list">
    <button type="button" className="secondary-button" aria-expanded={open}
      onClick={() => setOpen(!open)}>
      <Icon name="bell" /> Напоминания о лекарствах <Icon name="arrow" />
    </button>
    {dueCount ? <p role="status">Пора проверить приём · {dueCount}</p> :
      first?.next && <p>Ближайшее · {formatDateTime(first.next.toISOString())}</p>}
    {problem && <p role="alert">{problem}</p>}
    {open && <div className="settings-card">
      <p>По местному времени устройства. Напоминания работают здесь, пока открыто приложение.
        Система может задержать сигнал.</p>
      {access === "default" && <button type="button" className="secondary-button"
        onClick={async () => {
          try { await Notification.requestPermission(); await refresh(); }
          catch { setError("Проверьте разрешения в настройках браузера."); }
        }}>Разрешить уведомления</button>}
      {access === "denied" && <p>Уведомления запрещены в настройках браузера. Напоминания видны в дневнике.</p>}
      {access === "unsupported" && <p>Браузер не поддерживает уведомления. Добавьте событие в календарь.</p>}
      {access === "granted" && <p>Уведомления разрешены.</p>}
      {draft ? <form onSubmit={event => { event.preventDefault(); void save(); }}>
        <label className="form-field"><span>Название препарата</span>
          <input required maxLength={200} value={draft.name} onChange={e => setDraft({...draft, name:e.target.value})} /></label>
        <label className="form-field"><span>Дата и время напоминания</span>
          <input type="datetime-local" required value={draft.start} onChange={e => setDraft({...draft, start:e.target.value})} /></label>
        <label className="reminder-daily"><input type="checkbox" checked={draft.daily} onChange={e => setDraft({...draft, daily:e.target.checked})} /> Ежедневно</label>
        <button className="primary-button" disabled={busy}>Сохранить напоминание</button>
        <button type="button" disabled={busy} className="secondary-button" onClick={() => {setDraft(undefined);setError("");}}>Отмена</button>
      </form> : <button type="button" className="primary-button" onClick={() => edit()}>Новое напоминание</button>}
      {error && <p role="alert">{error}</p>}
      {rows.map(({item, due, next}) => <article key={item.id}>
        <strong>{item.name}</strong>
        <span>{item.daily ? "Ежедневно" : "Однократно"} · {item.start.slice(11)}</span>
        {due && <>
          <b>Напоминание за {due.split("-").reverse().join(".")}</b>
          <button type="button" className="primary-button" onClick={() => record({item,day:due})}>Записать приём</button>
          <button type="button" className="secondary-button" onClick={() => void handle({item,day:due})}>Скрыть без записи</button>
        </>}
        {!item.enabled ? <span>Отключено</span> :
          next ? <span>Следующее · {formatDateTime(next.toISOString())}</span> :
          !due && <span>Завершено</span>}
        <div className="reminder-actions">
          <button type="button" onClick={() => edit(item)}>Изменить напоминание</button>
          <button type="button" onClick={() => void refresh(rows => rows.map(row =>
            row.id === item.id ? {...row, enabled:!item.enabled} : row
          ))}>{item.enabled ? "Отключить" : "Включить"}</button>
          {next && <button type="button" onClick={() => download(item)}>В календарь</button>}
          <button type="button" onClick={() => {
            if (confirm("Удалить напоминание? Записи в дневнике останутся.")) {
              void refresh(rows => rows.filter(row => row.id !== item.id));
            }
          }}>Удалить напоминание</button>
        </div>
      </article>)}
      <p>Для напоминаний при закрытом приложении скачайте файл и импортируйте его в календарь.
        Изменяйте и удаляйте копию в календаре отдельно.</p>
    </div>}
  </section>;
}
