import { MedicationReminders, useReminders, type Dose } from "./MedicationReminders";
import { AccountSettings } from "./Accounts";
import { protectedUrl, currentAccount, stillSignedIn } from "./session";
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import {
  checkHealth,
  deleteEntry as deleteServerEntry,
  fetchAllEntries,
  fetchBootstrap,
  fetchHealthReport,
  fetchSummary,
  syncQueue,
  updateEntry,
  updatePet,
} from "./api";
import {
  cacheEntry,
  discardQueueItem,
  enqueue,
  getCachedEntries,
  getMeta,
  removeCachedEntry,
  setMeta,
} from "./db";
import { entryDefinitions, entryOrder, type EntryField } from "./entryConfig";
import { EntryIcon, Icon } from "./Icon";
import { Exercises } from "./Exercises";
import { WalkTimer } from "./WalkTimer";
import { QueueReview } from "./QueueReview";
import type { Entry, EntryType, HealthReport, Pet, QueuedFile, Summary, SyncStatus } from "./types";
import {
  formatDateTime,
  formatDay,
  localDateKey,
  prepareFile,
  reportCalendar,
  toLocalDateTimeInput,
  validDiaryZone,
} from "./utils";

type Tab = "today" | "history" | "reports" | "settings";

const labels: Record<string, string> = {
  appetite: "Аппетит",
  energy: "Общая бодрость",
  walk_energy: "Бодрость на прогулке",
  walk_quality: "Качество прогулки",
  mood: "Настроение",
  sleep: "Сон",
  pain: "Боль",
  quality: "Качество",
  engagement: "Вовлечённость",
  digestion: "Пищеварение",
  stool: "Стул",
  vomiting: "Рвота",
  reflux: "Рефлюкс",
  gas: "Газы",
  limping: "Хромота",
  skin: "Кожа",
  breathing: "Дыхание",
  ears: "Уши",
  other: "Другое",
};

function statusText(status?: SyncStatus): string {
  if (status === "pending") return "Ждёт отправки";
  if (status === "syncing") return "Отправляется";
  if (status === "failed") return "Не отправлено";
  return "Сохранено";
}

function payloadSummary(entry: Entry): string {
  const payload = entry.payload;
  switch (entry.type) {
    case "feeding":
      return [payload.food, payload.amount && `${payload.amount} ${payload.unit ?? ""}`]
        .filter(Boolean)
        .join(" · ");
    case "walk":
      return `${payload.duration_minutes} мин${payload.distance_km ? ` · ${payload.distance_km} км` : ""}`;
    case "symptom":
      return `${labels[String(payload.category)] ?? payload.category} · тяжесть ${payload.severity}/5`;
    case "wellbeing":
      return `энергия ${payload.energy}/5 · настроение ${payload.mood}/5`;
    case "training":
      return `${payload.duration_minutes} мин${Array.isArray(payload.commands) && payload.commands.length ? ` · ${payload.commands.join(", ")}` : ""}`;
    case "medication":
      return `${payload.name} · ${payload.dose} ${payload.unit}`;
    case "weight":
      return `${payload.weight_kg} кг`;
    case "vet_visit":
      return String(payload.reason);
    case "note":
      return String(payload.title || entry.note || "Без заголовка");
  }
}

function localSummary(entries: Entry[], from: string, to: string, calendarDay: (date: Date) => string): Summary {
  let total = 0;
  const counts: Record<string, number> = {};
  const symptoms: Record<string, number> = {};
  const scoreValues: Record<string, number[]> = {};
  const daily: Record<string, number> = {};
  const weight: Summary["weight_series"] = [];
  for (const entry of entries) {
    const day = calendarDay(new Date(entry.occurred_at));
    if (day < from || day > to) continue;
    total++;
    counts[entry.type] = (counts[entry.type] ?? 0) + 1;
    daily[day] = (daily[day] ?? 0) + 1;
    if (entry.type === "symptom") {
      const category = String(entry.payload.category);
      symptoms[category] = (symptoms[category] ?? 0) + Number(entry.payload.count ?? 1);
    }
    if (entry.type === "weight") {
      weight.push({
        occurred_at: entry.occurred_at,
        weight_kg: Number(entry.payload.weight_kg),
      });
    }
    const scoreFields: Array<[string, string]> = [
      ["appetite", "appetite"], ["mood", "mood"], ["sleep", "sleep"],
      ["pain", "pain"], ["engagement", "engagement"],
    ];
    if (entry.type === "walk") {
      scoreFields.push(["energy", "walk_energy"], ["quality", "walk_quality"]);
    } else if (entry.type === "wellbeing") {
      scoreFields.push(["energy", "energy"]);
    }
    for (const [field, metric] of scoreFields) {
      const value = entry.payload[field];
      if (typeof value === "number") (scoreValues[metric] ??= []).push(value);
    }
  }
  const averages = Object.fromEntries(
    Object.entries(scoreValues).map(([key, values]) => [
      key,
      Math.round((values.reduce((sum, value) => sum + value, 0) / values.length) * 100) / 100,
    ]),
  );
  return {
    from_date: from,
    to_date: to,
    total_entries: total,
    counts_by_type: counts,
    symptom_counts: symptoms,
    average_scores: averages,
    weight_series: weight.sort((a, b) => a.occurred_at.localeCompare(b.occurred_at)),
    daily_counts: Object.entries(daily)
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([date, count]) => ({ date, count })),
  };
}

