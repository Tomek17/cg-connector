"""Daily sync of Garmin data for one user: activities, their details, VO2max.

Rules (MASTER_PROMPT 3.1, docs/research/garmin.md section 5):
- Newest data first. Every run first syncs the current window: from the forward cursor
  (`cursor_date`, last day fully synced) minus 3 days for late edits up to today; the
  first sync takes the last 30 days. Only then the rest of the request limit goes to the
  history: chunks of 30 days from the backfill cursor (`backfill_date`, oldest day synced)
  backwards, newest first, down to 12 months. Everything between the two cursors is saved.
- One transaction per activity (summary + details), and the cursors are saved after each
  chunk, so an interrupted sync (laptop sleep) resumes where it stopped.
- The user's heart rate zone settings once per run (copy in `hr_zones`).
- Details (laps, HR zones, strength sets) for new activities and ones whose summary changed.
  At the end of a run, with what is left of the request limit: again for activities of the
  last 3 days (sets corrected in Garmin do not change the summary) and a few older ones whose
  details failed before (once a week each). A failed refetch never replaces good details.
- Activities deleted in Garmin within the current window are deleted here too, after a
  second list request confirms it; many missing at once are left alone as suspicious.
- A pause before every request. HTTP 429 stops the sync at once, with no retries, and
  starts the 24 h pause for this user. Tokens are saved again after every session.
- Error texts stored in `sync_runs.error` are fixed strings: no response bodies.
"""

import logging
import re
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta
from datetime import time as dt_time
from pathlib import Path
from typing import Any, TypeVar
from zoneinfo import ZoneInfo

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from cg_server import hr_zones
from cg_server.config import Settings
from cg_server.crypto import decrypt
from cg_server.garmin import accounts
from cg_server.garmin.gateway import GarminAuthError, GarminGateway, GarminRateLimited
from cg_server.models import (
    Activity,
    ActivityDetails,
    ActivityKind,
    GarminStatus,
    SyncRun,
    SyncStatus,
    User,
    Vo2Max,
    utcnow,
)
from cg_server.synclock import sync_lock

log = logging.getLogger(__name__)

T = TypeVar("T")
GARMIN_DATETIME = "%Y-%m-%d %H:%M:%S"
# Older climbing sessions whose typed splits are fetched per run (1 request each).
CLIMBING_BACKFILL_PER_RUN = 20
# Older activities whose details failed, retried per run, and how long to wait between tries.
FAILED_RETRY_PER_RUN = 5
FAILED_RETRY_AFTER = timedelta(days=7)
# More activities than this missing from Garmin at once: not deleted (wrong account, bad answer).
MAX_DELETED_PER_RUN = 5
# Keys never stored, at any depth: GPS positions, owner and device identifiers.
PRIVATE_KEY = re.compile(
    r"latitude|longitude|owner|location|device|userprofile|profileimage|polyline", re.I
)
DETAIL_FIELDS = ("laps_json", "hr_zones_json", "exercise_sets_json", "typed_splits_json")
VO2MAX_SPORTS = {"generic": "running", "cycling": "cycling"}


@dataclass(frozen=True)
class SyncOptions:
    timezone: str = "Europe/Warsaw"
    history_days: int = 365
    chunk_days: int = 30
    overlap_days: int = 3
    request_delay_s: float = 2.0
    # Requests per run; a longer history is finished by the following runs.
    max_requests: int = 300

    @classmethod
    def from_settings(cls, settings: Settings) -> "SyncOptions":
        return cls(
            timezone=settings.timezone,
            history_days=settings.sync_history_days,
            request_delay_s=settings.sync_request_delay_s,
            max_requests=settings.sync_max_requests_per_run,
        )


@dataclass
class SyncResult:
    status: SyncStatus
    activities_new: int = 0
    activities_updated: int = 0
    vo2max_points: int = 0
    error: str | None = None


class RequestLimitReached(Exception):
    """The per-run request limit is used up; the sync continues next time."""


