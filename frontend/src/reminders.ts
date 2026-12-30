import { dateInput } from "./utils";

export type Reminder = {
  id: string;
  name: string;
  start: string;
  daily: boolean;
  enabled: boolean;
  notified?: string;
  handled?: string;
};

export function reminder(name: string, start: string, daily: boolean): Reminder {
  name = name.trim();
  if (!name || name.length > 200) throw new Error("Введите название до 200 знаков.");
  if (!/^\d{4}-\d\d-\d\dT\d\d:\d\d$/.test(start) ||
      !Number.isFinite(Date.parse(start)) ||
      new Date(start + ":00Z").toISOString().slice(0, 16) !== start) {
    throw new Error("Проверьте дату и время.");
  }
  return { id: crypto.randomUUID(), name, start, daily, enabled: true };
}

type Occurrence = { due?: string; next?: Date; notify?: boolean };

// Floating wall time follows the device on travel. Native local Date construction
// shifts a spring gap forward and uses the earlier instant in a repeated hour.
export function occurrence(item: Reminder, now: Date): Occurrence {
  if (!item.enabled) return {};
  const start = new Date(item.start);
  if (now < start) return { next: start };
  let day = item.start.slice(0, 10);
  let next: Date | undefined;
  if (item.daily) {
    const [hour, minute] = item.start.slice(11).split(":").map(Number);
    const local = (offset: number) =>
      new Date(now.getFullYear(), now.getMonth(), now.getDate() + offset, hour, minute);
    const offset = now < local(0) ? -1 : 0;
    day = dateInput(local(offset));
    next = local(offset + 1);
  }
  if (item.handled && item.handled >= day) return { next };
  return { due: day, next, notify: !item.notified || item.notified < day };
}

// Avoid including medication names or a diary identifier in external calendars.
export function calendar(item: Reminder, now: Date): string {
  const stamp = now.toISOString().split(".")[0].replace(/[-:]/g, "") + "Z";
  return [
    "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//NeroOps//Reminders//RU",
    "BEGIN:VEVENT", "UID:" + item.id + "@neroops.local", "DTSTAMP:" + stamp,
    "DTSTART:" + item.start.replace(/[-:]/g, "") + "00", "DURATION:PT5M",
    ...(item.daily ? ["RRULE:FREQ=DAILY"] : []),
    "SUMMARY:Проверить дневник NeroOps", "CLASS:PRIVATE",
    "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:PT0M", "DESCRIPTION:NeroOps",
    "END:VALARM", "END:VEVENT", "END:VCALENDAR", "",
  ].join("\r\n");
}
