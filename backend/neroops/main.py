from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles

from neroops.accounts import Accounts
from neroops.api import router
from neroops.auth import AccountGuard
from neroops.auth import router as auth_router
from neroops.config import get_settings
from neroops.diaries import prepare_diary

project_root = Path(__file__).resolve().parents[2]


@asynccontextmanager
async def lifespan(app: FastAPI):
    config = app.state.settings
    config.prepare_directories()
    if config.account_origin:
        app.state.accounts = Accounts(config)
    else:
        prepare_diary(config)
        app.state.accounts = None
    yield


app = FastAPI(
    title="NeroOps API",
    version="0.1.0",
    lifespan=lifespan,
)

settings = app.state.settings = get_settings()
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.allowed_origins,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)
app.add_middleware(AccountGuard)
app.include_router(auth_router)
app.include_router(router)

frontend_dist = project_root / "frontend" / "dist"
assets_dir = frontend_dist / "assets"
if assets_dir.exists():
    app.mount("/assets", StaticFiles(directory=assets_dir), name="assets")


@app.get("/{path:path}", include_in_schema=False)
def serve_spa(path: str) -> FileResponse:
    if path == "api" or path.startswith("api/"):
        raise HTTPException(status_code=404, detail="Not found")
    requested = (frontend_dist / path).resolve()
    if path and requested.is_relative_to(frontend_dist.resolve()) and requested.is_file():
        return FileResponse(requested)
    index = frontend_dist / "index.html"
    if index.exists():
        return FileResponse(index)
    fallback = project_root / "frontend" / "public" / "fallback.html"
    return FileResponse(fallback)