class _Paced:
    """Calls the gateway with a pause before every request except the first, and stops
    (RequestLimitReached) once `max_requests` requests were made in this run."""

    def __init__(self, delay_s: float, sleep: Callable[[float], None], max_requests: int) -> None:
        self.delay_s, self.sleep, self.max_requests = delay_s, sleep, max_requests
        self.requests = 0

    def reserve(self, n: int) -> None:
        """Make sure `n` more requests fit in the limit, so a group is never cut in half."""
        if self.requests + n > self.max_requests:
            raise RequestLimitReached

    def __call__(self, fn: Callable[..., T], *args: Any) -> T:
        self.reserve(1)
        if self.requests and self.delay_s > 0:
            self.sleep(self.delay_s)
        self.requests += 1
        return fn(*args)


CYCLING_KEYS = ("cycl", "bik", "ride", "spin")


def normalize_kind(type_key: str) -> ActivityKind:
    key = type_key.lower()
    if "swim" in key:
        return ActivityKind.SWIMMING
    if any(k in key for k in CYCLING_KEYS):
        return ActivityKind.CYCLING
    if "run" in key:
        return ActivityKind.RUNNING
    if "strength" in key:
        return ActivityKind.STRENGTH
    if "climb" in key or "boulder" in key:
        return ActivityKind.CLIMBING
    return ActivityKind.OTHER


def scrub(value: Any) -> Any:
    """Drop private keys (GPS, owner, device) recursively."""
    if isinstance(value, dict):
        return {k: scrub(v) for k, v in value.items() if not PRIVATE_KEY.search(str(k))}
    if isinstance(value, list):
        return [scrub(v) for v in value]
    return value


def trimmed_summary(raw: dict[str, Any]) -> dict[str, Any]:
    """Scalar summary fields only (no nested structures), without private keys."""
    summary = {
        k: v
        for k, v in raw.items()
        if isinstance(v, str | int | float | bool) and not PRIVATE_KEY.search(k)
    }
    type_key = (raw.get("activityType") or {}).get("typeKey")
    if type_key:
        summary["activityTypeKey"] = type_key
    return summary


def _float(raw: dict[str, Any], key: str) -> float | None:
    value = raw.get(key)
    return float(value) if isinstance(value, int | float) and not isinstance(value, bool) else None


def _parse_times(raw: dict[str, Any], tz: ZoneInfo) -> tuple[datetime, datetime]:
    local = datetime.strptime(raw["startTimeLocal"][:19], GARMIN_DATETIME)
    gmt = raw.get("startTimeGMT")
    if gmt:
        utc = datetime.strptime(gmt[:19], GARMIN_DATETIME).replace(tzinfo=UTC)
    else:
        utc = local.replace(tzinfo=tz).astimezone(UTC)
    return utc, local


def _apply_summary(activity: Activity, raw: dict[str, Any], tz: ZoneInfo) -> None:
    type_key = str((raw.get("activityType") or {}).get("typeKey") or "")
    activity.kind = normalize_kind(type_key)
    activity.type_key = type_key[:64]
    activity.name = (raw.get("activityName") or None) and str(raw["activityName"])[:200]
    activity.start_time_utc, activity.start_time_local = _parse_times(raw, tz)
    activity.duration_s = _float(raw, "duration")
    activity.moving_duration_s = _float(raw, "movingDuration")
    activity.distance_m = _float(raw, "distance")
    activity.avg_hr = _float(raw, "averageHR")
    activity.max_hr = _float(raw, "maxHR")
    speed = _float(raw, "averageSpeed")
    activity.avg_speed_mps = speed
    running = activity.kind == ActivityKind.RUNNING
    activity.avg_pace_s_per_km = 1000.0 / speed if running and speed else None
    activity.elevation_gain_m = _float(raw, "elevationGain")
    activity.avg_power_w = _float(raw, "avgPower")
    activity.avg_cadence_spm = _float(raw, "averageRunningCadenceInStepsPerMinute")
    activity.aerobic_training_effect = _float(raw, "aerobicTrainingEffect")
    activity.anaerobic_training_effect = _float(raw, "anaerobicTrainingEffect")
    activity.training_load = _float(raw, "activityTrainingLoad")
    activity.summary_json = trimmed_summary(raw)


