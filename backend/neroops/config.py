from contextvars import ContextVar
from functools import lru_cache
from pathlib import Path
from urllib.parse import urlsplit

from pydantic import SecretStr, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_prefix="NEROOPS_",
        extra="ignore",
    )

    app_name: str = "NeroOps"
    data_dir: Path = Path("./data")
    timezone: str = "Europe/Moscow"
    require_if_match: bool = False
    cors_origins: str = "http://localhost:5173"

    account_origin: str | None = None
    smtp_host: str = "127.0.0.1"
    smtp_port: int = 1025
    smtp_sender: str = "neroops@localhost"
    smtp_starttls: bool = False
    smtp_login: str = ""
    smtp_password: SecretStr = SecretStr("")

    @model_validator(mode="after")
    def validate_accounts(self):
        if self.account_origin is not None:
            parsed = urlsplit(self.account_origin)
            if (
                not parsed.hostname
                or parsed.username is not None
                or parsed.scheme != "https"
                or self.account_origin != "https://" + parsed.netloc
            ):
                raise ValueError("Set the exact HTTPS origin for account mode")
            if self.smtp_host not in {"127.0.0.1", "::1"} and not self.smtp_starttls:
                raise ValueError("Non-loopback SMTP requires STARTTLS")
            if bool(self.smtp_login) != bool(self.smtp_password):
                raise ValueError("Provide both SMTP login and password")
        return self

    @property
    def database_url(self) -> str:
        database_path = (self.data_dir / "neroops.sqlite3").resolve()
        return f"sqlite:///{database_path}"

    @property
    def attachment_dir(self) -> Path:
        return self.data_dir / "attachments"

    @property
    def allowed_origins(self) -> list[str]:
        return [origin.strip() for origin in self.cors_origins.split(",") if origin.strip()]

    def prepare_directories(self) -> None:
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.attachment_dir.mkdir(parents=True, exist_ok=True)


@lru_cache
def owner_settings() -> Settings:
    settings = Settings()
    settings.prepare_directories()
    return settings


active_diary: ContextVar[Settings | None] = ContextVar("active_diary", default=None)


def get_settings() -> Settings:
    return active_diary.get() or owner_settings()