function Header({
  pet,
  pendingCount,
  online,
  onSync,
}: {
  pet?: Pet;
  pendingCount: number;
  online: boolean;
  onSync: () => void;
}) {
  return (
    <header className="app-header">
      <img src="/icon-192.png" width="48" height="48" alt="" />
      <div>
        <p className="eyebrow">NEROOPS</p>
        <h1>{pet?.name.trim() || "Питомец"}</h1>
      </div>
      <button className="connection-pill" onClick={onSync} type="button">
        <span className={`connection-dot ${online ? "online" : "offline"}`} />
        {pendingCount > 0 ? `${pendingCount} в очереди` : online ? "На связи" : "Офлайн"}
      </button>
    </header>
  );
}

function QuickActions({ onSelect }: { onSelect: (type: EntryType) => void }) {
  return (
    <section>
      <div className="section-heading">
        <h2>Записать</h2>
        <button className="all-actions" onClick={() => onSelect("note")} type="button">
          Все типы записей <Icon name="arrow" />
        </button>
      </div>
      <div className="quick-grid">
        {entryOrder.slice(0, 6).map((type) => {
          const definition = entryDefinitions[type];
          return (
            <button
              className="quick-action"
              key={type}
              onClick={() => onSelect(type)}
              type="button"
            >
              <EntryIcon type={type} />
              <span>{definition.shortLabel}</span>
            </button>
          );
        })}
      </div>
    </section>
  );
}

function EntryCard({
  entry,
  onDelete,
  onEdit,
  onReview,
}: {
  entry: Entry;
  onDelete?: (entry: Entry) => void;
  onEdit?: (entry: Entry) => void;
  onReview?: (entry: Entry) => void;
}) {
  const definition = entryDefinitions[entry.type];
  return (
    <article className="entry-card">
      <EntryIcon type={entry.type} />
      <div className="entry-body">
        <div className="entry-title-row">
          <strong>{definition.label}</strong>
          <time>{formatDateTime(entry.occurred_at)}</time>
        </div>
        <p className="entry-summary">{payloadSummary(entry)}</p>
        {entry.type === "walk" && typeof entry.payload.ended_at === "string" && (
          <p className="entry-note">Окончание · {formatDateTime(entry.payload.ended_at)}</p>
        )}
        {entry.note && entry.type !== "note" && <p className="entry-note">{entry.note}</p>}
        {entry.attachments.length > 0 && (
          <div className="attachment-strip">
            {entry.attachments.map((attachment) =>
              attachment.mime_type.startsWith("image/") ? (
                <a href={protectedUrl(attachment.url)} key={attachment.id} target="_blank" rel="noreferrer">
                  <img alt={attachment.filename} src={protectedUrl(attachment.url)} />
                </a>
              ) : (
                <a className="file-chip" href={protectedUrl(attachment.url)} key={attachment.id}>
                  PDF
                </a>
              ),
            )}
          </div>
        )}
        <div className="entry-footer">
          <span className={`sync-label ${entry.sync_status ?? "synced"}`}>
            {statusText(entry.sync_status)}
            {entry.sync_error && <span role="alert"> · {entry.sync_error}</span>}
          </span>
          {(onEdit || onDelete) && (
            <span className="entry-actions">
              {onEdit && entry.sync_status === "synced" && (
                <button onClick={() => onEdit(entry)} type="button">
                  Изменить
                </button>
              )}
              {entry.sync_review && onReview && (
                <button type="button" onClick={() => onReview(entry)}>Сверить</button>
              )}
              {onDelete && !entry.sync_review && entry.sync_status !== "syncing" && (
                <button className="danger-link" onClick={() => onDelete(entry)} type="button">
                  Удалить
                </button>
              )}
            </span>
          )}
        </div>
      </div>
    </article>
  );
}

function EntryFieldControl({
  field,
  value,
  onChange,
}: {
  field: EntryField;
  value: string;
  onChange: (value: string) => void;
}) {
  if (field.kind === "score") {
    return (
      <fieldset className="score-field">
        <legend>{field.label}</legend>
        <div className="score-options">
          {[1, 2, 3, 4, 5].map((scoreValue) => (
            <button
              className={value === String(scoreValue) ? "selected" : ""}
              key={scoreValue}
              aria-pressed={value === String(scoreValue)}
              onClick={() => onChange(String(scoreValue))}
              type="button"
            >
              {scoreValue}
            </button>
          ))}
        </div>
      </fieldset>
    );
  }
  return (
    <label className="form-field">
      <span>{field.label}</span>
      {field.kind === "select" ? (
        <select required={field.required} value={value} onChange={(event) => onChange(event.target.value)}>
          <option value="">Не выбрано</option>
          {field.options?.map((option) => (
            <option key={option.value} value={option.value}>
              {option.label}
            </option>
          ))}
        </select>
      ) : (
        <input
          max={field.max}
          min={field.min}
          placeholder={field.placeholder}
          required={field.required}
          step={field.step}
          type={field.kind}
          value={value}
          onChange={(event) => onChange(event.target.value)}
        />
      )}
    </label>
  );
}

