import { describe, expect, it } from "vitest";
import { occurrence, reminder, calendar } from "./reminders";

const sample = () => reminder("Пример", "2030-05-05T11:00", true);

describe("device-local reminders", () => {
  it("never reports an upcoming or disabled dose as missed", () => {
    const entry = sample();
    const first = new Date(2030,4,5,11);
    const result = occurrence(entry, new Date(+first - 1));
    expect(result.due).toBeUndefined();
    expect(result.next).toEqual(first);
    expect(occurrence({...entry, enabled:false},first)).toEqual({});
  });

  it("tracks notification and acknowledgement independently by local date", () => {
    const entry = sample();
    const day = new Date(2030,4,9,11);
    const result = occurrence(entry, day);
    expect(result.due).toEqual("2030-05-09");
    expect(result.notify).toBe(true);
    expect(result.next).toEqual(new Date(2030,4,10,11));
    const sent = {...entry, notified: result.due};
    expect(occurrence(sent, day).notify).toBeFalsy();
    expect(occurrence(sent, new Date(+day - 3600000)).notify).toBeFalsy();
    const completed = {...sent,handled:result.due};
    expect(occurrence(completed, day).due).toBeUndefined();
    expect(occurrence(completed, result.next!).notify).toBe(true);
  });

  it("does not repeat a one-off event or include the drug in calendar metadata", () => {
    const entry = {...sample(), daily:false};
    const day = new Date(2030,4,9);
    expect(occurrence(entry,day).due).toBe("2030-05-05");
    expect(occurrence(entry,day).next).toBeUndefined();
    expect(occurrence({...entry,handled:"2030-05-05"},day).due).toBeUndefined();
    const body = calendar(entry,day);
    expect(body).not.toMatch(/Пример|RRULE/);
    expect(body).toContain("DTSTART:20300505T110000\r\n");
    expect(body).toContain("TRIGGER:PT0M");
  });

  it("rejects missing names and invalid local dates", () => {
    for (const value of ["", " ", "a".repeat(201)]) {
      expect(() => reminder(value, "2030-04-01T12:00", false)).toThrow();
    }
    expect(() => reminder("A", "2030-02-30T12:00", false)).toThrow();
  });
});
