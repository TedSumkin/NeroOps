import type { EntryType } from "./types";

// Decorative line icons. The accompanying text or button supplies the name.
const paths = {
  today: "M3 10L12 3l9 7v10a1 1 0 0 1-1 1h-5v-7H9v7H4a1 1 0 0 1-1-1Z",
  history: "M7 3v4m10-4v4M3 10h18M6 5h12q3 0 3 3v10q0 3-3 3H6q-3 0-3-3V8q0-3 3-3ZM7 14h1m3 0h1m3 0h1m-9 3h1m3 0h1",
  reports: "M4 20h16M6 16v-5m6 5V4m6 12V8",
  settings: "M5 11a1 1 0 1 0 0 2 1 1 0 1 0 0-2m7 0a1 1 0 1 0 0 2 1 1 0 1 0 0-2m7 0a1 1 0 1 0 0 2 1 1 0 1 0 0-2",
  bell: "M10 20a2.5 2.5 0 0 0 4 0M12 2v2M5 11a7 7 0 1 1 14 0v2l2 4H3l2-4Z",
  add: "M5 12h14m-7-7v14",
  arrow: "M9 6l6 6-6 6",
  close: "M6 6l12 12M6 18L18 6",
  feeding: "M3 10h18l-3 9H6ZM5 10a4 4 0 0 1 7-3 4 4 0 0 1 7 3m-9 4h4",
  walk: "M6 18q0-3 4-6 2-1.5 4 0 4 3 4 6c0 4-4 1-6 1s-6 3-6-1ZM4 9a1.5 2 0 1 0 0 4 1.5 2 0 1 0 0-4m5-5a1.5 2 0 1 0 0 4 1.5 2 0 1 0 0-4m6 0a1.5 2 0 1 0 0 4 1.5 2 0 1 0 0-4m5 5a1.5 2 0 1 0 0 4 1.5 2 0 1 0 0-4",
  symptom: "M2 12h5l3-8 4 16 3-8h5",
  wellbeing: "M12 21Q2 14 2 9c0-6 7-7 10-2 3-5 10-4 10 2q0 5-10 12Z",
  training: "M12 3a9 9 0 1 0 .1 0M8 12l3 3 5-6",
  medication: "M4.5 12.5l8-8a5 5 0 0 1 7 7l-8 8a5 5 0 0 1-7-7Zm4-4 7 7",
  weight: "M6 3h12q3 0 3 3v12q0 3-3 3H6q-3 0-3-3V6q0-3 3-3ZM7 9q5-4 10 0m-5 4 2-3",
  vet_visit: "M9 7V4h6v3M5 7h14q2 0 2 2v9q0 2-2 2H5q-2 0-2-2V9q0-2 2-2ZM9 14h6m-3-3v6",
  note: "M5 3h14v13l-5 5H5Zm9 18v-5h5M9 8h6m-6 4h4",
};

export function Icon({ name }: { name: keyof typeof paths }) {
  return (
    <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor"
      strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={paths[name]} />
    </svg>
  );
}

export function EntryIcon({ type }: { type: EntryType }) {
  return <span className={`entry-mark ${type}`}><Icon name={type} /></span>;
}
