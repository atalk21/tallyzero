"""SQLAlchemy models. Importing this module registers every table on Base.metadata."""

from app.models.base import Base
from app.models.budget import Budget, CategoryGroup, LineItem, RecurringBill
from app.models.merchant_rule import MerchantRule
from app.models.simplefin import SimplefinConnection
from app.models.sync import SyncChange
from app.models.transaction import Transaction, TransactionSplit
from app.models.user import PasswordResetToken, RefreshToken, TotpRecoveryCode, User, UserTotpDevice

__all__ = [
    "Base",
    "Budget",
    "CategoryGroup",
    "LineItem",
    "PasswordResetToken",
    "RecurringBill",
    "RefreshToken",
    "MerchantRule",
    "SimplefinConnection",
    "SyncChange",
    "TotpRecoveryCode",
    "Transaction",
    "TransactionSplit",
    "User",
    "UserTotpDevice",
]
