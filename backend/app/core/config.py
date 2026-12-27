"""Application settings, loaded exclusively from environment variables."""

import ipaddress
from functools import lru_cache

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

DEFAULT_TRUSTED_PROXY_IPS = "127.0.0.1/32,::1/128,172.16.0.0/12,10.0.0.0/8,192.168.0.0/16"


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=None, extra="ignore", case_sensitive=False)

    app_name: str = "TallyZero"
    environment: str = "development"
    database_url: str = Field(
        default="postgresql+asyncpg://tallyzero:tallyzero_dev@localhost:5432/tallyzero",
        description="SQLAlchemy async URL (postgresql+asyncpg://...).",
    )
    secret_key: str = "dev-only-insecure-secret-change-me"
    previous_secret_key: str = ""
    # Comma-separated Fernet keys (first key is primary for new encryptions; all keys decrypt).
    totp_encryption_key: str = ""
    cors_origins: str = ""
    access_token_minutes: int = 15
    refresh_token_days: int = 30
    mfa_challenge_minutes: int = 5
    password_reset_minutes: int = 30
    # Public base URL of the web app, used to build password-reset links in emails.
    public_base_url: str = "http://localhost:8080"

    # Set ALLOW_REGISTRATION=false to refuse new sign-ups (POST /api/v1/auth/register -> 403).
    allow_registration: bool = True

    # Comma-separated IPs/CIDRs whose X-Forwarded-For / X-Real-IP headers are trusted.
    trusted_proxy_ips: str = DEFAULT_TRUSTED_PROXY_IPS

    smtp_host: str = ""
    smtp_port: int = 587
    smtp_username: str = ""
    smtp_password: str = ""
    smtp_from: str = ""
    smtp_starttls: bool = True

    # Rate limiting (per client IP). Limits use the "N/period" syntax, e.g. "10/minute".
    # SimpleFIN background auto-sync loop (master switch) and session-start cooldown.
    simplefin_auto_sync_enabled: bool = True
    simplefin_session_sync_cooldown_minutes: int = 60
    simplefin_auto_sync_check_minutes: int = 15
    # IANA timezone (e.g. "America/New_York") used to turn bank timestamps into calendar dates.
    # Empty: fall back to the TZ environment variable, then the container's local timezone, then UTC.
    app_timezone: str = ""

    auth_rate_limit_enabled: bool = True
    auth_rate_limit_default: str = "60/minute"
    auth_rate_limit_login: str = "10/minute"
    auth_rate_limit_register: str = "5/minute"
    auth_rate_limit_refresh: str = "60/minute"
    auth_rate_limit_2fa: str = "10/minute"
    auth_rate_limit_password_reset: str = "5/minute"

    @property
    def cors_origin_list(self) -> list[str]:
        return [o.strip() for o in self.cors_origins.split(",") if o.strip()]

    @property
    def is_production(self) -> bool:
        return self.environment.lower() == "production"

    @property
    def trusted_proxy_networks(self) -> list[ipaddress.IPv4Network | ipaddress.IPv6Network]:
        nets: list[ipaddress.IPv4Network | ipaddress.IPv6Network] = []
        for entry in self.trusted_proxy_ips.split(","):
            entry = entry.strip()
            if not entry:
                continue
            try:
                nets.append(ipaddress.ip_network(entry, strict=False))
            except ValueError:
                continue
        return nets

    def validate_startup_secrets(self) -> None:
        """Refuse to start in production with missing or placeholder secrets."""
        if not self.is_production:
            return
        sk = self.secret_key.strip()
        if not sk or sk.startswith("dev-only") or sk.startswith("CHANGE_ME"):
            raise RuntimeError(
                "SECRET_KEY must be set to a strong, non-placeholder value when ENVIRONMENT=production."
            )
        tk = self.totp_encryption_key.strip()
        if not tk or any(part.strip().startswith("CHANGE_ME") for part in tk.split(",") if part.strip()):
            raise RuntimeError(
                "TOTP_ENCRYPTION_KEY must be set to a valid key (not empty or CHANGE_ME) when ENVIRONMENT=production."
            )


@lru_cache
def get_settings() -> Settings:
    return Settings()
