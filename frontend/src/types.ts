export type EntryType =
  | "feeding"
  | "walk"
  | "symptom"
  | "wellbeing"
  | "training"
  | "medication"
  | "weight"
  | "vet_visit"
  | "note";

export type SyncStatus = "pending" | "syncing" | "synced" | "failed";

export interface Pet {
  id: string;
  version?: number;
  name: string;
  species: string;
  breed: string | null;
  birth_date: string | null;
}

export interface Attachment {
  id: string;
  filename: string;
  mime_type: string;
  size_bytes: number;
  sha256: string;
  created_at: string;
  url: string;
}

export interface Entry {
  id: string;
  version?: number;
  pet_id: string;
  type: EntryType;
  occurred_at: string;
  note: string | null;
  payload: Record<string, unknown>;
  created_at?: string;
  updated_at?: string;
  attachments: Attachment[];
  sync_status?: SyncStatus;
  sync_error?: string;
  sync_review?: string;
}

export interface QueuedFile {
  id: string;
  name: string;
  type: string;
  blob: Blob;
}

export interface QueueItem {
  id: string;
  entry: Entry;
  files: QueuedFile[];
  status: SyncStatus;
  error?: string;
  safeAttempt?: boolean;
  reviewId?: string;
}

export interface Bootstrap {
  timezone?: string;
  revision?: number;
  capabilities?: { safe_retries: boolean; require_if_match: boolean };
  pet: Pet;
  entry_types: Array<{ value: EntryType; label: string }>;
  recent_entries: Entry[];
  server_time: string;
}

export interface Summary {
  from_date: string;
  to_date: string;
  total_entries: number;
  counts_by_type: Record<string, number>;
  symptom_counts: Record<string, number>;
  average_scores: Record<string, number>;
  weight_series: Array<{ occurred_at: string; weight_kg: number }>;
  daily_counts: Array<{ date: string; count: number }>;
}

export interface HealthPeriodMetrics {
  from_date: string;
  to_date: string;
  period_days: number;
  symptom_free_days: number;
  symptom_free_day_share: number;
  symptom_days: number;
  total_symptom_episodes: number;
  symptom_episodes_per_7_days: number;
  symptom_counts: Record<string, number>;
  average_scores: Record<string, number>;
}

export interface MetricDelta {
  current: number;
  previous: number;
  absolute: number;
  relative: number | null;
}

export interface PeriodComparison {
  current: HealthPeriodMetrics;
  previous: HealthPeriodMetrics;
  symptom_free_day_share: MetricDelta;
  symptom_episodes_per_7_days: MetricDelta;
  average_scores: Record<string, MetricDelta>;
}

export interface FoodSymptomAssociation {
  food: string;
  feeding_count: number;
  feedings_followed_by_symptom: number;
  association_rate: number;
  symptom_counts: Record<string, number>;
  median_latency_hours: number | null;
}

export interface HealthReport {
  recorded_days?: { current: number; previous: number };
  comparison: PeriodComparison;
  food_associations: FoodSymptomAssociation[];
}