def _ids(raw_list: list[dict[str, Any]]) -> set[int]:
    return {int(raw["activityId"]) for raw in raw_list if raw.get("activityId") is not None}


def _date_range(start: date, end: date, days: int) -> list[tuple[date, date]]:
    chunks = []
    while start <= end:
        chunk_end = min(start + timedelta(days=days - 1), end)
        chunks.append((start, chunk_end))
        start = chunk_end + timedelta(days=1)
    return chunks


def last_cursors(session: Session, user: User) -> tuple[date | None, date | None]:
    """(forward cursor, backfill cursor) over all runs, also interrupted ones: data from
    the backfill cursor up to the forward cursor is saved."""
    forward, backfill = session.execute(
        select(func.max(SyncRun.cursor_date), func.min(SyncRun.backfill_date)).where(
            SyncRun.user_id == user.id
        )
    ).one()
    return forward, backfill


class _UserSync:
    def __init__(
        self,
        session: Session,
        user: User,
        gateway: GarminGateway,
        run: SyncRun,
        options: SyncOptions,
        paced: _Paced,
    ) -> None:
        self.session, self.user, self.gateway, self.run = session, user, gateway, run
        self.tz = ZoneInfo(options.timezone)
        self.paced = paced
        self.vo2max_points = 0
        self.fetched: set[int] = set()  # Garmin ids whose details were fetched in this run

    def forward(self, start: date, today: date, chunk_days: int, backfill: date | None) -> None:
        """Current window, oldest chunk first, so the forward cursor stays contiguous."""
        for chunk_start, chunk_end in _date_range(start, today, chunk_days):
            seen = self.chunk(chunk_start, chunk_end)
            self.remove_deleted(chunk_start, chunk_end, seen)
            self.run.cursor_date = chunk_end
            if backfill is None:  # first sync: the history starts where this window starts
                backfill = self.run.backfill_date = chunk_start
            self.session.commit()

    def history(self, backfill: date, target: date, chunk_days: int) -> None:
        """Backfill with what is left of the request limit: newest chunk first."""
        while backfill > target:
            chunk_end = backfill - timedelta(days=1)
            chunk_start = max(chunk_end - timedelta(days=chunk_days - 1), target)
            self.chunk(chunk_start, chunk_end)
            backfill = self.run.backfill_date = chunk_start
            self.session.commit()

    def list_raw(self, start: date, end: date) -> list[dict[str, Any]]:
        return self.paced(
            self.gateway.get_activities_by_date, start.isoformat(), end.isoformat(), None, "asc"
        )

    def chunk(self, start: date, end: date) -> set[int]:
        """Sync one window; returns the Garmin ids seen in it."""
        raw_list = self.list_raw(start, end)
        for raw in sorted(raw_list, key=lambda a: str(a.get("startTimeLocal", ""))):
            if raw.get("activityId") is None or not raw.get("startTimeLocal"):
                continue
            self.activity(raw)
        self.vo2max(start, end)
        return _ids(raw_list)

    def remove_deleted(self, start: date, end: date, seen: set[int]) -> None:
        stored = self.session.scalars(
            select(Activity).where(
                Activity.user_id == self.user.id,
                Activity.start_time_local >= datetime.combine(start, dt_time.min),
                Activity.start_time_local < datetime.combine(end + timedelta(days=1), dt_time.min),
            )
        ).all()
        missing = [a for a in stored if a.garmin_activity_id not in seen]
        if not missing:
            return
        if len(missing) > MAX_DELETED_PER_RUN:
            log.warning("user_id=%s: %s activities missing, kept", self.user.id, len(missing))
            return
        # One day wider: an activity moved to a neighbouring day is not a deleted one.
        days = [a.start_time_local.date() for a in missing]
        still_there = _ids(
            self.list_raw(min(days) - timedelta(days=1), max(days) + timedelta(days=1))
        )
        for activity in missing:
            if activity.garmin_activity_id not in still_there:
                self.session.delete(activity)
                self.run.activities_updated += 1
        self.session.commit()

    def activity(self, raw: dict[str, Any]) -> None:
        garmin_id = int(raw["activityId"])
        activity = self.session.scalars(
            select(Activity).where(
                Activity.user_id == self.user.id, Activity.garmin_activity_id == garmin_id
            )
        ).one_or_none()
        if activity is None:
            activity = Activity(user_id=self.user.id, garmin_activity_id=garmin_id)
            self.session.add(activity)
            self.run.activities_new += 1
            edited = False
        else:
            # Every stored column is derived from the trimmed summary, so this is a real edit.
            edited = activity.summary_json != trimmed_summary(raw)
            self.run.activities_updated += edited
        _apply_summary(activity, raw, self.tz)
        if activity.details is None or edited:
            self.refresh_details(activity)
        self.session.commit()  # one transaction per activity

    def refresh_details(self, activity: Activity) -> None:
        """Fetch details; keeps the stored ones if they are good and the fetch failed."""
        self.fetched.add(activity.garmin_activity_id)
        new = self.details(activity.garmin_activity_id, activity.kind)
        old = activity.details
        if old is None:
            activity.details = new
            return
        old.fetched_at = utcnow()
        if new.fetch_failed:
            return
        for field in DETAIL_FIELDS:
            setattr(old, field, getattr(new, field))
        old.fetch_failed = False

    def recheck(self, since: date) -> None:
        """Details again for recent activities, then for a few older failed ones."""
        mine = select(Activity).join(ActivityDetails).where(Activity.user_id == self.user.id)
        newest_first = Activity.start_time_utc.desc()
        recent_from = datetime.combine(since, dt_time.min)
        recent = self.session.scalars(
            mine.where(Activity.start_time_local >= recent_from).order_by(newest_first)
        ).all()
        failed = self.session.scalars(
            mine.where(
                Activity.start_time_local < recent_from,
                ActivityDetails.fetch_failed.is_(True),
                ActivityDetails.fetched_at < utcnow() - FAILED_RETRY_AFTER,
            )
            .order_by(newest_first)
            .limit(FAILED_RETRY_PER_RUN)
        ).all()
        for activity in [*recent, *failed]:
            if activity.garmin_activity_id not in self.fetched:
                self.refresh_details(activity)
                self.session.commit()

    def details(self, garmin_id: int, kind: ActivityKind) -> ActivityDetails:
        """Details of one activity. An error here (404, 5xx, bad data) only marks these
        details as failed; 429, rejected tokens and the request limit stop the sync."""
        extra = kind in (ActivityKind.STRENGTH, ActivityKind.CLIMBING)
        self.paced.reserve(3 if extra else 2)
        try:
            laps = self.paced(self.gateway.get_activity_splits, garmin_id)
            zones = self.paced(self.gateway.get_activity_hr_in_timezones, garmin_id)
            sets = typed = None
            if kind == ActivityKind.STRENGTH:
                sets = self.paced(self.gateway.get_activity_exercise_sets, garmin_id)
            if kind == ActivityKind.CLIMBING:
                typed = self.paced(self.gateway.get_activity_typed_splits, garmin_id)
        except (GarminRateLimited, GarminAuthError, RequestLimitReached):
            raise
        except Exception as e:
            log.warning("details of one activity failed: %s", type(e).__name__)
            return ActivityDetails(user_id=self.user.id, fetch_failed=True)
        return ActivityDetails(
            user_id=self.user.id,
            laps_json=scrub(laps),
            hr_zones_json=scrub(zones),
            exercise_sets_json=scrub(sets),
            typed_splits_json=scrub(typed) if typed is not None else None,
            fetch_failed=False,
        )

    def climbing_backfill(self) -> None:
        """Typed splits for climbing sessions synced before they were fetched (a few per
        run). A failed fetch stores {} so the same activity is not retried for ever."""
        rows = self.session.scalars(
            select(ActivityDetails)
            .join(Activity)
            .where(
                Activity.user_id == self.user.id,
                Activity.kind == ActivityKind.CLIMBING,
                ActivityDetails.fetch_failed.is_(False),
                ActivityDetails.typed_splits_json.is_(None),
            )
            .order_by(Activity.start_time_utc.desc())
            .limit(CLIMBING_BACKFILL_PER_RUN)
        ).all()
        for details in rows:
            self.paced.reserve(1)
            try:
                typed = self.paced(
                    self.gateway.get_activity_typed_splits, details.activity.garmin_activity_id
                )
            except (GarminRateLimited, GarminAuthError, RequestLimitReached):
                raise
            except Exception as e:
                log.warning("typed splits of one activity failed: %s", type(e).__name__)
                typed = {}
            details.typed_splits_json = scrub(typed) if typed is not None else {}
            self.session.commit()

    def hr_zones(self) -> None:
        """Copy of the user's Garmin heart rate zones (1 request per run). Other errors
        than 429/login only skip it: the zones are not worth failing the sync for."""
        try:
            raw = self.paced(self.gateway.get_heart_rate_zones)
        except (GarminRateLimited, GarminAuthError, RequestLimitReached):
            raise
        except Exception as e:
            log.warning("hr zones skipped user_id=%s: %s", self.user.id, type(e).__name__)
            return
        if raw:
            hr_zones.store(self.session, self.user.id, raw)
            self.session.commit()

    def vo2max(self, start: date, end: date) -> None:
        data = self.paced(self.gateway.get_max_metrics_range, start.isoformat(), end.isoformat())
        entries = data if isinstance(data, list) else data.get("metrics", [])
        for entry in entries:
            for field, sport in VO2MAX_SPORTS.items():
                metric = entry.get(field) if isinstance(entry, dict) else None
                if not isinstance(metric, dict):
                    continue
                value = metric.get("vo2MaxPreciseValue") or metric.get("vo2MaxValue")
                day = metric.get("calendarDate")
                if not isinstance(value, int | float) or not day:
                    continue
                self._upsert_vo2max(date.fromisoformat(str(day)[:10]), sport, float(value))

    def _upsert_vo2max(self, day: date, sport: str, value: float) -> None:
        row = self.session.scalars(
            select(Vo2Max).where(
                Vo2Max.user_id == self.user.id, Vo2Max.date == day, Vo2Max.sport == sport
            )
        ).one_or_none()
        if row is None:
            self.session.add(Vo2Max(user_id=self.user.id, date=day, sport=sport, value=value))
        else:
            row.value = value
        self.vo2max_points += 1


