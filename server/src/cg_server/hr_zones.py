"""Heart rate zones: read the user's Garmin zones and change them from the app or Claude.

Garmin Connect is the source of truth (the watch takes the zones from there). We keep a
copy in `hr_zones` so the app and Claude can show them without a Garmin request: every sync
refreshes it, and so does every change made here.

A change is made live, while the caller waits: under the sync lock (one Garmin session per
server), resume the user's tokens, read the zones again, change the floors and the max HR of
one sport in Garmin's own object, write it back (`PUT biometric-service/heartRateZones/`)
and read the zones again to see what Garmin kept. Same Garmin rules as the sync: a pause
before every request, HTTP 429 starts the 24 h pause, rejected tokens -> `needs_login`.
"""

import logging
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timedelta
from enum import StrEnum
from pathlib import Path
from typing import Any, TypeVar

from sqlalchemy import select
from sqlalchemy.orm import Session

from cg_server.crypto import decrypt
from cg_server.garmin import accounts
from cg_server.garmin.gateway import (
    GarminAuthError,
    GarminGateway,
    GarminRateLimited,
)
from cg_server.models import GarminStatus, HrZonesCache, User, utcnow
from cg_server.queries import as_utc
from cg_server.synclock import SyncBusy, sync_lock

log = logging.getLogger(__name__)

T = TypeVar("T")
ZONES = 5
MIN_BPM, MAX_BPM = 30, 250
# A refresh asked for within this time after the previous one returns the copy we have.
MIN_REFRESH_INTERVAL = timedelta(minutes=1)


class HrZonesError(ValueError):
    """Invalid zones; the message (English) goes back to the caller."""


class Refusal(StrEnum):
    NO_GARMIN = "no_garmin"
    NEEDS_LOGIN = "needs_login"
    RATE_LIMITED = "rate_limited"
    BUSY = "busy"
    UNKNOWN_SPORT = "unknown_sport"
    FAILED = "failed"


@dataclass(frozen=True)
class ZoneSet:
    """One sport's zones. `floors`: lower bound (bpm) of zones 1-5; zone 5 ends at
    `max_hr`. `sport`: Garmin key, e.g. DEFAULT (all sports), RUNNING, CYCLING."""

    sport: str
    method: str | None
    max_hr: int
    resting_hr: int | None
    lthr: int | None
    floors: tuple[int, ...]


@dataclass(frozen=True)
class Outcome:
    """Result of a live refresh or change. `refusal` None = done. `mismatch`: Garmin kept
    other values than we sent (the zones show what Garmin has now)."""

    zones: list[ZoneSet]
    fetched_at: datetime | None
    refusal: Refusal | None = None
    retry_at: datetime | None = None
    mismatch: bool = False


def _bpm(value: Any) -> int | None:
    if isinstance(value, bool) or not isinstance(value, int | float):
        return None
    number = round(value)
    return number if MIN_BPM <= number <= MAX_BPM else None


def parse(raw: Any) -> list[ZoneSet]:
    """Garmin's list -> our zone sets; malformed entries are skipped. DEFAULT first."""
    sets: list[ZoneSet] = []
    for entry in raw if isinstance(raw, list) else []:
        if not isinstance(entry, dict) or not isinstance(entry.get("sport"), str):
            continue
        floors = tuple(_bpm(entry.get(f"zone{i}Floor")) for i in range(1, ZONES + 1))
        max_hr = _bpm(entry.get("maxHeartRateUsed"))
        if max_hr is None or any(f is None for f in floors):
            continue
        method = entry.get("trainingMethod")
        sets.append(
            ZoneSet(
                sport=entry["sport"],
                method=method if isinstance(method, str) else None,
                max_hr=max_hr,
                resting_hr=_bpm(entry.get("restingHeartRateUsed")),
                lthr=_bpm(entry.get("lactateThresholdHeartRateUsed")),
                floors=tuple(f for f in floors if f is not None),
            )
        )
    sets.sort(key=lambda z: (z.sport != "DEFAULT", z.sport))
    return sets


