"""SQLite synchronization primitives shared by the diary endpoints."""

import hashlib
import json
from datetime import UTC

from fastapi import HTTPException
from sqlalchemy.orm import Session

from neroops.models import Creation, Entry, Exercise, Pet
from neroops.schemas import EntryCreate


def begin(session: Session, *, write: bool = False) -> None:
    # sqlite3's legacy transaction mode otherwise gives each SELECT a separate
    # snapshot. Acquire the write lock before inspecting versions or replay IDs.
    session.connection().exec_driver_sql("BEGIN IMMEDIATE" if write else "BEGIN")


def etag(resource: Pet | Entry | Exercise) -> str:
    return f'"{resource.version}"'


def check_version(
    resource: Pet | Entry | Exercise, condition: str | None, *, required: bool
) -> None:
    if condition is None:
        if required:
            raise HTTPException(428, "If-Match required")
        return
    if condition.strip() != etag(resource):
        raise HTTPException(412, "Resource changed since last read")


def _digest(values: dict) -> str:
    serialized = json.dumps(values, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(serialized.encode()).hexdigest()


def entry_fingerprint(value: EntryCreate | Entry) -> str:
    instant = value.occurred_at
    if instant.tzinfo is None:
        instant = instant.replace(tzinfo=UTC)
    return _digest(
        {
            "pet_id": str(value.pet_id),
            "type": value.type.value,
            "occurred_at": instant.astimezone(UTC).isoformat(),
            "note": value.note,
            "payload": value.payload,
        }
    )


def file_fingerprint(entry_id: str, digest: str, filename: str, mime: str) -> str:
    return _digest({"entry": entry_id, "sha256": digest, "name": filename, "mime": mime})


def remember(session: Session, pet_id: str, kind: str, object_id: str, fingerprint: str) -> None:
    session.add(Creation(pet_id=pet_id, kind=kind, object_id=object_id, fingerprint=fingerprint))


def mark_deleted(session: Session, pet_id: str, kind: str, object_id: str) -> None:
    key = (pet_id, kind, object_id)
    row = session.get(Creation, key)
    if row is None:
        row = Creation(pet_id=pet_id, kind=kind, object_id=object_id)
        session.add(row)
    row.deleted = True
    row.fingerprint = None


def check_replay(
    session: Session,
    pet_id: str,
    kind: str,
    object_id: str,
    fingerprint: str,
    existing_fingerprint: str | None,
) -> bool:
    """Accept an identical replay even when the resource has since been edited."""
    journal = session.get(Creation, (pet_id, kind, object_id))
    if journal and (journal.deleted or existing_fingerprint is None):
        raise HTTPException(410, "Object has been deleted")
    if existing_fingerprint is None:
        return False
    expected = journal.fingerprint if journal else existing_fingerprint
    if fingerprint != expected:
        raise HTTPException(409, "This ID was used for a different request")
    return True
