import csv
import io
import json
import tempfile
import zipfile
from collections.abc import Iterator
from datetime import UTC, date, datetime, time, timedelta
from typing import Annotated, BinaryIO
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

from fastapi import (
    APIRouter,
    Depends,
    File,
    Header,
    HTTPException,
    Query,
    Response,
    UploadFile,
    status,
)
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import ValidationError
from sqlalchemy import func, select
from sqlalchemy.orm import Session, selectinload

from neroops.config import Settings, get_settings
from neroops.database import get_session
from neroops.exercises import ExerciseRead, ordered_exercises
from neroops.exercises import router as exercise_router
from neroops.models import Attachment, Creation, Entry, EntryType, Pet
from neroops.schemas import (
    AttachmentRead,
    BootstrapResponse,
    CatalogItem,
    EntryCreate,
    EntryPage,
    EntryRead,
    EntryUpdate,
    HealthReportResponse,
    PetRead,
    PetUpdate,
    RecordedDays,
    SummaryResponse,
    SyncCapabilities,
    validate_payload,
    validate_walk_interval,
)
from neroops.services import sync
from neroops.services.health_analytics import (
    build_health_period_metrics,
    compare_health_periods,
    find_food_symptom_associations,
)
from neroops.services.reports import build_summary
from neroops.services.storage import InvalidUpload, save_upload_sync

router = APIRouter(prefix="/api/v1")
router.include_router(exercise_router)
SessionDep = Annotated[Session, Depends(get_session)]
SettingsDep = Annotated[Settings, Depends(get_settings)]
IfMatch = Annotated[str | None, Header(alias="If-Match")]

ENTRY_LABELS = {
    EntryType.feeding: "Кормление",
    EntryType.walk: "Прогулка",
    EntryType.symptom: "Симптом",
    EntryType.wellbeing: "Самочувствие",
    EntryType.training: "Тренировка",
    EntryType.medication: "Лекарство",
    EntryType.weight: "Вес",
    EntryType.vet_visit: "Ветеринар",
    EntryType.note: "Заметка",
}


def get_default_pet(session: Session) -> Pet:
    pet = session.scalar(select(Pet).order_by(Pet.created_at).limit(1))
    if pet is None:
        pet = Pet(name="Неро", species="dog", breed="Лабрадор")
        session.add(pet)
        session.commit()
        session.refresh(pet)
    return pet


def get_entry_or_404(session: Session, entry_id: str) -> Entry:
    entry = session.scalar(
        select(Entry).options(selectinload(Entry.attachments)).where(Entry.id == entry_id)
    )
    if entry is None:
        raise HTTPException(status_code=404, detail="Entry not found")
    return entry


@router.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok", "time": datetime.now(UTC).isoformat()}


@router.get("/bootstrap", response_model=BootstrapResponse)
def bootstrap(session: SessionDep, settings: SettingsDep) -> BootstrapResponse:
    sync.begin(session)
    pet = get_default_pet(session)
    recent = list(
        session.scalars(
            select(Entry)
            .options(selectinload(Entry.attachments))
            .where(Entry.pet_id == pet.id)
            .order_by(Entry.occurred_at.desc(), Entry.id)
            .limit(100)
        )
    )
    return BootstrapResponse(
        timezone=settings.timezone,
        revision=pet.revision,
        capabilities=SyncCapabilities(
            safe_retries=True, require_if_match=settings.require_if_match
        ),
        pet=PetRead.model_validate(pet),
        entry_types=[
            CatalogItem(value=entry_type.value, label=ENTRY_LABELS[entry_type])
            for entry_type in EntryType
        ],
        recent_entries=[EntryRead.model_validate(entry) for entry in recent],
        server_time=datetime.now(UTC),
    )


@router.patch("/pet", response_model=PetRead)
def update_pet(
    payload: PetUpdate,
    session: SessionDep,
    settings: SettingsDep,
    response: Response,
    if_match: IfMatch = None,
) -> Pet:
    sync.begin(session, write=True)
    pet = get_default_pet(session)
    sync.check_version(pet, if_match, required=settings.require_if_match)
    for field, value in payload.model_dump(exclude_unset=True).items():
        setattr(pet, field, value)
    if session.is_modified(pet):
        pet.version += 1
        pet.revision += 1
    session.commit()
    response.headers["ETag"] = sync.etag(pet)
    return pet