def validate(floors: list[int], max_hr: int) -> tuple[tuple[int, ...], int]:
    if len(floors) != ZONES:
        raise HrZonesError(f"floors must have {ZONES} values (lower bound of zones 1-5).")
    values = [*floors, max_hr]
    if any(isinstance(v, bool) or not isinstance(v, int) for v in values):
        raise HrZonesError("Heart rates must be whole numbers (bpm).")
    if any(not MIN_BPM <= v <= MAX_BPM for v in values):
        raise HrZonesError(f"Heart rates must be between {MIN_BPM} and {MAX_BPM} bpm.")
    if any(a >= b for a, b in zip(values, values[1:], strict=False)):
        raise HrZonesError("Each zone must start higher than the previous one, below max HR.")
    return tuple(floors), max_hr


def edited(entry: dict[str, Any], floors: tuple[int, ...], max_hr: int) -> dict[str, Any]:
    """Garmin's object for one sport with new floors and max HR, other fields unchanged."""
    new = dict(entry)
    for i, floor in enumerate(floors, start=1):
        new[f"zone{i}Floor"] = floor
    new["maxHeartRateUsed"] = max_hr
    if "changeState" in new:
        new["changeState"] = "CHANGED"
    return new


def cached(session: Session, user_id: int) -> HrZonesCache | None:
    return session.scalar(select(HrZonesCache).where(HrZonesCache.user_id == user_id))


def store(session: Session, user_id: int, raw: list[dict[str, Any]]) -> HrZonesCache:
    """Save Garmin's list as the user's copy (the caller commits)."""
    row = cached(session, user_id) or HrZonesCache(user_id=user_id)
    row.zones_json = [dict(z) for z in raw if isinstance(z, dict)]
    row.fetched_at = utcnow()
    session.add(row)
    return row


def current(session: Session, user_id: int) -> tuple[list[ZoneSet], datetime | None]:
    row = cached(session, user_id)
    if row is None:
        return [], None
    return parse(row.zones_json), as_utc(row.fetched_at)


class _Paced:
    def __init__(self, delay_s: float, sleep: Callable[[float], None]) -> None:
        self.delay_s, self.sleep, self.requests = delay_s, sleep, 0

    def __call__(self, fn: Callable[..., T], *args: Any) -> T:
        if self.requests and self.delay_s > 0:
            self.sleep(self.delay_s)
        self.requests += 1
        return fn(*args)


@dataclass(frozen=True)
class Change:
    sport: str
    floors: tuple[int, ...]
    max_hr: int


def _refused(session: Session, user: User, refusal: Refusal, **kw: Any) -> Outcome:
    zones, fetched_at = current(session, user.id)
    return Outcome(zones, fetched_at, refusal, **kw)


def _live(
    session: Session,
    user: User,
    gateway: GarminGateway,
    *,
    key: str,
    lock_dir: Path,
    change: Change | None,
    delay_s: float,
    sleep: Callable[[float], None],
) -> Outcome:
    now = utcnow()
    creds = user.garmin_credentials
    if creds is None or creds.encrypted_tokens is None:
        return _refused(session, user, Refusal.NO_GARMIN)
    if creds.status == GarminStatus.NEEDS_LOGIN:
        return _refused(session, user, Refusal.NEEDS_LOGIN)
    if (until := accounts.rate_limit_cooldown_until(user, now)) is not None:
        return _refused(session, user, Refusal.RATE_LIMITED, retry_at=until)
    if change is not None:
        known = {z.sport for z in current(session, user.id)[0]}
        if known and change.sport not in known:
            return _refused(session, user, Refusal.UNKNOWN_SPORT)
    try:
        with sync_lock(lock_dir):
            tokens = decrypt(creds.encrypted_tokens, key)
            return _live_locked(session, user, gateway, tokens, key, change, _Paced(delay_s, sleep))
    except SyncBusy:
        return _refused(session, user, Refusal.BUSY)