function EntryForm({
  recordDose,
  initialDose,
  pet,
  initialType,
  editing,
  onClose,
  onSaved,
}: {
  pet: Pet;
  initialDose?: Dose;
  initialType: EntryType;
  editing?: Entry;
  onClose: () => void;
  recordDose: ReturnType<typeof useReminders>["recordDose"];
  onSaved: () => void;
}) {
  const [type, setType] = useState<EntryType>(editing?.type ?? initialType);
  const [occurredAt, setOccurredAt] = useState(
    editing ? toLocalDateTimeInput(new Date(editing.occurred_at)) : toLocalDateTimeInput(),
  );
  const [note, setNote] = useState(editing?.note ?? "");
  const initialValues = useMemo<Record<string, string>>(() =>
    Object.fromEntries(
      Object.entries(editing?.payload ?? {}).map(([key, value]) => [
        key,
        key === "commands" || value == null ? "" : String(value),
      ]),
    ), [editing],
  );
  const [values, setValues] = useState<Record<string, string>>(
    initialDose ? { name: initialDose.item.name } : initialValues,
  );
  // Saved commands are separate snapshots. Only split newly typed free text.
  const [exercises, setExercises] = useState<string[]>(() => {
    const saved = editing?.payload.commands;
    return Array.isArray(saved) ? [...saved] : [];
  });
  const [files, setFiles] = useState<File[]>([]);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const definition = entryDefinitions[type];

  const dialog = useRef<HTMLDialogElement>(null);
  const close = useRef<HTMLButtonElement>(null);
  const save = useRef<HTMLButtonElement>(null);
  const wrapFocus = (event: React.KeyboardEvent) => {
    if (event.key !== "Tab" || saving) return;
    if (event.target === (event.shiftKey ? close.current : save.current)) {
      event.preventDefault();
      (event.shiftKey ? save : close).current?.focus();
    }
  };
  useLayoutEffect(() => {
    const node = dialog.current!;
    node.showModal();
    return () => node.close();
  }, []);
  useLayoutEffect(() => {
    dialog.current?.querySelector(".type-scroller .active")?.scrollIntoView({
      block: "nearest", inline: "center",
    });
  }, [type]);

  const changeType = (nextType: EntryType) => {
    if (editing || type === nextType) return;
    setError("");
    setType(nextType);
    setExercises([]);
    setValues({});
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (saving) return;
    setSaving(true);
    setError("");
    try {
      // Keep unedited server values intact, including nullable fields.
      const payload: Record<string, unknown> = { ...editing?.payload };
      for (const field of definition.fields) {
        if (field.name === "commands") continue;
        const value = values[field.name];
        if (field.required && !value) throw new Error(`Заполните поле «${field.label}»`);
        if (editing && value === initialValues[field.name]) continue;
        if (!value) {
          delete payload[field.name];
          continue;
        }
        if (field.kind === "number" || field.kind === "score") {
          payload[field.name] = Number(value);
        } else {
          payload[field.name] = value;
        }
      }

      if (type === "training") {
        const typed = (values.commands ?? "").split(",").map(item => item.trim()).filter(Boolean);
        const commands = editing
          ? [...exercises, ...typed.filter(item => !exercises.includes(item))]
          : [...typed, ...exercises.filter(item => !typed.includes(item))];
        if (commands.length > 30) throw new Error("Допустимо до 30 команд");
        payload.commands = commands;
      }
      if (editing) {
        if (!navigator.onLine) throw new Error("Редактирование сохранённой записи требует сети");
        const start = occurredAt === toLocalDateTimeInput(new Date(editing.occurred_at))
          ? editing.occurred_at
          : new Date(occurredAt).toISOString();
        if (type === "walk" && typeof payload.ended_at === "string" && Date.parse(start) > Date.parse(payload.ended_at)) {
          throw new Error("Начало прогулки позже её окончания.");
        }
        const updated = await updateEntry(editing.id, {
          occurred_at: start,
          note: note || null,
          payload,
        }, editing.version);
        await cacheEntry({ ...updated, sync_status: "synced" });
      } else {
        const entry: Entry = {
          id: crypto.randomUUID(),
          pet_id: pet.id,
          type,
          occurred_at: new Date(occurredAt).toISOString(),
          note: note || null,
          payload,
          attachments: [],
          sync_status: "pending",
        };
        const preparedFiles: QueuedFile[] = [];
        for (const file of files.slice(0, 5)) {
          const prepared = await prepareFile(file);
          preparedFiles.push({ id: crypto.randomUUID(), ...prepared });
        }
        const pending = { id: entry.id, entry, files: preparedFiles, status: "pending" as const };
        if (initialDose && type === "medication" && values.name?.trim() === initialDose.item.name) {
          await recordDose(initialDose, pending);
        } else {
          await enqueue(pending);
        }
      }
      onSaved();
    } catch (caught) {
      setError(caught instanceof Error ? caught.message : "Не удалось сохранить запись");
    } finally {
      setSaving(false);
    }
  };

  return (
    <dialog className="entry-sheet" ref={dialog} aria-labelledby="entry-title" onKeyDown={wrapFocus}
      onCancel={(event) => { event.preventDefault(); if (!saving) onClose(); }}>
        <div className="sheet-handle" />
        <div className="sheet-header">
          <div>
            <p className="eyebrow">{editing ? "РЕДАКТИРОВАНИЕ" : "НОВАЯ ЗАПИСЬ"}</p>
            <h2 id="entry-title">{definition.label}</h2>
          </div>
          <button ref={close} className="close-button" disabled={saving} onClick={onClose} type="button" aria-label="Закрыть">
            <Icon name="close" />
          </button>
        </div>
        {!editing && (
          <div className="type-scroller">
            {entryOrder.map((entryType) => (
              <button
                className={type === entryType ? "active" : ""}
                key={entryType}
                disabled={saving}
                aria-pressed={type === entryType}
                onClick={() => changeType(entryType)}
                type="button"
              >
                {entryDefinitions[entryType].shortLabel}
              </button>
            ))}
          </div>
        )}
        <form onSubmit={submit}>
          <fieldset className="entry-fields" disabled={saving}>
            <label className="form-field">
              <span>Когда</span>
              <input
                required
                type="datetime-local"
                value={occurredAt}
                onChange={(event) => setOccurredAt(event.target.value)}
              />
            </label>
            {type === "training" && (
              <Exercises key={pet.id} pet={pet.id} selection={{ names: exercises, select: setExercises }} />
            )}
            <div className="dynamic-fields">
              {definition.fields.map((field) => (
                <EntryFieldControl
                  field={field}
                  key={field.name}
                  value={values[field.name] ?? (field.name === "count" ? "1" : "")}
                  onChange={(value) => setValues((current) => ({ ...current, [field.name]: value }))}
                />
              ))}
            </div>
            <label className="form-field">
              <span>Заметка</span>
              <textarea
                placeholder="Что ещё важно запомнить?"
                rows={3}
                value={note}
                onChange={(event) => setNote(event.target.value)}
              />
            </label>
            {!editing && (
              <label className="file-picker">
                <input
                  accept="image/*,application/pdf"
                  multiple
                  type="file"
                  onChange={(event) => setFiles(Array.from(event.target.files ?? []).slice(0, 5))}
                />
                <span>＋ Фото или PDF</span>
                <small>{files.length ? `Выбрано: ${files.length}` : "до 5 файлов"}</small>
              </label>
            )}
          </fieldset>
          {error && <p role="alert" className="form-error">{error}</p>}
          <button ref={save} className="primary-button" disabled={saving} type="submit">
            {saving ? "Сохраняю…" : editing ? "Сохранить изменения" : "Записать"}
          </button>
        </form>
    </dialog>
  );
}