@router.post("/entries", response_model=EntryRead)
def create_entry(payload: EntryCreate, session: SessionDep, response: Response) -> Entry:
    sync.begin(session, write=True)
    pet = session.get(Pet, str(payload.pet_id))
    if pet is None:
        raise HTTPException(status_code=404, detail="Pet not found")

    entry_id = str(payload.id)
    existing = session.get(Entry, entry_id)
    fingerprint = sync.entry_fingerprint(payload)
    if sync.check_replay(
        session,
        pet.id,
        "entry",
        entry_id,
        fingerprint,
        sync.entry_fingerprint(existing) if existing else None,
    ):
        entry = get_entry_or_404(session, entry_id)
    else:
        entry = Entry(
            id=entry_id,
            pet_id=pet.id,
            type=payload.type,
            occurred_at=payload.occurred_at,
            note=payload.note,
            payload=payload.payload,
            attachments=[],
        )
        session.add(entry)
        sync.remember(session, pet.id, "entry", entry_id, fingerprint)
        pet.revision += 1
    session.commit()
    response.headers["ETag"] = sync.etag(entry)
    return entry


@router.get("/entries", response_model=EntryPage)
def list_entries(
    session: SessionDep,
    settings: SettingsDep,
    entry_type: Annotated[EntryType | None, Query(alias="type")] = None,
    from_date: date | None = None,
    to_date: date | None = None,
    limit: Annotated[int, Query(ge=1, le=200)] = 50,
    offset: Annotated[int, Query(ge=0)] = 0,
) -> EntryPage:
    sync.begin(session)
    pet = get_default_pet(session)
    filters = [Entry.pet_id == pet.id]
    if entry_type:
        filters.append(Entry.type == entry_type)
    if from_date:
        filters.append(Entry.occurred_at >= local_midnight_utc(from_date, settings.timezone))
    if to_date:
        filters.append(
            Entry.occurred_at < local_midnight_utc(to_date, settings.timezone, next_day=True)
        )

    total = session.scalar(select(func.count(Entry.id)).where(*filters)) or 0
    entries = list(
        session.scalars(
            select(Entry)
            .options(selectinload(Entry.attachments))
            .where(*filters)
            .order_by(Entry.occurred_at.desc(), Entry.id)
            .limit(limit)
            .offset(offset)
        )
    )
    return EntryPage(
        revision=pet.revision,
        items=[EntryRead.model_validate(entry) for entry in entries],
        total=total,
        limit=limit,
        offset=offset,
    )


@router.get("/entries/ids")
def list_entry_ids(session: SessionDep, response: Response) -> list[str]:
    """Return a single-query snapshot for reconciling a paginated history."""
    sync.begin(session)
    pet = get_default_pet(session)
    response.headers["X-Diary-Revision"] = str(pet.revision)
    return list(session.scalars(select(Entry.id).where(Entry.pet_id == pet.id)))


@router.get("/entries/{entry_id}", response_model=EntryRead)
def read_entry(entry_id: str, session: SessionDep, response: Response) -> Entry:
    sync.begin(session)
    entry = get_entry_or_404(session, entry_id)
    response.headers["ETag"] = sync.etag(entry)
    return entry


