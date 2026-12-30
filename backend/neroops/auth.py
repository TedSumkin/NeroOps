"""Fail closed before reading diary request bodies, including multipart attachments."""

from typing import Annotated

from fastapi import APIRouter, BackgroundTasks, HTTPException, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute
from pydantic import BaseModel, ConfigDict, EmailStr, StringConstraints
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import MutableHeaders

from neroops.accounts import SESSION_SECONDS, Accounts, Identity
from neroops.config import active_diary

AUTH = "/api/v1/auth"
COOKIE = "__Host-neroops"
PUBLIC = {
    AUTH + "/" + name
    for name in ("ready", "status", "register", "resend", "forgot", "verify", "reset", "login")
}


class AccountGuard:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or not scope["path"].startswith("/api/"):
            return await self.app(scope, receive, send)
        request = Request(scope)
        path = scope["path"]
        headers = request.headers
        auth = headers.get("authorization", "")
        accounts = request.app.state.accounts

        async def refuse(status: int):
            response = JSONResponse(
                {"detail": "Access denied"}, status, headers={"Cache-Control": "no-store"}
            )
            await response(scope, receive, send)

        async def no_store(message):
            if message["type"] == "http.response.start":
                MutableHeaders(scope=message)["cache-control"] = "no-store"
            await send(message)

        if path == "/api/v1/health":
            return await self.app(scope, receive, send)
        if accounts is None:
            if path == AUTH + "/ready" or "x-neroops-require-accounts" in headers:
                return await refuse(403)
            if path.startswith(AUTH + "/") and path != AUTH + "/status":
                return await refuse(404)
            if (
                auth.lower().startswith("bearer ")
                or "x-neroops-account" in headers
                or COOKIE in request.cookies
                or "account" in request.query_params
            ):
                return await refuse(401)
            return await self.app(scope, receive, no_store)

        origin = accounts.settings.account_origin
        source = headers.get("origin")
        if (
            request.url.scheme != "https"
            or "https://" + headers.get("host", "") != origin
            or source not in (None, origin)
        ):
            return await refuse(403)
        client = headers.get("x-neroops-client")
        if request.method not in ("GET", "HEAD"):
            if client not in ("android", "web") or (client == "web" and source != origin):
                return await refuse(403)
        if auth and not auth.startswith("Bearer "):
            return await refuse(401)
        if auth and (COOKIE in request.cookies or source is not None):
            return await refuse(403)

        token = auth[7:] if auth else request.cookies.get(COOKIE, "")
        who = await run_in_threadpool(accounts.identify, token)
        request.state.identity = who
        if path not in PUBLIC:
            if not who:
                return await refuse(401)
            if not auth:
                # A stale tab must not use another tab's replacement cookie.
                expected = headers.get("x-neroops-account")
                if request.method == "GET" and (
                    path == "/api/v1/export" or path.startswith("/api/v1/attachments/")
                ):
                    expected = expected or request.query_params.get("account")
                if expected != who.id or (request.method != "GET" and source != origin):
                    return await refuse(403)

        if path.startswith(AUTH + "/"):
            return await self.app(scope, receive, no_store)
        config = await run_in_threadpool(accounts.diary, who)
        handle = active_diary.set(config)
        try:
            await self.app(scope, receive, no_store)
        finally:
            active_diary.reset(handle)


class SafeBody(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def safe(request: Request):
            try:
                return await handler(request)
            except RequestValidationError:
                # FastAPI's default error detail includes rejected input values.
                raise HTTPException(422, "Check the email, code or password format") from None

        return safe


router = APIRouter(prefix=AUTH, route_class=SafeBody)


class Address(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=False)
    email: EmailStr


Password = Annotated[str, StringConstraints(min_length=15, max_length=128)]
Current = Annotated[str, StringConstraints(min_length=1, max_length=128)]


class Login(Address):
    password: Current


class Proof(Address):
    code: Annotated[str, StringConstraints(min_length=1, max_length=128)]
    password: Password


class ChangePassword(BaseModel):
    current: Current
    password: Password


def rate(request: Request, email: str, group: str) -> Accounts:
    accounts = request.app.state.accounts
    accounts.limit(request.client.host if request.client else "unknown", email, group)
    return accounts


def describe(who: Identity | None):
    if who is None:
        return {"enabled": True}
    return {"enabled": True, "id": who.id, "email": who.email, "expires": who.expires}


@router.get("/ready", status_code=204)
def ready():
    """Used by the account-only proxy. The owner guard rejects this endpoint."""


@router.get("/status")
def status(request: Request):
    if request.app.state.accounts is None:
        return {"enabled": False}
    return describe(request.state.identity)


@router.post("/register", status_code=202)
@router.post("/resend", status_code=202)
@router.post("/forgot", status_code=202)
def request_code(request: Request, payload: Address, background: BackgroundTasks):
    email = payload.email.lower()
    accounts = rate(request, email, "mail")
    purpose = "reset" if request.url.path.endswith("/forgot") else "verify"
    background.add_task(accounts.issue, email, purpose)
    return {"accepted": True}


@router.post("/verify", status_code=204)
@router.post("/reset", status_code=204)
def redeem(request: Request, payload: Proof):
    email = payload.email.lower()
    accounts = rate(request, email, "redeem")
    purpose = "reset" if request.url.path.endswith("/reset") else "verify"
    accounts.redeem(email, purpose, payload.code, payload.password)


@router.post("/login")
def login(request: Request, payload: Login, response: Response):
    email = payload.email.lower()
    who, token = rate(request, email, "login").login(email, payload.password)
    result = describe(who)
    if request.headers["x-neroops-client"] == "android":
        result["token"] = token
    else:
        response.set_cookie(
            COOKIE, token, secure=True, httponly=True, samesite="strict", max_age=SESSION_SECONDS
        )
    return result


def clear_cookie(response: Response):
    response.delete_cookie(COOKIE, secure=True, httponly=True, samesite="strict")


@router.post("/logout", status_code=204)
@router.post("/revoke-all", status_code=204)
def logout(request: Request, response: Response):
    request.app.state.accounts.revoke(
        request.state.identity, everywhere=request.url.path.endswith("/revoke-all")
    )
    clear_cookie(response)


@router.post("/change-password", status_code=204)
def change_password(request: Request, payload: ChangePassword, response: Response):
    who = request.state.identity
    rate(request, who.email, "change").revoke(
        who, everywhere=True, current=payload.current, password=payload.password
    )
    clear_cookie(response)