function TodayView({
  reminders,
  entries,
  onAdd,
  pet,
  onWalkSaved,
}: {
  reminders: React.ReactNode;
  pet: Pet;
  onWalkSaved: () => void;
  entries: Entry[];
  onAdd: (type: EntryType) => void;
}) {
  const petId = pet.id;
  const name = pet.name.trim();
  const today = new Date().toDateString();
  const todayEntries = entries.filter(
    (entry) => new Date(entry.occurred_at).toDateString() === today,
  );
  const latestWeight = entries.find((entry) => entry.type === "weight");
  const symptomsToday = todayEntries.filter((entry) => entry.type === "symptom").length;
  const walkMinutes = todayEntries
    .filter((entry) => entry.type === "walk")
    .reduce((sum, entry) => sum + Number(entry.payload.duration_minutes ?? 0), 0);

  return (
    <main>
      <section className="day-summary">
        <p className="eyebrow">Сегодня · {new Intl.DateTimeFormat("ru-RU", { day: "numeric", month: "long" }).format(new Date())}</p>
        <h2>{todayEntries.length ? "Сводка дня" : `Как ${name && name !== "Питомец" ? name : "питомец"} сегодня?`}</h2>
        <dl>
          <div><dt>Прогулки</dt><dd>{walkMinutes} мин</dd></div>
          <div><dt>Симптомы</dt><dd>{symptomsToday}</dd></div>
          <div><dt>Последний вес</dt><dd>{latestWeight ? `${latestWeight.payload.weight_kg} кг` : "—"}</dd></div>
        </dl>
      </section>

      <WalkTimer key={petId} petId={petId} onSaved={onWalkSaved} />
      {reminders}
      <QuickActions onSelect={onAdd} />

      <section>
        <div className="section-heading">
          <h2>Последнее</h2>
          <span>{todayEntries.length}</span>
        </div>
        <div className="entry-list">
          {todayEntries.slice(0, 5).map((entry) => (
            <EntryCard entry={entry} key={entry.id} />
          ))}
          {!todayEntries.length && <EmptyState text="Сегодня пока нет записей" />}
        </div>
      </section>
    </main>
  );
}

function EmptyState({ text }: { text: string }) {
  return (
    <div className="empty-state">
      <Icon name="note" />
      <p>{text}</p>
    </div>
  );
}

function HistoryView({
  entries,
  onDelete,
  onEdit,
  onReview,
}: {
  entries: Entry[];
  onDelete: (entry: Entry) => void;
  onEdit: (entry: Entry) => void;
  onReview: (entry: Entry) => void;
}) {
  const [filter, setFilter] = useState<EntryType | "all">("all");
  const filtered = filter === "all" ? entries : entries.filter((entry) => entry.type === filter);
  const groups = filtered.reduce<Record<string, Entry[]>>((result, entry) => {
    const key = localDateKey(entry.occurred_at);
    (result[key] ??= []).push(entry);
    return result;
  }, {});

  return (
    <main>
      <div className="page-title">
        <p className="eyebrow">ХРОНОЛОГИЯ</p>
        <h2>История</h2>
      </div>
      <div className="type-scroller history-filter">
        <button aria-pressed={filter === "all"} className={filter === "all" ? "active" : ""} onClick={() => setFilter("all")}>
          Все
        </button>
        {entryOrder.map((type) => (
          <button
            className={filter === type ? "active" : ""}
            key={type}
            aria-pressed={filter === type}
            onClick={() => setFilter(type)}
          >
            {entryDefinitions[type].shortLabel}
          </button>
        ))}
      </div>
      {Object.entries(groups).map(([day, dayEntries]) => (
        <section className="history-day" key={day}>
          <h3>{formatDay(`${day}T12:00:00`)}</h3>
          <div className="entry-list">
            {dayEntries.map((entry) => (
              <EntryCard entry={entry} key={entry.id} onDelete={onDelete} onEdit={onEdit} onReview={onReview} />
            ))}
          </div>
        </section>
      ))}
      {!filtered.length && <EmptyState text="Подходящих записей нет" />}
    </main>
  );
}

