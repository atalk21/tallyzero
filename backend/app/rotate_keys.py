"""Re-encrypt all stored TOTP secrets under the primary TOTP_ENCRYPTION_KEY.

Usage:
    TOTP_ENCRYPTION_KEY="new_key,old_key" python -m app.rotate_keys

After this script succeeds, old_key can be removed from TOTP_ENCRYPTION_KEY.
"""

import asyncio
import logging

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.database import dispose_engine, get_sessionmaker
from app.core.security import rotate_totp_secret
from app.models import SimplefinConnection, User, UserTotpDevice

logger = logging.getLogger("tallyzero.rotate_keys")


async def rotate_all_totp_secrets(db: AsyncSession) -> int:
    """Rotate every stored TOTP ciphertext in user_totp_devices (and legacy users.totp_secret_enc)."""
    rotated = 0

    devices = (await db.execute(select(UserTotpDevice))).scalars().all()
    for dev in devices:
        dev.secret_enc = rotate_totp_secret(dev.secret_enc)
        rotated += 1

    legacy_users = (
        await db.execute(select(User).where(User.totp_secret_enc.is_not(None)))
    ).scalars().all()
    for user in legacy_users:
        if user.totp_secret_enc:
            user.totp_secret_enc = rotate_totp_secret(user.totp_secret_enc)
            rotated += 1

    connections = (await db.execute(select(SimplefinConnection))).scalars().all()
    for conn in connections:
        conn.access_url_enc = rotate_totp_secret(conn.access_url_enc)
        rotated += 1

    await db.commit()
    return rotated


async def _main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    try:
        async with get_sessionmaker()() as db:
            count = await rotate_all_totp_secrets(db)
            logger.info("Rotated %d encrypted TOTP secret(s) to the primary key.", count)
    finally:
        await dispose_engine()


if __name__ == "__main__":
    asyncio.run(_main())
