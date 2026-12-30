"""Email proof and revocable credentials, separate from all diary databases."""

import hashlib
import logging
import secrets
import smtplib
import sqlite3
import ssl
import threading
import time
from contextlib import closing, contextmanager
from dataclasses import dataclass
from email.message import EmailMessage
from uuid import UUID, uuid4

from argon2 import PasswordHasher
from argon2.exceptions import VerifyMismatchError
from fastapi import HTTPException

from neroops.config import Settings

logger = logging.getLogger(__name__)
PASSWORD = PasswordHasher(memory_cost=19456, time_cost=2, parallelism=1)
SESSION_SECONDS = 30 * 86400
CODE_SECONDS = 15 * 60


def digest(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


@dataclass(frozen=True)
class Identity:
    id: str
    email: str
    expires: int
    session: str


class Accounts:
    """Use short serialized SQLite writes. Only digest forms of codes and tokens persist."""

    def __init__(self, settings: Settings):
        self.settings = settings
        self.path = settings.data_dir / "accounts.sqlite3"
        self.dummy = PASSWORD.hash(secrets.token_urlsafe())
        self.ready: set[str] = set()
        self.lock = threading.Lock()
        with self.transaction() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS users (
                    id TEXT PRIMARY KEY, email TEXT UNIQUE NOT NULL, password TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS sessions (
                    digest TEXT PRIMARY KEY, uid TEXT NOT NULL REFERENCES users(id),
                    expires INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS session_owner ON sessions(uid);
                CREATE INDEX IF NOT EXISTS session_expiry ON sessions(expires);
                CREATE TABLE IF NOT EXISTS codes (
                    email TEXT PRIMARY KEY, purpose TEXT NOT NULL, digest TEXT NOT NULL,
                    expires INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS code_expiry ON codes(expires);
                CREATE TABLE IF NOT EXISTS attempts (
                    bucket TEXT PRIMARY KEY, count INTEGER NOT NULL, expires INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS attempt_expiry ON attempts(expires);
            """)
        self.path.chmod(0o600)

    @contextmanager
    def transaction(self):
        with closing(sqlite3.connect(self.path, timeout=15)) as db, db:
            db.row_factory = sqlite3.Row
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("BEGIN IMMEDIATE")
            yield db

    def limit(self, ip: str, email: str, group: str):
        # Persist failed as well as successful attempts, including unknown addresses.
        now = int(time.time())
        with self.transaction() as db:
            for table in ("attempts", "sessions", "codes"):
                db.execute(f"DELETE FROM {table} WHERE expires <= ?", (now,))
            for scope, maximum in (
                ("ip/" + ip, 60),
                ("email/" + email, 6 if group == "mail" else 10),
            ):
                key = digest(f"{group}/{scope}")
                count = db.execute(
                    "INSERT INTO attempts VALUES (?,1,?) ON CONFLICT(bucket) "
                    "DO UPDATE SET count=count+1 RETURNING count",
                    (key, now + 900),
                ).fetchone()[0]
                if count > maximum:
                    break
            else:
                return
        raise HTTPException(429, "Try again later", headers={"Retry-After": "900"})

    def issue(self, email: str, purpose: str):
        """Called in the background so the response reveals neither SMTP nor account state."""
        code = secrets.token_urlsafe(24)
        with self.transaction() as db:
            exists = db.execute("SELECT 1 FROM users WHERE email=?", (email,)).fetchone()
            if bool(exists) != (purpose == "reset"):
                return
            db.execute(
                "INSERT OR REPLACE INTO codes VALUES (?,?,?,?)",
                (email, purpose, digest(code), int(time.time()) + CODE_SECONDS),
            )
        send_code(self.settings, email, purpose, code)

    def redeem(self, email: str, purpose: str, code: str, password: str):
        with self.transaction() as db:
            used = db.execute(
                "DELETE FROM codes WHERE email=? AND purpose=? AND digest=? AND expires>?",
                (email, purpose, digest(code), int(time.time())),
            )
            if used.rowcount != 1:
                raise HTTPException(400, "Invalid or expired code")
            encoded = PASSWORD.hash(password)
            if purpose == "verify":
                db.execute("INSERT INTO users VALUES (?,?,?)", (str(uuid4()), email, encoded))
            else:
                db.execute("UPDATE users SET password=? WHERE email=?", (encoded, email))
                db.execute(
                    "DELETE FROM sessions WHERE uid IN (SELECT id FROM users WHERE email=?)",
                    (email,),
                )

    def login(self, email: str, password: str) -> tuple[Identity, str]:
        with self.transaction() as db:
            row = db.execute("SELECT * FROM users WHERE email=?", (email,)).fetchone()
            try:
                PASSWORD.verify(row["password"] if row else self.dummy, password)
            except VerifyMismatchError:
                raise HTTPException(401, "Invalid credentials") from None
            if not row:
                raise HTTPException(401, "Invalid credentials")
            token = secrets.token_urlsafe(32)
            who = Identity(row["id"], email, int(time.time()) + SESSION_SECONDS, digest(token))
            db.execute("INSERT INTO sessions VALUES (?,?,?)", (who.session, who.id, who.expires))
            return who, token

    def identify(self, token: str) -> Identity | None:
        if not token:
            return None
        with closing(sqlite3.connect(self.path, timeout=15)) as db:
            row = db.execute(
                "SELECT id,email,expires,digest FROM sessions JOIN users ON uid=id "
                "WHERE digest=? AND expires>?",
                (digest(token), int(time.time())),
            ).fetchone()
        return Identity(*row) if row else None

    def revoke(self, who: Identity, *, everywhere: bool, current: str = "", password: str = ""):
        with self.transaction() as db:
            db.execute("DELETE FROM sessions WHERE digest=?", (who.session,))
            if password:
                row = db.execute("SELECT password FROM users WHERE id=?", (who.id,)).fetchone()
                try:
                    PASSWORD.verify(row[0], current)
                except VerifyMismatchError:
                    raise HTTPException(400, "Check current password") from None
                db.execute(
                    "UPDATE users SET password=? WHERE id=?", (PASSWORD.hash(password), who.id)
                )
                db.execute("DELETE FROM codes WHERE email=?", (who.email,))
            if everywhere:
                db.execute("DELETE FROM sessions WHERE uid=?", (who.id,))

    def diary(self, who: Identity) -> Settings:
        from neroops.diaries import prepare_diary

        root = self.settings.data_dir / "users"
        path = root / str(UUID(who.id))
        config = self.settings.model_copy(update={"data_dir": path})
        with self.lock:
            if who.id not in self.ready:
                root.mkdir(exist_ok=True, mode=0o700)
                path.mkdir(exist_ok=True, mode=0o700)
                prepare_diary(config)
                self.ready.add(who.id)
        return config


def send_code(settings: Settings, email: str, purpose: str, code: str) -> None:
    message = EmailMessage()
    message["To"] = email
    message["From"] = settings.smtp_sender
    message["Subject"] = (
        "Восстановление пароля NeroOps" if purpose == "reset" else "Регистрация NeroOps"
    )
    message.set_content(
        "Введите код в NeroOps в течение 15 минут.\n\n"
        + code
        + "\n\nНикому не сообщайте код. Если вы его не запрашивали, проигнорируйте письмо."
    )
    try:
        with smtplib.SMTP(settings.smtp_host, settings.smtp_port, timeout=8) as server:
            if settings.smtp_starttls:
                server.starttls(context=ssl.create_default_context())
            if settings.smtp_login:
                server.login(settings.smtp_login, settings.smtp_password.get_secret_value())
            server.send_message(message)
    except (OSError, smtplib.SMTPException):
        # SMTP error text can include recipient addresses or the original message.
        logger.warning("Account email delivery failed")