def _finish(session: Session, run: SyncRun, status: SyncStatus, error: str | None) -> SyncResult:
    run.status = status
    run.error = error
    run.finished_at = utcnow()
    session.commit()
    log.info("sync user_id=%s status=%s new=%s", run.user_id, status, run.activities_new)
    return SyncResult(status, run.activities_new, run.activities_updated, error=error)


def sync_user(
    session: Session,
    user: User,
    gateway: GarminGateway,
    *,
    key: str,
    options: SyncOptions | None = None,
    now: datetime | None = None,
    sleep: Callable[[float], None] = time.sleep,
    lock_dir: Path | None = None,
) -> SyncResult:
    """Sync one user under the inter-process sync lock (`lock_dir`, by default the
    database's directory, i.e. the data dir). Raises SyncBusy at once if another sync
    holds it. Never raises for Garmin/network errors: the outcome is in the result and in
    `sync_runs`. Process interruption leaves the run as `running` with its cursor."""
    if lock_dir is None:
        lock_dir = Path(str(session.get_bind().engine.url.database)).parent
    with sync_lock(lock_dir):
        return _sync_user_locked(session, user, gateway, key, options, now, sleep)


def _sync_user_locked(
    session: Session,
    user: User,
    gateway: GarminGateway,
    key: str,
    options: SyncOptions | None,
    now: datetime | None,
    sleep: Callable[[float], None],
) -> SyncResult:
    options = options or SyncOptions()
    now = (now or utcnow()).astimezone(UTC)  # SQLite keeps no offset: store UTC only
    today = now.astimezone(ZoneInfo(options.timezone)).date()

    # Under the lock, a run left `running` was interrupted (process stopped); its cursor
    # keeps the progress.
    session.execute(
        update(SyncRun)
        .where(SyncRun.user_id == user.id, SyncRun.status == SyncStatus.RUNNING)
        .values(status=SyncStatus.FAILED, error="Przerwany (np. uśpienie lub restart)")
    )
    cursor, backfill = last_cursors(session, user)
    run = SyncRun(user_id=user.id, started_at=now, status=SyncStatus.RUNNING)
    session.add(run)
    session.commit()

    creds = user.garmin_credentials
    if (until := accounts.rate_limit_cooldown_until(user, now)) is not None:
        return _finish(
            session,
            run,
            SyncStatus.SKIPPED_RATE_LIMITED,
            f"Pauza po HTTP 429 do {until:%Y-%m-%d %H:%M} UTC",
        )
    if creds is None or creds.encrypted_tokens is None:
        return _finish(session, run, SyncStatus.FAILED, "Brak tokenów Garmina: garmin-login")
    if creds.status == GarminStatus.NEEDS_LOGIN:
        return _finish(session, run, SyncStatus.FAILED, "Tokeny odrzucone: garmin-login")

    if cursor is None or backfill is None:
        start, backfill = today - timedelta(days=options.chunk_days - 1), None
    else:
        start = min(cursor, today) - timedelta(days=options.overlap_days)
    history_target = today - timedelta(days=options.history_days)
    paced = _Paced(options.request_delay_s, sleep, options.max_requests)
    job = _UserSync(session, user, gateway, run, options, paced)
    resumed = limit_reached = False
    status, error = SyncStatus.OK, None
    try:
        paced(gateway.resume, decrypt(creds.encrypted_tokens, key))
        resumed = True
        job.forward(start, today, options.chunk_days, backfill)
        job.hr_zones()
        backfill = run.backfill_date or backfill
        if backfill is not None:
            job.history(backfill, history_target, options.chunk_days)
        job.climbing_backfill()
        job.recheck(today - timedelta(days=options.overlap_days))
    except RequestLimitReached:
        session.rollback()
        limit_reached = True
        status = SyncStatus.PARTIAL
        error = f"Limit {options.max_requests} zapytań na przebieg: reszta przy następnym syncu"
    except GarminRateLimited:
        session.rollback()
        accounts.mark_rate_limited(session, user)
        status, error = SyncStatus.FAILED, "HTTP 429 od Garmina: sync przerwany, pauza 24 h"
    except GarminAuthError:
        session.rollback()
        accounts.mark_needs_login(session, user)
        status, error = SyncStatus.FAILED, "Tokeny odrzucone przez Garmina: garmin-login"
    except Exception as e:
        session.rollback()
        log.warning("sync user_id=%s failed: %s", user.id, type(e).__name__)
        status, error = SyncStatus.FAILED, f"Błąd: {type(e).__name__}"[:200]
    finally:
        session.rollback()  # drop a half-done activity if the process is being stopped
        if resumed:
            try:
                accounts.store_session_tokens(session, user, gateway.dumps(), key)
            except Exception as e:  # never lose the run status because of this
                session.rollback()
                log.warning("saving Garmin tokens failed: %s", type(e).__name__)

    run.request_limit_reached = limit_reached
    if status == SyncStatus.OK and creds.status != GarminStatus.OK:
        creds.status = GarminStatus.OK
    progressed = (
        run.activities_new
        or run.activities_updated
        or run.cursor_date is not None
        or run.backfill_date is not None
    )
    if status == SyncStatus.FAILED and progressed:
        status = SyncStatus.PARTIAL
    result = _finish(session, run, status, error)
    result.vo2max_points = job.vo2max_points
    return result
