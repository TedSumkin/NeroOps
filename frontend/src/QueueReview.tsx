import { useEffect, useRef, useState } from "react";
import { serverVersion } from "./api";
import { queuedEntry, resolveReview } from "./db";
import { entryDefinitions } from "./entryConfig";
import type { Entry, QueueItem } from "./types";

function walkEnd(value: string) {
  // The server may return microseconds. Preserve them when comparing two versions.
  const fraction = value.match(/\.\d+/)?.[0] ?? "";
  return new Date(value).toLocaleString("ru-RU") + fraction;
}

function Variant({ title, entry, files }: { title: string; entry: Entry | null; files: string[] }) {
  const kind = entry && entryDefinitions[entry.type];
  return (
    <section className="review-variant">
      <h3>{title}</h3>
      {entry && kind ? (
        <>
          <p>{kind.label} · {new Date(entry.occurred_at).toLocaleString("ru-RU")}</p>
          {entry.type === "walk" && typeof entry.payload.ended_at === "string" && (
            <div>
              <strong>Окончание прогулки</strong> ·{" "}
              <time dateTime={entry.payload.ended_at}>{walkEnd(entry.payload.ended_at)}</time>
            </div>
          )}
          {kind.fields.map((field) => {
            const value = entry.payload[field.name];
            if (value == null || value === "" || (Array.isArray(value) && !value.length)) return null;
            const label = field.options?.find((option) => option.value === value)?.label;
            return (
              <div key={field.name}>
                <strong>{field.label}</strong> · {label ?? (Array.isArray(value) ? value.join(", ") : String(value))}
              </div>
            );
          })}
          {entry.note && <p>{entry.note}</p>}
          {files.map((name, index) => <div key={index}>Файл · {name}</div>)}
        </>
      ) : <p>Нет записи</p>}
    </section>
  );
}

export function QueueReview({ entry, close, saved }: {
  entry: Entry;
  close: () => void;
  saved: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [versions, setVersions] = useState<{ local: QueueItem; server: Entry | null }>();
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    const modal = dialog.current!;
    modal.showModal();
    let active = true;
    const load = async () => {
      const local = await queuedEntry(entry.id);
      if (!active) return;
      if (!local?.reviewId || local.reviewId !== entry.sync_review)
        throw new Error("Очередь изменилась. Обновите историю.");
      const server = await serverVersion(local);
      if (active) setVersions({ local, server });
    };
    load().catch((reason) => {
      if (active) setError(reason instanceof Error ? reason.message : "Не удалось получить запись.");
    });
    return () => { active = false; modal.close(); };
  }, [entry]);

  const choose = async (copy: boolean) => {
    if (!versions || saving) return;
    if (!copy && !window.confirm("Удалить местный вариант и его неотправленные файлы?")) return;
    setSaving(true);
    try {
      await resolveReview(versions.local, versions.server, copy);
      saved();
    } catch {
      setSaving(false);
      setError("Не удалось сохранить выбор. Обновите историю и проверьте свободное место.");
    }
  };

  return (
    <dialog className="entry-sheet review-sheet" ref={dialog} aria-labelledby="review-title"
      onCancel={(event) => { event.preventDefault(); if (!saving) close(); }}>
      <div className="sheet-header">
        <h2 id="review-title">Сверка записи</h2>
        <button className="close-button" disabled={saving} type="button" onClick={close} aria-label="Закрыть">×</button>
      </div>
      {error && <p role="alert" className="form-error">{error}</p>}
      {!versions && !error && <p>Получаем вариант с сервера…</p>}
      {versions && (
        <div className="dynamic-fields">
          <Variant title="На устройстве" entry={versions.local.entry} files={versions.local.files.map((file) => file.name)} />
          <Variant title="На сервере" entry={versions.server} files={versions.server?.attachments.map((file) => file.filename) ?? []} />
          <p className="subtle-status">
            Копия сохранится как новая запись со всеми местными файлами. Данные на сервере останутся без изменений.
          </p>
          <button className="primary-button" disabled={saving} type="button" onClick={() => choose(true)}>Сохранить копию</button>
          <button className="secondary-button" disabled={saving} type="button" onClick={() => choose(false)}>
            {versions.server ? "Принять вариант сервера" : "Подтвердить удаление"}
          </button>
        </div>
      )}
    </dialog>
  );
}
