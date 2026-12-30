"""Run the same Alembic history for the owner and each independent account."""

import fcntl
from pathlib import Path

from alembic import command
from alembic.config import Config
from sqlalchemy import select

from neroops.config import Settings
from neroops.database import diary_session
from neroops.models import Pet

PROJECT_ROOT = Path(__file__).resolve().parents[2]


def prepare_diary(settings: Settings) -> None:
    settings.prepare_directories()
    with (settings.data_dir / ".migrate.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        config = Config(str(PROJECT_ROOT / "alembic.ini"))
        config.attributes.update(configure_logger=False, diary_settings=settings)
        config.set_main_option("script_location", str(PROJECT_ROOT / "migrations"))
        command.upgrade(config, "head")
        with diary_session(settings) as session:
            if session.scalar(select(Pet).limit(1)) is None:
                pet = (
                    Pet(name="Питомец", species="dog")
                    if settings.account_origin
                    else Pet(name="Неро", species="dog", breed="Лабрадор")
                )
                session.add(pet)
                session.commit()
