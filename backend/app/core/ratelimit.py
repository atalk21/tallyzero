"""Proxy-aware rate limiting for authentication endpoints (slowapi, in-memory, per client IP)."""

import ipaddress

from fastapi import Request
from slowapi import Limiter

from app.core.config import get_settings


def _parse_ip(raw: str | None) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    if not raw:
        return None
    candidate = raw.strip()
    if not candidate:
        return None
    try:
        return ipaddress.ip_address(candidate)
    except ValueError:
        return None


def _is_trusted(
    addr: ipaddress.IPv4Address | ipaddress.IPv6Address,
    networks: list[ipaddress.IPv4Network | ipaddress.IPv6Network],
) -> bool:
    return any(addr in net for net in networks)


def get_client_ip(request: Request) -> str:
    """Resolve the real client IP safely.

    If request.client.host is NOT inside TRUSTED_PROXY_IPS, forwarded headers
    are ignored completely so untrusted callers cannot spoof their IP.

    If request.client.host IS a trusted proxy, walk X-Forwarded-For from right
    to left and return the rightmost IP that is not itself a trusted proxy (falling back
    to X-Real-IP or request.client.host).
    """
    remote = request.client.host if request.client and request.client.host else "127.0.0.1"
    remote_ip = _parse_ip(remote)
    if remote_ip is None:
        return remote

    networks = get_settings().trusted_proxy_networks
    if not _is_trusted(remote_ip, networks):
        return str(remote_ip)

    xff = request.headers.get("x-forwarded-for")
    if xff:
        parsed_chain = [ip for part in xff.split(",") if (ip := _parse_ip(part)) is not None]
        if parsed_chain:
            for ip in reversed(parsed_chain):
                if not _is_trusted(ip, networks):
                    return str(ip)
            return str(parsed_chain[0])

    x_real = _parse_ip(request.headers.get("x-real-ip"))
    if x_real is not None:
        return str(x_real)

    return str(remote_ip)


limiter = Limiter(key_func=get_client_ip, enabled=get_settings().auth_rate_limit_enabled)


def _limit(name: str):
    def provider() -> str:
        return getattr(get_settings(), name)

    return provider


limit_default = _limit("auth_rate_limit_default")
limit_login = _limit("auth_rate_limit_login")
limit_register = _limit("auth_rate_limit_register")
limit_refresh = _limit("auth_rate_limit_refresh")
limit_2fa = _limit("auth_rate_limit_2fa")
limit_password_reset = _limit("auth_rate_limit_password_reset")