@router.patch("/entries/{entry_id}", response_model=EntryRead)
def update_entry(
    entry_id: str,
    payload: EntryUpdate,
    session: SessionDep,
    settings: SettingsDep,
    response: Response,
    if_match: IfMatch = None,
) -> Entry:
    sync.begin(session, write=True)
    entry = get_entry_or_404(session, entry_id)
    sync.check_version(entry, if_match, required=settings.require_if_match)
    if session.get(Creation, (entry.pet_id, "entry", entry.id)) is None:
        sync.remember(session, entry.pet_id, "entry", entry.id, sync.entry_fingerprint(entry))
    changes = payload.model_dump(exclude_unset=True)
    if "occurred_at" in changes and changes["occurred_at"] is None:
        raise HTTPException(status_code=422, detail="occurred_at cannot be null")
    if "payload" in changes:
        # Legacy editors rebuild walk payloads using only the fields they know.
        if (
            entry.type == EntryType.walk
            and entry.payload.get("ended_at")
            and changes["payload"] is not None
        ):
            changes["payload"].setdefault("ended_at", entry.payload["ended_at"])
        try:
            changes["payload"] = validate_payload(entry.type, changes["payload"])
        except ValidationError as error:
            raise HTTPException(status_code=422, detail=error.errors()[0]["msg"]) from error
    try:
        validate_walk_interval(
            entry.type,
            changes.get("occurred_at", entry.occurred_at),
            changes.get("payload", entry.payload),
        )
    except ValueError as error:
        raise HTTPException(status_code=422, detail=str(error)) from error
    for field, value in changes.items():
        setattr(entry, field, value)
    entry.version += 1
    entry.pet.revision += 1
    session.commit()
    response.headers["ETag"] = sync.etag(entry)
    return entry


@router.delete("/entries/{entry_id}", status_code=status.HTTP_204_NO_CONTENT)
def delete_entry(
    entry_id: str,
    session: SessionDep,
    settings: SettingsDep,
    if_match: IfMatch = None,
) -> None:
    sync.begin(session, write=True)
    entry = get_entry_or_404(session, entry_id)
    sync.check_version(entry, if_match, required=settings.require_if_match)
    entry.pet.revision += 1
    sync.mark_deleted(session, entry.pet_id, "entry", entry.id)
    for attachment in entry.attachments:
        sync.mark_deleted(session, entry.pet_id, "attachment", attachment.id)
    stored_names = [attachment.stored_name for attachment in entry.attachments]
    session.delete(entry)
    session.commit()
    for stored_name in stored_names:
        (settings.attachment_dir / stored_name).unlink(missing_ok=True)


@router.post("/entries/{entry_id}/attachments", response_model=AttachmentRead)
def create_attachment(
    entry_id: str,
    session: SessionDep,
    settings: SettingsDep,
    response: Response,
    file: Annotated[UploadFile, File()],
    attachment_id: Annotated[UUID | None, Header(alias="X-Attachment-ID")] = None,
    if_match: IfMatch = None,
) -> Attachment:
    # FastAPI runs a synchronous route in a worker. Neither writing the
    # upload nor waiting for SQLite's single writer should stall the API.
    try:
        filename, stored_name, size, sha256 = save_upload_sync(file, settings.attachment_dir)
    except InvalidUpload as error:
        raise HTTPException(status_code=400, detail=str(error)) from error

    # Stream first, then serialize only the metadata update. A retry must
    # verify the received bytes even if its UUID is already in the database.
    stored = False
    try:
        sync.begin(session, write=True)
        pet = get_default_pet(session)
        fid = str(attachment_id or uuid4())
        existing = session.get(Attachment, fid)
        mime = file.content_type or "application/octet-stream"
        fingerprint = sync.file_fingerprint(entry_id, sha256, filename, mime)
        repeated = sync.check_replay(
            session,
            pet.id,
            "attachment",
            fid,
            fingerprint,
            sync.file_fingerprint(
                existing.entry_id, existing.sha256, existing.filename, existing.mime_type
            )
            if existing
            else None,
        )
        entry = get_entry_or_404(session, entry_id)
        if repeated and existing is not None:
            response.headers["ETag"] = sync.etag(entry)
            session.commit()
            return existing

        sync.check_version(entry, if_match, required=settings.require_if_match)
        if len(entry.attachments) >= 5:
            raise HTTPException(status_code=400, detail="An entry can have at most 5 attachments")
        attachment = Attachment(
            id=fid,
            entry_id=entry.id,
            filename=filename,
            stored_name=stored_name,
            mime_type=mime,
            size_bytes=size,
            sha256=sha256,
        )
        session.add(attachment)
        sync.remember(session, pet.id, "attachment", fid, fingerprint)
        entry.version += 1
        pet.revision += 1
        session.commit()
        stored = True
        response.headers["ETag"] = sync.etag(entry)
        return attachment
    finally:
        if not stored:
            # Release the writer before the framework handles a rejected
            # replay and before touching the discarded file on disk.
            session.rollback()
            (settings.attachment_dir / stored_name).unlink(missing_ok=True)


