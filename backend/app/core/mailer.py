"""Password-reset delivery: SMTP when configured, otherwise a server-log fallback."""

import asyncio
import logging
import smtplib
from email.message import EmailMessage

from app.core.config import get_settings

logger = logging.getLogger("tallyzero.mailer")


def _send_smtp(to: str, subject: str, body: str) -> None:
    s = get_settings()
    msg = EmailMessage()
    msg["From"] = s.smtp_from or s.smtp_username or "no-reply@tallyzero.local"
    msg["To"] = to
    msg["Subject"] = subject
    msg.set_content(body)
    with smtplib.SMTP(s.smtp_host, s.smtp_port, timeout=15) as server:
        if s.smtp_starttls:
            try:
                server.starttls()
            except smtplib.SMTPNotSupportedError:
                logger.warning("SMTP server does not support STARTTLS; sending without TLS")
        if s.smtp_username:
            server.login(s.smtp_username, s.smtp_password)
        server.send_message(msg)


async def deliver_password_reset(email: str, token: str) -> None:
    s = get_settings()
    link = f"{s.public_base_url.rstrip('/')}/reset-password?token={token}"
    if s.smtp_host:
        body = (
            "A password reset was requested for your TallyZero account.\n\n"
            f"Reset link: {link}\n"
            f"Reset token: {token}\n\n"
            f"This token expires in {s.password_reset_minutes} minutes and can be used once.\n"
            "If you did not request this, you can ignore this message."
        )
        try:
            await asyncio.to_thread(_send_smtp, email, "TallyZero password reset", body)
            logger.info("Password reset email sent via SMTP")
        except Exception:
            logger.exception("Failed to send password reset email via SMTP")
        return
    logger.warning(
        "PASSWORD RESET (SMTP not configured) email=%s token=%s link=%s expires_in_minutes=%s",
        email,
        token,
        link,
        s.password_reset_minutes,
    )
