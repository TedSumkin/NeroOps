from datetime import UTC, date, datetime
from typing import Annotated, Any, Literal
from uuid import UUID

from pydantic import (
    AfterValidator,
    AwareDatetime,
    BaseModel,
    ConfigDict,
    Field,
    TypeAdapter,
    field_validator,
    model_validator,
)

from neroops.models import EntryType

Score = Annotated[int, Field(ge=1, le=5)]
PositiveFloat = Annotated[float, Field(gt=0)]
NonNegativeFloat = Annotated[float, Field(ge=0)]


class StrictPayload(BaseModel):
    model_config = ConfigDict(extra="forbid")


class FeedingPayload(StrictPayload):
    food: str = Field(min_length=1, max_length=200)
    amount: PositiveFloat | None = None
    unit: Literal["g", "kg", "ml", "portion", "piece"] | None = None
    appetite: Score | None = None
    reaction: str | None = Field(default=None, max_length=500)


class WalkPayload(StrictPayload):
    duration_minutes: Annotated[int, Field(gt=0, le=1440)]
    distance_km: NonNegativeFloat | None = None
    energy: Score | None = None
    quality: Score | None = None
    ended_at: AwareDatetime | None = None

    @field_validator("ended_at")
    @classmethod
    def utc_end(cls, value: datetime | None) -> datetime | None:
        return validate_utc_range(value).astimezone(UTC) if value is not None else None


class SymptomPayload(StrictPayload):
    category: Literal[
        "digestion",
        "stool",
        "vomiting",
        "reflux",
        "gas",
        "pain",
        "limping",
        "skin",
        "breathing",
        "other",
        "ears",
    ]
    severity: Score
    count: Annotated[int, Field(ge=1, le=100)] = 1
    body_area: str | None = Field(default=None, max_length=100)
    description: str | None = Field(default=None, max_length=1000)


class WellbeingPayload(StrictPayload):
    appetite: Score
    energy: Score
    mood: Score
    sleep: Score | None = None
    pain: Score | None = None


class TrainingPayload(StrictPayload):
    duration_minutes: Annotated[int, Field(gt=0, le=1440)]
    commands: list[str] = Field(default_factory=list, max_length=30)
    engagement: Score | None = None
    result: str | None = Field(default=None, max_length=500)

    @field_validator("commands")
    @classmethod
    def normalize_commands(cls, commands: list[str]) -> list[str]:
        return [command.strip() for command in commands if command.strip()]


class MedicationPayload(StrictPayload):
    name: str = Field(min_length=1, max_length=200)
    dose: PositiveFloat
    unit: Literal["mg", "ml", "tablet", "capsule", "drop", "dose"]


class WeightPayload(StrictPayload):
    weight_kg: Annotated[float, Field(gt=0, le=200)]


class VetVisitPayload(StrictPayload):
    reason: str = Field(min_length=1, max_length=1000)
    diagnosis: str | None = Field(default=None, max_length=2000)
    recommendations: str | None = Field(default=None, max_length=4000)
    follow_up_date: date | None = None


class NotePayload(StrictPayload):
    title: str | None = Field(default=None, max_length=200)


PAYLOAD_MODELS: dict[EntryType, type[StrictPayload]] = {
    EntryType.feeding: FeedingPayload,
    EntryType.walk: WalkPayload,
    EntryType.symptom: SymptomPayload,
    EntryType.wellbeing: WellbeingPayload,
    EntryType.training: TrainingPayload,
    EntryType.medication: MedicationPayload,
    EntryType.weight: WeightPayload,
    EntryType.vet_visit: VetVisitPayload,
    EntryType.note: NotePayload,
}


def validate_payload(entry_type: EntryType, payload: dict[str, Any]) -> dict[str, Any]:
    model = PAYLOAD_MODELS[entry_type]
    normalized = TypeAdapter(model).validate_python(payload).model_dump(mode="json")
    # Legacy creation fingerprints include every nullable field known at the time.
    if entry_type == EntryType.walk and normalized["ended_at"] is None:
        del normalized["ended_at"]
    return normalized


def validate_walk_interval(entry_type: EntryType, start: datetime, payload: dict[str, Any]) -> None:
    """Check actual taps independently of the owner's corrected duration."""
    if entry_type == EntryType.walk and payload.get("ended_at"):
        if start.tzinfo is None:
            start = start.replace(tzinfo=UTC)
        if datetime.fromisoformat(payload["ended_at"]) < start:
            raise ValueError("Walk ends before it starts")