@router.get("/attachments/{attachment_id}")
def read_attachment(attachment_id: str, session: SessionDep, settings: SettingsDep) -> FileResponse:
    attachment = session.get(Attachment, attachment_id)
    if attachment is None:
        raise HTTPException(status_code=404, detail="Attachment not found")
    path = settings.attachment_dir / attachment.stored_name
    if not path.exists():
        raise HTTPException(status_code=404, detail="Attachment file not found")
    return FileResponse(path, media_type=attachment.mime_type, filename=attachment.filename)


@router.delete("/attachments/{attachment_id}", status_code=status.HTTP_204_NO_CONTENT)
def delete_attachment(
    attachment_id: str,
    session: SessionDep,
    settings: SettingsDep,
    response: Response,
    if_match: IfMatch = None,
) -> None:
    sync.begin(session, write=True)
    attachment = session.get(Attachment, attachment_id)
    if attachment is None:
        raise HTTPException(status_code=404, detail="Attachment not found")
    entry = attachment.entry
    sync.check_version(entry, if_match, required=settings.require_if_match)
    sync.mark_deleted(session, entry.pet_id, "attachment", attachment.id)
    entry.version += 1
    entry.pet.revision += 1
    response.headers["ETag"] = sync.etag(entry)
    stored_name = attachment.stored_name
    session.delete(attachment)
    session.commit()
    (settings.attachment_dir / stored_name).unlink(missing_ok=True)


def local_midnight_utc(day: date, timezone_name: str, *, next_day: bool = False) -> datetime:
    try:
        if next_day:
            day += timedelta(days=1)
        local_time = datetime.combine(day, time.min, tzinfo=ZoneInfo(timezone_name))
        return local_time.astimezone(UTC)
    except OverflowError as error:
        raise HTTPException(status_code=400, detail="Date outside supported range") from error


def date_range_query(
    session: Session,
    settings: Settings,
    from_date: date,
    to_date: date,
) -> list[Entry]:
    pet = get_default_pet(session)
    return list(
        session.scalars(
            select(Entry)
            .where(
                Entry.pet_id == pet.id,
                Entry.occurred_at >= local_midnight_utc(from_date, settings.timezone),
                Entry.occurred_at < local_midnight_utc(to_date, settings.timezone, next_day=True),
            )
            .order_by(Entry.occurred_at)
        )
    )


@router.get("/dashboard/today", response_model=SummaryResponse)
def today_dashboard(session: SessionDep, settings: SettingsDep) -> SummaryResponse:
    today = datetime.now(ZoneInfo(settings.timezone)).date()
    return build_summary(
        date_range_query(session, settings, today, today),
        today,
        today,
        settings.timezone,
    )


def validate_report_range(from_date: date, to_date: date) -> None:
    if to_date < from_date:
        raise HTTPException(status_code=400, detail="'to' must not be earlier than 'from'")
    if (to_date - from_date).days > 3660:
        raise HTTPException(status_code=400, detail="Date range is too large")


@router.get("/reports/summary", response_model=SummaryResponse)
def report_summary(
    session: SessionDep,
    settings: SettingsDep,
    from_date: Annotated[date, Query(alias="from")],
    to_date: Annotated[date, Query(alias="to")],
) -> SummaryResponse:
    validate_report_range(from_date, to_date)
    return build_summary(
        date_range_query(session, settings, from_date, to_date),
        from_date,
        to_date,
        settings.timezone,
    )