// API report boundaries are calendar dates, independent of the browser's local time.
const reportDate = new Intl.DateTimeFormat("ru-RU", { timeZone: "UTC", day: "numeric", month: "long" });
const reportNumber = new Intl.NumberFormat("ru-RU", { maximumFractionDigits: 2 });
const reportChange = new Intl.NumberFormat("ru-RU", {
  maximumFractionDigits: 2,
  signDisplay: "exceptZero",
});

function missingDayLabel(days: number, recorded?: number): string {
  if (!Number.isInteger(days) || days <= 0 || recorded === undefined
    || !Number.isInteger(recorded) || recorded < 0 || recorded > days) return "Нет данных";
  return `${days - recorded} из ${days}`;
}

function MissingDays({ summary, report }: { summary: Summary; report?: HealthReport }) {
  // ISO dates are parsed in UTC, so a change of local offset cannot shorten a calendar day.
  const days = (Date.parse(summary.to_date) - Date.parse(summary.from_date)) / 86_400_000 + 1;
  const current = report?.recorded_days?.current ?? summary.daily_counts.length;
  const previous = report?.recorded_days?.previous;
  return (
    <section aria-labelledby="missing-days">
      <div className="section-heading">
        <h2 id="missing-days">Дни без записей</h2>
      </div>
      <div className="report-list">
        <div>
          <span>Выбранный период</span>
          <strong>{missingDayLabel(days, current)}</strong>
        </div>
        <div>
          <span>Прошлый период</span>
          <strong>{missingDayLabel(report?.comparison.previous.period_days ?? days, previous)}</strong>
        </div>
      </div>
    </section>
  );
}

function HealthMetrics({ report, canCompare }: { report: HealthReport; canCompare: boolean }) {
  const { comparison, recorded_days: recorded } = report;
  const { current, previous, symptom_free_day_share, symptom_episodes_per_7_days } = comparison;
  return (
    <section>
      <div className="section-heading">
        <h2>Здоровье</h2>
      </div>
      {recorded && (
        <p className="subtle-status">
          Дней с записями за этот период — {recorded.current} из {current.period_days},
          за прошлый — {recorded.previous} из {previous.period_days}.
        </p>
      )}
      <p className="subtle-status">
        {canCompare
          ? `Предыдущий период ${reportDate.format(new Date(previous.from_date))} — ${reportDate.format(new Date(previous.to_date))}. `
          : recorded ? "За прошлый период записей нет. "
          : "В этом отчёте нет данных о заполнении прошлого периода. "}
        Расчёт включает все календарные дни. По пропускам нельзя судить о самочувствии.
      </p>
      <div className="report-list health-report-list">
        <div>
          <span>Дни без записанных симптомов</span>
          <strong>{current.symptom_free_days} из {current.period_days}</strong>
          {canCompare && <small>{reportChange.format(symptom_free_day_share.absolute * 100)} п. п. к прошлому периоду</small>}
        </div>
        <div>
          <span>Эпизоды симптомов за 7 дней</span>
          <strong>{reportNumber.format(current.symptom_episodes_per_7_days)}</strong>
          {canCompare && <small>{reportChange.format(symptom_episodes_per_7_days.absolute)} к прошлому периоду</small>}
        </div>
      </div>
      {Object.keys(current.symptom_counts).length > 0 && (
        <div className="report-list health-symptoms">
          {Object.entries(current.symptom_counts).map(([key, count]) => (
            <div key={key}>
              <span>{labels[key] ?? key}</span>
              <strong>{count}</strong>
            </div>
          ))}
        </div>
      )}
    </section>
  );
}

function FoodAssociations({ food_associations }: Pick<HealthReport, "food_associations">) {
  return (
    <section>
      <div className="section-heading">
        <h2>Симптомы после кормления</h2>
      </div>
      <p className="subtle-status">
        Учитываются записи за выбранный период и задержки до 24 часов.
        Связь по времени не доказывает причинность.
      </p>
      {food_associations.length === 0 ? (
        <EmptyState text="Для расчёта нужно не менее трёх кормлений одним видом еды за период" />
      ) : (
        <div className="report-list health-report-list">
          {food_associations.map((association) => (
            <div key={association.food}>
              <strong>{association.food}</strong>
              <span>{reportNumber.format(association.association_rate * 100)}%</span>
              <small>
                {association.feedings_followed_by_symptom} из {association.feeding_count} кормлений с последующими симптомами
                {association.median_latency_hours !== null && ` · медианная задержка ${reportNumber.format(association.median_latency_hours)} ч`}
              </small>
              {Object.keys(association.symptom_counts).length > 0 && (
                <small>
                  {Object.entries(association.symptom_counts)
                    .map(([key, count]) => `${labels[key] ?? key} ${count}`)
                    .join(" · ")}
                </small>
              )}
            </div>
          ))}
        </div>
      )}
    </section>
  );
}

