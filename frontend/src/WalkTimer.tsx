import { Icon } from "./Icon";
import { useCallback, useEffect, useRef, useState } from "react";
import { changeWalk, getWalk, type WalkDraft } from "./db";
import { formatDateTime } from "./utils";

function Elapsed({ started }: { started: number }) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, []);
  const seconds = Math.max(0, Math.floor((now - started) / 1000));
  return <strong>Гуляем · {Math.floor(seconds / 60)} мин {seconds % 60} с</strong>;
}

export function WalkTimer({ petId, onSaved }: { petId: string; onSaved: () => void }) {
  const [draft, setDraft] = useState<WalkDraft>();
  const [ready, setReady] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const channel = useRef<BroadcastChannel | null>(null);

  const reload = useCallback(async () => {
    try {
      setDraft(await getWalk(petId));
      setReady(true);
    } catch {
      setReady(false);
      setError("Не удалось прочитать прогулку. Проверьте хранилище устройства.");
    }
  }, [petId]);

  useEffect(() => {
    if ("BroadcastChannel" in window) {
      channel.current = new BroadcastChannel(`neroops-walk:${petId}`);
      channel.current.onmessage = reload;
    }
    void reload();
    window.addEventListener("focus", reload);
    return () => {
      window.removeEventListener("focus", reload);
      channel.current?.close();
      channel.current = null;
    };
  }, [petId, reload]);

  async function act(action: Parameters<typeof changeWalk>[1]) {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      await changeWalk(petId, action);
      if (action.type === "save") onSaved();
      else channel.current?.postMessage("changed");
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "Не удалось сохранить прогулку.");
    } finally {
      await reload();
      setBusy(false);
    }
  }

  if (!ready) return error ? <p role="alert">{error}</p> : null;
  const elapsed = draft?.ended == null ? 0 : draft.ended - draft.started;
  return (
    <section className="walk-timer" aria-label="Таймер прогулки">
      {!draft ? (
        <button type="button" className="secondary-button" disabled={busy} onClick={() => act({ type: "start" })}>
          <Icon name="walk" /> Начать прогулку
        </button>
      ) : (
        <div className="settings-card">
          {draft.ended == null ? (
            <>
              <Elapsed started={draft.started} />
              <p>Начало · {formatDateTime(new Date(draft.started).toISOString())}</p>
              <button type="button" className="primary-button" disabled={busy} onClick={() => act({ type: "stop", draft })}>
                Завершить прогулку
              </button>
            </>
          ) : (
            <form key={draft.id} onSubmit={(event) => {
              event.preventDefault();
              const minutes = Number(new FormData(event.currentTarget).get("minutes"));
              void act({ type: "save", draft, minutes });
            }}>
              <strong>Прогулка завершена</strong>
              <p>{formatDateTime(new Date(draft.started).toISOString())} — {formatDateTime(new Date(draft.ended).toISOString())}</p>
              {elapsed > 86_400_000 && <p>Прошло больше суток. Уточните длительность.</p>}
              <label className="form-field">
                <span>Длительность, минут</span>
                <input name="minutes" type="number" required min={1} max={1440} step={1}
                  defaultValue={Math.min(1440, Math.max(1, Math.round(elapsed / 60_000)))} />
              </label>
              <button type="submit" className="primary-button" disabled={busy}>Сохранить прогулку</button>
            </form>
          )}
          <button type="button" className="danger-link" disabled={busy} onClick={() => {
            if (window.confirm("Отменить прогулку без записи в дневник?")) void act({ type: "discard", draft });
          }}>
            Отменить прогулку
          </button>
        </div>
      )}
      {error && <p role="alert" className="form-error">{error}</p>}
    </section>
  );
}