@router.get("/reports/health", response_model=HealthReportResponse)
def report_health(
    session: SessionDep,
    settings: SettingsDep,
    from_date: Annotated[date, Query(alias="from")],
    to_date: Annotated[date, Query(alias="to")],
) -> HealthReportResponse:
    validate_report_range(from_date, to_date)
    period_days = (to_date - from_date).days + 1
    if from_date.toordinal() <= period_days + 1 or to_date == date.max:
        raise HTTPException(status_code=400, detail="Date range cannot be compared")

    previous_from = from_date - timedelta(days=period_days)
    previous_to = from_date - timedelta(days=1)
    start = local_midnight_utc(from_date, settings.timezone)
    entries = date_range_query(session, settings, previous_from, to_date)
    current_entries = [entry for entry in entries if entry.occurred_at >= start]
    previous_entries = [entry for entry in entries if entry.occurred_at < start]
    current = build_health_period_metrics(current_entries, from_date, to_date, settings.timezone)
    previous = build_health_period_metrics(
        previous_entries, previous_from, previous_to, settings.timezone
    )
    zone = ZoneInfo(settings.timezone)

    def recorded_days(rows: list[Entry]) -> int:
        return len({row.occurred_at.astimezone(zone).date() for row in rows})

    return HealthReportResponse(
        recorded_days=RecordedDays(
            current=recorded_days(current_entries), previous=recorded_days(previous_entries)
        ),
        comparison=compare_health_periods(current, previous),
        food_associations=find_food_symptom_associations(current_entries),
    )


@router.get("/export")
def export_data(
    session: SessionDep, settings: SettingsDep, include_exercises: bool = False
) -> StreamingResponse:
    sync.begin(session)
    pet = get_default_pet(session)
    entries = list(
        session.scalars(
            select(Entry)
            .options(selectinload(Entry.attachments))
            .where(Entry.pet_id == pet.id)
            .order_by(Entry.occurred_at)
        )
    )

    # Keep the archive on disk even for a large photo library.
    output = tempfile.TemporaryFile()
    try:
        catalogue = (
            [ExerciseRead.model_validate(row) for row in ordered_exercises(session, pet.id)]
            if include_exercises
            else None
        )
        _write_export(output, pet, entries, settings, catalogue)
        output.seek(0)
    except BaseException:
        output.close()
        raise

    filename = f"neroops-export-{date.today().isoformat()}.zip"
    return StreamingResponse(
        _export_chunks(output),
        media_type="application/zip",
        headers={"Content-Disposition": f'attachment; filename="{filename}"'},
    )


def _export_chunks(output: BinaryIO) -> Iterator[bytes]:
    with output:
        while chunk := output.read(256 * 1024):
            yield chunk


def _write_export(
    output: BinaryIO,
    pet: Pet,
    entries: list[Entry],
    settings: Settings,
    catalogue: list[ExerciseRead] | None = None,
) -> None:
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(
            "pet.json",
            json.dumps(
                PetRead.model_validate(pet).model_dump(mode="json"),
                ensure_ascii=False,
                indent=2,
            ),
        )
        archive.writestr(
            "entries.json",
            json.dumps(
                [EntryRead.model_validate(entry).model_dump(mode="json") for entry in entries],
                ensure_ascii=False,
                indent=2,
            ),
        )

        if catalogue is not None:
            archive.writestr(
                "exercises.json",
                json.dumps(
                    [item.model_dump(mode="json") for item in catalogue],
                    ensure_ascii=False,
                    indent=2,
                ),
            )

        csv_buffer = io.StringIO()
        writer = csv.DictWriter(
            csv_buffer,
            fieldnames=["id", "type", "occurred_at", "note", "payload"],
        )
        writer.writeheader()
        for entry in entries:
            writer.writerow(
                {
                    "id": entry.id,
                    "type": entry.type.value,
                    "occurred_at": entry.occurred_at.isoformat(),
                    "note": entry.note or "",
                    "payload": json.dumps(entry.payload, ensure_ascii=False),
                }
            )
        archive.writestr("entries.csv", csv_buffer.getvalue())

        for entry in entries:
            filenames: set[str] = set()
            for attachment in entry.attachments:
                path = settings.attachment_dir / attachment.stored_name
                if path.exists():
                    name = f"attachments/{entry.id}/{attachment.filename}"
                    filename_key = attachment.filename.casefold()
                    if filename_key in filenames:
                        name = f"attachments/{entry.id}/{path.stem}/{attachment.filename}"
                    filenames.add(filename_key)
                    archive.write(path, name)