function ReportView({ entries, online, timeZone }: { entries: Entry[]; online: boolean; timeZone?: string }) {
  const calendarDay = useMemo(() => reportCalendar(timeZone), [timeZone]);
  const today = calendarDay(new Date());
  const monthAgo = new Date(today);
  monthAgo.setUTCDate(monthAgo.getUTCDate() - 30);
  const [customFrom, setFrom] = useState<string>();
  const [customTo, setTo] = useState<string>();
  const from = customFrom ?? monthAgo.toISOString().slice(0, 10);
  const to = customTo ?? today;
  const cachedSummary = useMemo(
    () => localSummary(entries, from, to, calendarDay), [entries, from, to, calendarDay],
  );
  const [serverSummary, setServerSummary] = useState<Summary>();
  const [serverHealth, setServerHealth] = useState<HealthReport>();
  const [healthError, setHealthError] = useState(false);
  const [summaryError, setSummaryError] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const validRange = Boolean(from && to && from <= to);
  const pending = entries.some((entry) => entry.sync_status && entry.sync_status !== "synced");
  const useServer = validRange && online && !pending;

  useEffect(() => {
    setServerSummary(undefined);
    setServerHealth(undefined);
    setHealthError(false);
    setSummaryError(false);
    if (!useServer) return;

    const controller = new AbortController();
    const { signal } = controller;
    fetchSummary(from, to, signal)
      .then((result) => {
        if (signal.aborted) return;
        if (result.from_date === from && result.to_date === to) setServerSummary(result);
        else setSummaryError(true);
      })
      .catch(() => {
        if (!signal.aborted) setSummaryError(true);
      });
    fetchHealthReport(from, to, signal)
      .then((result) => {
        if (signal.aborted) return;
        const current = result.comparison.current;
        if (current.from_date === from && current.to_date === to) setServerHealth(result);
        else setHealthError(true);
      })
      .catch(() => {
        if (!signal.aborted) setHealthError(true);
      });
    return () => controller.abort();
  }, [entries, from, to, useServer, refresh]);

  const remote = useServer && serverSummary?.from_date === from && serverSummary.to_date === to
    ? serverSummary : undefined;
  const details = useServer && serverHealth?.comparison.current.from_date === from
    && serverHealth.comparison.current.to_date === to ? serverHealth : undefined;
  const summary = remote ?? cachedSummary;
  // Never combine remote health metrics with cached counts or a different server snapshot.
  const recorded = details?.recorded_days?.current;
  const mismatch = remote && recorded !== undefined
    && (recorded !== remote.daily_counts.length || (recorded === 0) !== (remote.total_entries === 0));
  const healthReport = remote && !mismatch ? details : undefined;
  const noRecords = summary.total_entries === 0;
  const canCompare = !noRecords && (healthReport?.recorded_days?.previous ?? 0) > 0;
  const scores = noRecords ? {} : healthReport?.comparison.current.average_scores ?? summary.average_scores;
  // Legacy basic summaries can combine energy from walks and wellbeing.
  const mixedEnergy = !healthReport && summary === serverSummary && summary.counts_by_type.walk > 0;
  const maxDaily = Math.max(1, ...summary.daily_counts.map((item) => item.count));
  return (
    <main>
      <div className="page-title">
        <p className="eyebrow">НАБЛЮДЕНИЯ</p>
        <h2>Отчёты</h2>
      </div>
      <div className="date-range">
        <label>
          <span>С</span>
          <input type="date" value={from} onChange={(event) => setFrom(event.target.value)} />
        </label>
        <label>
          <span>По</span>
          <input type="date" value={to} onChange={(event) => setTo(event.target.value)} />
        </label>
      </div>
      {!validRange && <p className="subtle-status" role="status">Выберите корректный период</p>}
      {validRange && !online && <p className="subtle-status" role="status">Показаны сохранённые записи. Аналитика здоровья требует связи с сервером.</p>}
      {validRange && online && pending && (
        <p className="subtle-status" role="status">Есть неотправленные записи. Показана локальная сводка.</p>
      )}
      {useServer && !healthReport && (
        <p className="subtle-status" role="status">
          {summaryError ? "Не удалось загрузить сводку. Показаны сохранённые записи."
            : mismatch ? "Данные изменились. Обновите отчёт для сравнения."
            : healthError ? "Не удалось загрузить аналитику здоровья"
            : details && !remote ? "Жду сводку с сервера…" : "Обновляю с сервера…"}
        </p>
      )}
      {useServer && (mismatch || summaryError || healthError) && (
        <button className="secondary-button" type="button" onClick={() => setRefresh((value) => value + 1)}>
          Обновить отчёт
        </button>
      )}
      <section className="report-lead">
        <strong>{summary.total_entries}</strong>
        <span>наблюдений за период</span>
      </section>
      {validRange && (remote || !useServer || summaryError) && (
        <MissingDays summary={summary} report={healthReport} />
      )}
      {healthReport && (noRecords
        ? <EmptyState text="За выбранный период записей нет. По пропускам нельзя судить о самочувствии." />
        : <HealthMetrics report={healthReport} canCompare={canCompare} />
      )}
      <section>
        <div className="section-heading">
          <h2>Активность</h2>
          <span>по дням</span>
        </div>
        <div className="bar-chart">
          {summary.daily_counts.length ? (
            summary.daily_counts.map((item) => (
              <div className="bar-column" key={item.date}>
                <div
                  className="bar"
                  style={{ height: `${Math.max(8, (item.count / maxDaily) * 100)}%` }}
                  title={`${item.date}: ${item.count}`}
                />
                <span>{new Date(item.date).getUTCDate()}</span>
              </div>
            ))
          ) : (
            <EmptyState text="Нет данных за этот период" />
          )}
        </div>
      </section>
      <section>
        <div className="section-heading">
          <h2>По типам</h2>
        </div>
        <div className="report-list">
          {Object.entries(summary.counts_by_type)
            .sort(([, left], [, right]) => right - left)
            .map(([type, count]) => (
              <div key={type}>
                <span>{entryDefinitions[type as EntryType]?.label ?? type}</span>
                <strong>{count}</strong>
              </div>
            ))}
        </div>
      </section>
      <section>
        <div className="section-heading">
          <h2>Средние оценки</h2>
          <span>из 5</span>
        </div>
        <div className="score-report">
          {Object.entries(scores).map(([key, value]) => {
            const delta = healthReport?.comparison.average_scores[key];
            return (
              <div key={key}>
                <span>{key === "energy" && mixedEnergy ? "Бодрость с учётом прогулок" : labels[key] ?? key}</span>
                <div>
                  <i style={{ width: `${(value / 5) * 100}%` }} />
                </div>
                <strong>{reportNumber.format(value)}</strong>
                {canCompare && delta && <small>{reportChange.format(delta.absolute)} к прошлому периоду</small>}
              </div>
            );
          })}
          {!Object.keys(scores).length && <EmptyState text="Пока нет оценок" />}
        </div>
      </section>
      {summary.weight_series.length > 0 && (
        <section>
          <div className="section-heading">
            <h2>Вес</h2>
            <span>последние измерения</span>
          </div>
          <div className="weight-list">
            {summary.weight_series.slice(-6).reverse().map((item) => (
              <div key={item.occurred_at}>
                <span>{formatDateTime(item.occurred_at, timeZone)}</span>
                <strong>{item.weight_kg} кг</strong>
              </div>
            ))}
          </div>
        </section>
      )}
      {healthReport && !noRecords && <FoodAssociations food_associations={healthReport.food_associations} />}
    </main>
  );
}