class PetRead(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: str
    version: int
    name: str
    species: str
    breed: str | None
    birth_date: date | None


class PetUpdate(BaseModel):
    name: str = Field(min_length=1, max_length=100)
    species: str = Field(default="dog", min_length=1, max_length=50)
    breed: str | None = Field(default=None, max_length=100)
    birth_date: date | None = None


class AttachmentRead(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: str
    filename: str
    mime_type: str
    size_bytes: int
    sha256: str
    created_at: datetime
    url: str | None = None

    @model_validator(mode="after")
    def add_url(self) -> "AttachmentRead":
        self.url = f"/api/v1/attachments/{self.id}"
        return self


def validate_utc_range(value: datetime) -> datetime:
    if value.tzinfo is not None:
        try:
            value.astimezone(UTC)
        except OverflowError as error:
            raise ValueError("Timestamp outside supported UTC range") from error
    return value


EntryTimestamp = Annotated[datetime, AfterValidator(validate_utc_range)]


class EntryBase(BaseModel):
    id: UUID
    pet_id: UUID
    type: EntryType
    occurred_at: EntryTimestamp
    note: str | None = Field(default=None, max_length=4000)
    payload: dict[str, Any] = Field(default_factory=dict)

    @model_validator(mode="after")
    def check_payload(self) -> "EntryBase":
        self.payload = validate_payload(self.type, self.payload)
        validate_walk_interval(self.type, self.occurred_at, self.payload)
        return self


class EntryCreate(EntryBase):
    pass


class EntryUpdate(BaseModel):
    occurred_at: EntryTimestamp | None = None
    note: str | None = Field(default=None, max_length=4000)
    payload: dict[str, Any] | None = None


class EntryRead(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: str
    version: int
    pet_id: str
    type: EntryType
    occurred_at: datetime
    note: str | None
    payload: dict[str, Any]
    created_at: datetime
    updated_at: datetime
    attachments: list[AttachmentRead] = Field(default_factory=list)


class EntryPage(BaseModel):
    revision: int
    items: list[EntryRead]
    total: int
    limit: int
    offset: int


class CatalogItem(BaseModel):
    value: str
    label: str


class SyncCapabilities(BaseModel):
    safe_retries: bool
    require_if_match: bool


class BootstrapResponse(BaseModel):
    timezone: str
    revision: int
    capabilities: SyncCapabilities
    pet: PetRead
    entry_types: list[CatalogItem]
    recent_entries: list[EntryRead]
    server_time: datetime


class DailyCount(BaseModel):
    date: date
    count: int


class SummaryResponse(BaseModel):
    from_date: date
    to_date: date
    total_entries: int
    counts_by_type: dict[str, int]
    symptom_counts: dict[str, int]
    average_scores: dict[str, float]
    weight_series: list[dict[str, str | float]]
    daily_counts: list[DailyCount]


class HealthPeriodMetrics(BaseModel):
    from_date: date
    to_date: date
    period_days: int = Field(ge=1)
    symptom_free_days: int = Field(ge=0)
    symptom_free_day_share: float = Field(ge=0, le=1)
    symptom_days: int = Field(ge=0)
    total_symptom_episodes: int = Field(ge=0)
    symptom_episodes_per_7_days: float = Field(ge=0)
    symptom_counts: dict[str, int]
    average_scores: dict[str, float]


class MetricDelta(BaseModel):
    current: float
    previous: float
    absolute: float
    relative: float | None


class PeriodComparison(BaseModel):
    current: HealthPeriodMetrics
    previous: HealthPeriodMetrics
    symptom_free_day_share: MetricDelta
    symptom_episodes_per_7_days: MetricDelta
    average_scores: dict[str, MetricDelta]


class FoodSymptomAssociation(BaseModel):
    food: str
    feeding_count: int = Field(ge=1)
    feedings_followed_by_symptom: int = Field(ge=0)
    association_rate: float = Field(ge=0, le=1)
    symptom_counts: dict[str, int]
    median_latency_hours: float | None = Field(default=None, ge=0)


class RecordedDays(BaseModel):
    current: int = Field(ge=0)
    previous: int = Field(ge=0)


class HealthReportResponse(BaseModel):
    recorded_days: RecordedDays
    comparison: PeriodComparison
    food_associations: list[FoodSymptomAssociation]
