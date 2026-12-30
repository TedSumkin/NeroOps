"""Pet-specific exercise catalogue. Only store links, never request video content."""

import re
import unicodedata
from ipaddress import IPv4Address
from typing import Annotated
from urllib.parse import urlsplit
from uuid import UUID

from fastapi import APIRouter, Depends, Header, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, field_validator
from sqlalchemy import select
from sqlalchemy.orm import Session

from neroops.database import get_session
from neroops.models import Exercise, Pet
from neroops.services import sync

router = APIRouter(prefix="/exercises")
SessionDep = Annotated[Session, Depends(get_session)]
IfMatch = Annotated[str | None, Header(alias="If-Match")]


def supported_host(host: str) -> bool:
    # A browser treats digit-only hosts such as 127.1 as IPv4 shorthand.
    # Require the same unambiguous spelling as the Android URI parser.
    labels = host.split(".")
    if labels[-1].isdigit():
        try:
            return str(IPv4Address(host)) == host
        except ValueError:
            return False
    # URI on Android requires a letter at the start of a DNS suffix. Restrict
    # the catalogue to plain ASCII DNS labels to avoid platform IDNA rewrites.
    return bool(re.match(r"[a-z]", labels[-1])) and all(
        1 <= len(label) <= 63
        and not label.startswith(("-", "xn--"))
        and not label.endswith("-")
        for label in labels
    )


class ExerciseDraft(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)

    pet_id: UUID
    name: str = Field(min_length=1, max_length=120)
    videos: list[Annotated[str, Field(min_length=1, max_length=2048)]] = Field(
        default_factory=list, max_length=10
    )

    @field_validator("name")
    @classmethod
    def single_line(cls, value: str) -> str:
        if not value.isprintable():
            raise ValueError("Use a single line for the exercise name")
        return value

    @field_validator("videos")
    @classmethod
    def video_links(cls, values: list[str]) -> list[str]:
        if len(set(values)) != len(values):
            raise ValueError("Video links must be unique")
        for value in values:
            parsed = urlsplit(value)
            if (
                parsed.scheme != "https"
                or not parsed.hostname
                or parsed.username is not None
                or parsed.port == 0
                or parsed.netloc.endswith(":")
                or not re.fullmatch(r"[A-Za-z0-9.-]+(?::[0-9]{1,5})?", parsed.netloc)
                or not supported_host(parsed.hostname)
                or "[" in parsed.path
                or "]" in parsed.path
                or "#" in parsed.fragment
                or not value.isprintable()
                or re.search(r'[\s\\<>"{}|^\x60]|%(?![0-9a-fA-F]{2})', value)
            ):
                raise ValueError("Expected an HTTPS video URL")
        return values

    @property
    def key(self) -> str:
        return unicodedata.normalize("NFC", self.name).casefold()


class ExerciseRead(ExerciseDraft):
    model_config = ConfigDict(from_attributes=True)

    id: UUID
    version: int


def current_pet(session: Session) -> str:
    pet_id = session.scalar(select(Pet.id).order_by(Pet.created_at).limit(1))
    if pet_id is None:
        raise HTTPException(404, "Pet not found")
    return pet_id


def ordered_exercises(session: Session, pet_id: str) -> list[Exercise]:
    return list(
        session.scalars(
            select(Exercise).where(Exercise.pet_id == pet_id).order_by(Exercise.name_key)
        )
    )


def existing(session: Session, pet: str, exercise_id: UUID, condition: str | None) -> Exercise:
    row = session.get(Exercise, str(exercise_id))
    if not row or row.pet_id != pet:
        raise HTTPException(404, "Exercise not found")
    sync.check_version(row, condition, required=True)
    return row


def save(session: Session, draft: ExerciseDraft, row: Exercise, response: Response) -> Exercise:
    if row.pet_id != str(draft.pet_id):
        raise HTTPException(404, "Pet not found")
    conflict = session.scalar(
        select(Exercise.id).where(
            Exercise.pet_id == row.pet_id, Exercise.name_key == draft.key, Exercise.id != row.id
        )
    )
    if conflict:
        raise HTTPException(409, "Упражнение с таким названием уже есть.")
    row.name = draft.name
    row.name_key = draft.key
    row.videos = draft.videos
    session.add(row)
    session.commit()
    response.headers["ETag"] = sync.etag(row)
    return row


@router.get("", response_model=list[ExerciseRead])
def exercises(session: SessionDep) -> list[Exercise]:
    sync.begin(session)
    return ordered_exercises(session, current_pet(session))


@router.post("", response_model=ExerciseRead, status_code=201)
def add_exercise(body: ExerciseDraft, session: SessionDep, response: Response) -> Exercise:
    sync.begin(session, write=True)
    return save(session, body, Exercise(pet_id=current_pet(session)), response)


@router.put("/{exercise_id}", response_model=ExerciseRead)
def replace_exercise(
    exercise_id: UUID,
    body: ExerciseDraft,
    session: SessionDep,
    response: Response,
    if_match: IfMatch = None,
) -> Exercise:
    sync.begin(session, write=True)
    row = existing(session, current_pet(session), exercise_id, if_match)
    if (row.name, row.videos) != (body.name, body.videos):
        row.version += 1
    return save(session, body, row, response)


@router.delete("/{exercise_id}", status_code=204)
def delete_exercise(exercise_id: UUID, session: SessionDep, if_match: IfMatch = None) -> None:
    sync.begin(session, write=True)
    session.delete(existing(session, current_pet(session), exercise_id, if_match))
    session.commit()