function SettingsView({ pet, onPetUpdated }: { pet: Pet; onPetUpdated: (pet: Pet) => void }) {
  const [form, setForm] = useState(pet);
  const [status, setStatus] = useState("");
  const savePet = async (event: React.FormEvent) => {
    event.preventDefault();
    setStatus("Сохраняю…");
    try {
      const updated = await updatePet({
        name: form.name,
        species: form.species,
        breed: form.breed,
        birth_date: form.birth_date,
      }, form.version);
      await setMeta("pet", updated);
      setForm(updated);
      onPetUpdated(updated);
      setStatus("Сохранено");
    } catch (reason) {
      setStatus(reason instanceof Error ? reason.message : "Нужна связь с сервером");
    }
  };
  return (
    <main>
      <div className="page-title">
        <p className="eyebrow">СИСТЕМА</p>
        <h2>Настройки</h2>
      </div>
      <Exercises key={pet.id} pet={pet.id} />
      <section className="settings-card">
        <h3>{pet.name.trim() ? `Профиль · ${pet.name.trim()}` : "Профиль питомца"}</h3>
        <form onSubmit={savePet}>
          <label className="form-field">
            <span>Имя</span>
            <input
              required
              value={form.name}
              onChange={(event) => setForm({ ...form, name: event.target.value })}
            />
          </label>
          <label className="form-field">
            <span>Порода</span>
            <input
              value={form.breed ?? ""}
              onChange={(event) => setForm({ ...form, breed: event.target.value || null })}
            />
          </label>
          <label className="form-field">
            <span>Дата рождения</span>
            <input
              type="date"
              value={form.birth_date ?? ""}
              onChange={(event) => setForm({ ...form, birth_date: event.target.value || null })}
            />
          </label>
          <button className="secondary-button" type="submit">
            Сохранить профиль
          </button>
          {status && <p className="subtle-status">{status}</p>}
        </form>
      </section>
      <AccountSettings />
      <section className="settings-card">
        <h3>Данные</h3>
        <p>Полный архив содержит JSON, CSV и все прикреплённые файлы.</p>
        <a className="secondary-button download-link" href={protectedUrl("/api/v1/export?include_exercises=true")}>
          Скачать экспорт
        </a>
      </section>
      <section className="settings-card">
        <h3>О приложении</h3>
        <p>
          NeroOps хранит наблюдения и помогает замечать изменения. Он не ставит диагнозы и не
          заменяет ветеринара.
        </p>
        <span className="version">Версия 0.1.0</span>
      </section>
    </main>
  );
}

function Navigation({ active, onChange, onAdd }: {
  active: Tab; onChange: (tab: Tab) => void; onAdd: () => void;
}) {
  const tabButton = (tab: Tab, label: string) => (
    <button aria-current={active === tab ? "page" : undefined}
      className={active === tab ? "active" : ""}
      onClick={() => {
        onChange(tab);
        window.scrollTo(0, 0);
      }}
      type="button"
    >
      <span><Icon name={tab} /></span>
      {label}
    </button>
  );
  return (
    <nav aria-label="Дневник" className="bottom-nav">
      {tabButton("today", "Сегодня")}
      {tabButton("history", "История")}
      <button className="nav-add" onClick={onAdd} type="button" aria-label="Добавить">
        <Icon name="add" />
      </button>
      {tabButton("reports", "Отчёты")}
      {tabButton("settings", "Ещё")}
    </nav>
  );
}

export default function App() {
  const [storageError, setError] = useState("");
  useEffect(() => {
    const report = (event: Event) => setError((event as CustomEvent<string>).detail);
    window.addEventListener("neroops-storage-error", report);
    return () => window.removeEventListener("neroops-storage-error", report);
  }, []);
  if (storageError) return (
    <main className="app-shell">
      <p role="alert">{storageError}</p>
      <button className="primary-button" onClick={() => location.reload()}>Повторить</button>
    </main>
  );
  return <Diary />;
}

