"""TallyZero API application entry point."""

import asyncio
import logging
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from sqlalchemy import text

from app import __version__
from app.api.v1.auth import router as auth_router
from app.api.v1.budgets import router as budgets_router
from app.api.v1.recurring import router as recurring_router
from app.api.v1.sync import router as sync_router
from app.api.v1.transactions import router as transactions_router
from app.api.v1.reports import router as reports_router
from app.api.v1.simplefin import router as simplefin_router
from app.api.v1.exports import router as exports_router
from app.api.v1.merchant_rules import router as merchant_rules_router
from app.services.simplefin_sync import background_loop
from app.core.config import get_settings
from app.core.database import dispose_engine, get_engine
from app.core.problems import install_problem_handlers
from app.core.ratelimit import limiter

API_PREFIX = "/api/v1"

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")


@asynccontextmanager
async def lifespan(_: FastAPI):
    task = None
    if get_settings().simplefin_auto_sync_enabled:
        task = asyncio.create_task(background_loop())
    try:
        yield
    finally:
        if task is not None:
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
    await dispose_engine()


def create_app() -> FastAPI:
    settings = get_settings()
    settings.validate_startup_secrets()
    app = FastAPI(
        title="TallyZero API",
        version=__version__,
        description=(
            "Zero-based budgeting API. All money values are integer cents. "
            "Designed for the TallyZero web app and future mobile clients, including "
            "households that share one account across several devices."
        ),
        openapi_url=f"{API_PREFIX}/openapi.json",
        docs_url=f"{API_PREFIX}/docs",
        redoc_url=f"{API_PREFIX}/redoc",
        lifespan=lifespan,
    )
    app.state.limiter = limiter
    limiter.enabled = settings.auth_rate_limit_enabled
    install_problem_handlers(app)

    if settings.cors_origin_list:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=settings.cors_origin_list,
            allow_credentials=True,
            allow_methods=["*"],
            allow_headers=["*"],
        )

    app.include_router(auth_router, prefix=API_PREFIX)
    app.include_router(budgets_router, prefix=API_PREFIX)
    app.include_router(recurring_router, prefix=API_PREFIX)
    app.include_router(sync_router, prefix=API_PREFIX)
    app.include_router(transactions_router, prefix=API_PREFIX)
    app.include_router(reports_router, prefix=API_PREFIX)
    app.include_router(simplefin_router, prefix=API_PREFIX)
    app.include_router(exports_router, prefix=API_PREFIX)
    app.include_router(merchant_rules_router, prefix=API_PREFIX)

    @app.get(f"{API_PREFIX}/health", tags=["system"], summary="Liveness and database connectivity")
    async def health() -> JSONResponse:
        db_ok = False
        revision: str | None = None
        try:
            async with get_engine().connect() as conn:
                await conn.execute(text("SELECT 1"))
                db_ok = True
                try:
                    revision = (
                        await conn.execute(text("SELECT version_num FROM alembic_version"))
                    ).scalar_one_or_none()
                except Exception:  # migrations not applied yet
                    revision = None
        except Exception:
            db_ok = False
        body = {
            "status": "ok" if db_ok else "degraded",
            "app": settings.app_name,
            "version": __version__,
            "database": "ok" if db_ok else "unavailable",
            "schema_revision": revision,
        }
        return JSONResponse(body, status_code=200 if db_ok else 503)

    return app


app = create_app()