def _live_locked(
    session: Session,
    user: User,
    gateway: GarminGateway,
    tokens: str,
    key: str,
    change: Change | None,
    paced: _Paced,
) -> Outcome:
    resumed = mismatch = False
    try:
        paced(gateway.resume, tokens)
        resumed = True
        raw = paced(gateway.get_heart_rate_zones)
        if change is not None:
            entry = next((z for z in raw if z.get("sport") == change.sport), None)
            if entry is None:
                store(session, user.id, raw)
                session.commit()
                return _refused(session, user, Refusal.UNKNOWN_SPORT)
            paced(gateway.update_heart_rate_zones, [edited(entry, change.floors, change.max_hr)])
            raw = paced(gateway.get_heart_rate_zones)
            kept = next((z for z in parse(raw) if z.sport == change.sport), None)
            mismatch = kept is None or (kept.floors, kept.max_hr) != (
                change.floors,
                change.max_hr,
            )
        store(session, user.id, raw)
        session.commit()
    except GarminRateLimited:
        session.rollback()
        accounts.mark_rate_limited(session, user)
        return _refused(
            session, user, Refusal.RATE_LIMITED, retry_at=accounts.rate_limit_cooldown_until(user)
        )
    except GarminAuthError:
        session.rollback()
        accounts.mark_needs_login(session, user)
        return _refused(session, user, Refusal.NEEDS_LOGIN)
    except Exception as e:
        session.rollback()
        log.warning("hr zones user_id=%s failed: %s", user.id, type(e).__name__)
        return _refused(session, user, Refusal.FAILED)
    finally:
        if resumed:
            try:
                accounts.store_session_tokens(session, user, gateway.dumps(), key)
            except Exception as e:  # never lose the outcome because of this
                session.rollback()
                log.warning("saving Garmin tokens failed: %s", type(e).__name__)
    if change is not None:
        log.info(
            "hr zones user_id=%s sport=%s changed mismatch=%s", user.id, change.sport, mismatch
        )
    zones, fetched_at = current(session, user.id)
    return Outcome(zones, fetched_at, mismatch=mismatch)


def refresh(
    session: Session,
    user: User,
    gateway: GarminGateway,
    *,
    key: str,
    lock_dir: Path,
    delay_s: float = 2.0,
    sleep: Callable[[float], None] = time.sleep,
) -> Outcome:
    """Read the zones from Garmin now (the copy is returned if it is under a minute old)."""
    zones, fetched_at = current(session, user.id)
    if fetched_at is not None and utcnow() - fetched_at < MIN_REFRESH_INTERVAL:
        return Outcome(zones, fetched_at)
    return _live(
        session,
        user,
        gateway,
        key=key,
        lock_dir=lock_dir,
        change=None,
        delay_s=delay_s,
        sleep=sleep,
    )


def update(
    session: Session,
    user: User,
    gateway: GarminGateway,
    *,
    sport: str,
    floors: list[int],
    max_hr: int,
    key: str,
    lock_dir: Path,
    delay_s: float = 2.0,
    sleep: Callable[[float], None] = time.sleep,
) -> Outcome:
    """Change one sport's zones in Garmin Connect. Raises HrZonesError for bad values."""
    checked_floors, checked_max = validate(floors, max_hr)
    change = Change(sport.strip().upper(), checked_floors, checked_max)
    return _live(
        session,
        user,
        gateway,
        key=key,
        lock_dir=lock_dir,
        change=change,
        delay_s=delay_s,
        sleep=sleep,
    )


class HrZonesService:
    """`refresh` / `update` with the server's settings (blocking: from a worker thread)."""

    def __init__(
        self,
        settings: Any,
        gateway_factory: Callable[[], GarminGateway],
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self.settings, self.gateway_factory, self.sleep = settings, gateway_factory, sleep

    def _kw(self) -> dict[str, Any]:
        return {
            "key": self.settings.encryption_key or "",
            "lock_dir": self.settings.data_dir,
            "delay_s": self.settings.sync_request_delay_s,
            "sleep": self.sleep,
        }

    def refresh(self, session: Session, user: User) -> Outcome:
        if not self.settings.encryption_key:
            return _refused(session, user, Refusal.NO_GARMIN)
        return refresh(session, user, self.gateway_factory(), **self._kw())

    def update(
        self, session: Session, user: User, sport: str, floors: list[int], max_hr: int
    ) -> Outcome:
        checked = validate(floors, max_hr)  # bad values before anything else
        if not self.settings.encryption_key:
            return _refused(session, user, Refusal.NO_GARMIN)
        return update(
            session,
            user,
            self.gateway_factory(),
            sport=sport,
            floors=list(checked[0]),
            max_hr=checked[1],
            **self._kw(),
        )