function Diary() {
  const [tab, setTab] = useState<Tab>("today");
  const [pet, setPet] = useState<Pet>();
  const [timeZone, setTimeZone] = useState<string>();
  const [entries, setEntries] = useState<Entry[]>([]);
  const schedule = useReminders(pet?.id);
  const [dose, setDose] = useState<Dose>();
  const [formType, setFormType] = useState<EntryType>();
  const [editing, setEditing] = useState<Entry>();
  const [review, setReview] = useState<Entry>();
  const [online, setOnline] = useState(navigator.onLine);
  const [syncTick, setSyncTick] = useState(0);
  const pendingCount = useMemo(
    () => entries.filter((entry) => entry.sync_status && entry.sync_status !== "synced").length,
    [entries],
  );

  const loadLocal = useCallback(async () => {
    const [cachedEntries, cachedPet, cachedZone] = await Promise.all([
      getCachedEntries(),
      getMeta<Pet>("pet"),
      getMeta<unknown>("timezone"),
    ]);
    setTimeZone(validDiaryZone(cachedZone));
    setEntries(cachedEntries);
    if (cachedPet) setPet(cachedPet);
  }, []);

  // Keep history and the queue badge current even when Today is not mounted.
  const walkChannel = useRef<BroadcastChannel | null>(null);
  useEffect(() => {
    if (!pet?.id) return;
    if ("BroadcastChannel" in window) {
      walkChannel.current = new BroadcastChannel(`neroops-walk:${pet.id}`);
      walkChannel.current.onmessage = ({ data }) => {
        if (data === "saved" || data === "synced") void loadLocal();
      };
    }
    window.addEventListener("focus", loadLocal);
    return () => {
      window.removeEventListener("focus", loadLocal);
      walkChannel.current?.close();
      walkChannel.current = null;
    };
  }, [pet?.id, loadLocal]);

  const runSync = useCallback(async () => {
    if (!navigator.onLine) {
      setOnline(false);
      await loadLocal();
      return;
    }
    try {
      const bootstrap = await fetchBootstrap();
      await syncQueue(bootstrap, () => setSyncTick((value) => value + 1));
      await fetchAllEntries();
      setTimeZone(validDiaryZone(bootstrap.timezone));
      setPet(bootstrap.pet);
      setOnline(true);
    } catch {
      setOnline(false);
    } finally {
      await loadLocal();
    }
  }, [loadLocal]);

  // Queue a fresh pass for changes made while another tab or request is syncing.
  const localSync = useRef(Promise.resolve());
  const synchronize = useCallback(async () => {
    if (navigator.locks) return navigator.locks.request("neroops-sync", runSync);
    localSync.current = localSync.current.then(runSync, runSync);
    return localSync.current;
  }, [runSync]);

  useEffect(() => {
    loadLocal().then(synchronize).catch(() => loadLocal());
  }, [loadLocal, synchronize]);

  useEffect(() => {
    const connected = async () => {
      if (currentAccount()?.id && !await stillSignedIn()) {
        setOnline(false);
        return;
      }
      setOnline(true);
      synchronize();
    };
    const disconnected = () => setOnline(false);
    window.addEventListener("online", connected);
    window.addEventListener("offline", disconnected);
    return () => {
      window.removeEventListener("online", connected);
      window.removeEventListener("offline", disconnected);
    };
  }, [synchronize]);

  useEffect(() => {
    loadLocal();
  }, [syncTick, loadLocal]);

  useEffect(() => {
    const updateConnection = async () => {
      setOnline(navigator.onLine && (await (currentAccount()?.id ? stillSignedIn() : checkHealth())));
    };
    const timer = window.setInterval(updateConnection, 5000);
    if (currentAccount()?.id) window.addEventListener("focus", updateConnection);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener("focus", updateConnection);
    };
  }, []);

  const closeForm = () => {
    setDose(undefined);
    setReview(undefined);
    setFormType(undefined);
    setEditing(undefined);
  };

  const saved = async () => {
    closeForm();
    await loadLocal();
    await synchronize();
  };

  const walkSaved = async () => {
    const channel = walkChannel.current;
    channel?.postMessage("saved");
    await loadLocal();
    await synchronize();
    if (channel === walkChannel.current) channel?.postMessage("synced");
  };

  const removeEntry = async (entry: Entry) => {
    if (!window.confirm("Удалить эту запись?")) return;
    if (entry.sync_status && entry.sync_status !== "synced") {
      await discardQueueItem(entry.id);
    } else {
      if (!navigator.onLine) {
        window.alert("Для удаления сохранённой записи нужна связь с сервером.");
        return;
      }
      try {
        await deleteServerEntry(entry.id, entry.version);
      } catch (error) {
        window.alert(error instanceof Error ? error.message : "Не удалось удалить запись");
        await synchronize();
        return;
      }
      await removeCachedEntry(entry.id);
    }
    await loadLocal();
  };

  if (!pet) {
    return (
      <div className="boot-screen">
        <span className="boot-logo">N</span>
        <p>Загружаю NeroOps…</p>
      </div>
    );
  }

  return (
    <div className="app-shell">
      <Header pet={pet} pendingCount={pendingCount} online={online} onSync={synchronize} />
      {tab === "today" && <TodayView entries={entries} onAdd={setFormType} pet={pet} onWalkSaved={walkSaved}
        reminders={<MedicationReminders key={"reminders-" + pet.id} schedule={schedule} record={item => {
          setDose(item); setFormType("medication");
        }} />} />}
      {tab === "history" && (
        <HistoryView
          entries={entries}
          onDelete={removeEntry}
          onReview={setReview}
          onEdit={(entry) => {
            setEditing(entry);
            setFormType(entry.type);
          }}
        />
      )}
      {tab === "reports" && <ReportView entries={entries} online={online} timeZone={timeZone} />}
      {tab === "settings" && <SettingsView pet={pet} onPetUpdated={setPet} />}
      <Navigation active={tab} onChange={setTab} onAdd={() => setFormType("note")} />
      {review && <QueueReview entry={review} close={closeForm} saved={saved} />}
      {formType && (
        <EntryForm
          editing={editing}
          initialDose={dose}
          initialType={formType}
          pet={pet}
          onClose={closeForm}
          recordDose={schedule.recordDose}
          onSaved={saved}
        />
      )}
    </div>
  );
}
