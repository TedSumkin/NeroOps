from collections.abc import Generator
from contextlib import contextmanager

from sqlalchemy import create_engine, event
from sqlalchemy.orm import DeclarativeBase, Session, sessionmaker
from sqlalchemy.pool import NullPool

from neroops.config import Settings, get_settings


class Base(DeclarativeBase):
    pass


settings = get_settings()
engine = create_engine(
    settings.database_url,
    connect_args={"check_same_thread": False},
)


@event.listens_for(engine, "connect")
def enable_sqlite_foreign_keys(dbapi_connection, _connection_record) -> None:
    cursor = dbapi_connection.cursor()
    cursor.execute("PRAGMA foreign_keys=ON")
    cursor.execute("PRAGMA journal_mode=WAL")
    cursor.close()


SessionLocal = sessionmaker(bind=engine, autoflush=False, expire_on_commit=False)


@contextmanager
def diary_session(config: Settings) -> Generator[Session, None, None]:
    if not config.account_origin:
        with SessionLocal() as session:
            yield session
        return
    if config.data_dir == settings.data_dir:
        raise RuntimeError("No account diary selected")
    local = create_engine(
        config.database_url, poolclass=NullPool, connect_args={"check_same_thread": False}
    )
    event.listen(local, "connect", enable_sqlite_foreign_keys)
    with Session(local, autoflush=False, expire_on_commit=False) as session:
        yield session


def get_session() -> Generator[Session, None, None]:
    with diary_session(get_settings()) as session:
        yield session
