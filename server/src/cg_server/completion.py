"""Plan versus done: which activity carried out a scheduled workout, and how close it was.

Nothing is stored: the match is computed from `scheduled_workouts` and `activities` at every
read, so late syncs, edits and deletions in Garmin are always reflected.

Matching (each activity fits at most one entry), strongest evidence first:
1. the activity has the workout's name ("CG ...", started from the watch) on the same day;
2. the same name up to NAME_DAYS days away (done earlier or later than planned);
3. the same sport on the same day (e.g. "Bouldering", or a run started without the workout);
4. the same sport on the next day, with a similar volume.
Without a match an entry is `waiting` until a successful sync finishes after its day, then
`moved` if around that day (not when the weeks were planned) the same workout was planned
again for one of the next NAME_DAYS days, else `missed`.

Volume: planned time against the activity's time (steps by distance count at the target
pace or, without one, at the pace actually run), for strength the number of sets. Outside
the tolerance the entry is `changed` instead of `done`. Targets (pace, heart rate) never
change the status; they are compared next to it, per group of steps with the same target,
from the laps the watch saves at every step boundary.
"""

from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from datetime import UTC, date, datetime, time, timedelta
from enum import StrEnum
from typing import Any
from zoneinfo import ZoneInfo

from sqlalchemy import select
from sqlalchemy.orm import Session, selectinload

from cg_server import progress, queries
from cg_server import workout_definition as wd
from cg_server.models import (
    Activity,
    ActivityKind,
    ScheduledWorkout,
    ScheduleStatus,
    User,
    WorkoutSport,
)
from cg_server.workout_garmin import GARMIN_NAME_PREFIX

NAME_DAYS = 3
# Garmin cuts activity names (seen live: 32 characters).
CUT_NAME_CHARS = 30
# Entries this far around the asked range take part in the matching, so the answer for a day
# does not depend on the range it was asked with.
MARGIN = timedelta(days=2 * NAME_DAYS)
MIN_VOLUME, MAX_VOLUME = 0.8, 1.25
PACE_TOLERANCE_S = 3
HR_TOLERANCE_BPM = 2
# A step boundary in the laps may be off by a few seconds (or percent, for distances).
STEP_TOLERANCE_S = 5.0
STEP_TOLERANCE = 0.03

KINDS = {
    WorkoutSport.RUNNING: ActivityKind.RUNNING,
    WorkoutSport.STRENGTH: ActivityKind.STRENGTH,
    WorkoutSport.OTHER: ActivityKind.OTHER,
    WorkoutSport.BOULDERING: ActivityKind.CLIMBING,
    WorkoutSport.CYCLING: ActivityKind.CYCLING,
    WorkoutSport.SWIMMING: ActivityKind.SWIMMING,
}
MATCHABLE = (ScheduleStatus.PENDING, ScheduleStatus.SENT, ScheduleStatus.FAILED)


class CompletionStatus(StrEnum):
    DONE = "done"
    CHANGED = "changed"  # done, but clearly shorter or longer than planned
    MOVED = "moved"  # not done; the same workout was planned again a few days later
    MISSED = "missed"
    WAITING = "waiting"  # the day is over, but no sync with Garmin since then


class Verdict(StrEnum):
    OK = "ok"
    FASTER = "faster"
    SLOWER = "slower"
    HIGHER = "higher"
    LOWER = "lower"


@dataclass(frozen=True)
class TargetResult:
    """Steps sharing one target. Pace in seconds per km (`low` = fastest), HR in bpm."""

    kind: str  # "pace" | "hr"
    low: int | None
    high: int | None
    actual: int
    verdict: Verdict
    steps_planned: int
    steps_done: int
    # Pace of the same steps, for HR targets.
    pace_s_per_km: int | None = None


@dataclass(frozen=True)
class Completion:
    status: CompletionStatus
    activity: Activity | None = None
    planned_duration_s: int | None = None
    sets_planned: int | None = None
    sets_done: int | None = None
    targets: list[TargetResult] = field(default_factory=list)


# --- matching -----------------------------------------------------------------------------


def _norm(name: str) -> str:
    return " ".join(name.casefold().split())


def _same_name(item: ScheduledWorkout, activity: Activity) -> bool:
    expected = _norm(GARMIN_NAME_PREFIX + item.workout.name)
    actual = _norm(activity.name or "")
    return actual == expected or (len(actual) >= CUT_NAME_CHARS and expected.startswith(actual))


def _day(activity: Activity) -> date:
    return activity.start_time_local.date()


def _match(
    items: Sequence[ScheduledWorkout], activities: Sequence[Activity], today: date
) -> dict[int, Activity]:
    """Scheduled entry id -> its activity."""
    result: dict[int, Activity] = {}
    used: set[int] = set()

    def take(score: Callable[[ScheduledWorkout, Activity], tuple[float, ...] | None]) -> None:
        """Pairs with a score, best (lowest) first."""
        pairs = [
            (points, item.id, activity.id, activity)
            for item in items
            if item.id not in result
            for activity in activities
            if activity.id not in used and (points := score(item, activity)) is not None
        ]
        for _, item_id, activity_id, activity in sorted(pairs, key=lambda p: p[:3]):
            if item_id not in result and activity_id not in used:
                result[item_id] = activity
                used.add(activity_id)

    def named(item: ScheduledWorkout, activity: Activity) -> tuple[float, ...] | None:
        late = (_day(activity) - item.date).days
        if abs(late) > NAME_DAYS or not _same_name(item, activity):
            return None
        return (abs(late), late < 0)  # nearest day; on a tie done late rather than early

    def off_plan(item: ScheduledWorkout, activity: Activity) -> float | None:
        """How far the volume is from the plan (0 = as planned); None = cannot tell."""
        ratio = _volume_ratio(wd.parse_definition(item.workout.definition_json), activity)
        return abs(ratio - 1) if ratio is not None else None

    def similar(item: ScheduledWorkout, activity: Activity) -> bool:
        ratio = _volume_ratio(wd.parse_definition(item.workout.definition_json), activity)
        return ratio is not None and MIN_VOLUME <= ratio <= MAX_VOLUME

    def same_day(item: ScheduledWorkout, activity: Activity) -> tuple[float, ...] | None:
        if _day(activity) != item.date or activity.kind != KINDS[item.workout.sport]:
            return None
        if queries.as_utc(activity.start_time_utc) < queries.as_utc(item.created_at):
            return None  # planned after this activity, so it is another session
        compared = KINDS[item.workout.sport] not in (ActivityKind.CLIMBING, ActivityKind.OTHER)
        # Today the planned session may still come: only a close match counts.
        if item.date == today and compared and not similar(item, activity):
            return None
        off = off_plan(item, activity)
        return (off if off is not None else 1.0,)

    def next_day(item: ScheduledWorkout, activity: Activity) -> tuple[float, ...] | None:
        if (_day(activity) - item.date).days != 1:
            return None
        if activity.kind != KINDS[item.workout.sport] or not similar(item, activity):
            return None
        return (off_plan(item, activity) or 0.0,)

    take(named)
    take(same_day)
    take(next_day)
    return result


def _moved(item: ScheduledWorkout, items: Sequence[ScheduledWorkout], tz: ZoneInfo) -> bool:
    return any(
        other.workout_id == item.workout_id
        and 0 < (other.date - item.date).days <= NAME_DAYS
        and queries.local_date(other.created_at, tz) >= item.date - timedelta(days=1)
        for other in items
    )


# --- volume -------------------------------------------------------------------------------


def _flat(steps: Any) -> list[Any]:
    """Steps in the order they are done, repeats expanded."""
    flat: list[Any] = []
    for step in steps:
        flat += step.steps * step.times if step.type == "repeat" else [step]
    return flat


def _metres(step: Any) -> float | None:
    if isinstance(step, wd.SwimStep):
        return step.distance_m
    return step.distance_km * 1000 if step.distance_km is not None else None


def _planned_duration(definition: wd.AnyDefinition, activity: Activity) -> tuple[float, bool]:
    """(planned seconds, is it open-ended). A step until the lap button has no length."""
    if isinstance(definition, wd.OtherDefinition):
        return (definition.minutes or 0) * 60.0, True
    if isinstance(definition, wd.StrengthDefinition):
        return 0.0, True
    speed = activity.avg_speed_mps
    if not speed and activity.distance_m and activity.duration_s:
        speed = activity.distance_m / activity.duration_s
    total, is_open = 0.0, False
    for step in _flat(definition.steps):
        metres = _metres(step)
        target = getattr(step, "target", None)
        if step.seconds is not None:
            total += step.seconds
        elif metres is not None and isinstance(target, wd.PaceTarget):
            total += metres / 1000 * (target.fastest_s + target.slowest_s) / 2
        elif metres is not None and speed:
            total += metres / speed
        else:
            is_open = True
    return total, is_open


def _volume_ratio(definition: wd.AnyDefinition, activity: Activity) -> float | None:
    """Done / planned time; None when it cannot be compared. An open-ended plan is a minimum,
    so more than planned counts as 1."""
    if isinstance(definition, wd.OtherDefinition | wd.StrengthDefinition):
        return None
    planned, is_open = _planned_duration(definition, activity)
    if not planned or not activity.duration_s:
        return None
    ratio = activity.duration_s / planned
    return min(ratio, 1.0) if is_open else ratio


# --- targets ------------------------------------------------------------------------------


def _step_laps(steps: list[Any], laps: list[queries.Lap]) -> list[list[queries.Lap]] | None:
    """Laps of every step. The watch starts a lap at each step (and auto laps in between);
    None when the laps do not follow the steps (e.g. a run without the workout)."""
    result: list[list[queries.Lap]] = []
    at = 0
    for number, step in enumerate(steps):
        metres = _metres(step)
        goal = step.seconds if step.seconds is not None else metres
        tolerance = max(STEP_TOLERANCE_S, (goal or 0) * STEP_TOLERANCE)
        taken: list[queries.Lap] = []
        done = 0.0
        while at < len(laps):
            lap = laps[at]
            # Ended early, or an open step: the next step has another intensity.
            if taken and lap.intensity != taken[-1].intensity:
                break
            if goal is None and number + 1 < len(steps) and taken and lap.intensity is None:
                return None
            amount = (lap.duration_s if step.seconds is not None else lap.distance_m) or 0
            if goal is not None and done + amount > goal + tolerance:
                return None
            taken.append(lap)
            done += amount
            at += 1
            if goal is not None and done >= goal - tolerance:
                break
        result.append(taken)
    return result


def _hr_range(target: Any, zones: list[queries.HrZone]) -> tuple[int | None, int | None]:
    if isinstance(target, wd.HrRangeTarget):
        return target.from_, target.to
    low = {z.zone: z.low_bpm for z in zones}
    above = low.get(target.zone + 1)
    return low.get(target.zone), above - 1 if above is not None else None


def _verdict(
    actual: int, low: int | None, high: int | None, tolerance: int, under: Verdict, over: Verdict
) -> Verdict:
    if low is not None and actual < low - tolerance:
        return under
    if high is not None and actual > high + tolerance:
        return over
    return Verdict.OK


def _result(
    target: Any,
    *,
    pace: float | None,
    hr: float | None,
    zones: list[queries.HrZone],
    planned: int,
    done: int,
) -> TargetResult | None:
    if isinstance(target, wd.PaceTarget):
        if pace is None:
            return None
        low, high, actual = target.fastest_s, target.slowest_s, round(pace)
        verdict = _verdict(actual, low, high, PACE_TOLERANCE_S, Verdict.FASTER, Verdict.SLOWER)
        return TargetResult("pace", low, high, actual, verdict, planned, done)
    hr_low, hr_high = _hr_range(target, zones)
    if hr is None or (hr_low is None and hr_high is None):
        return None
    actual = round(hr)
    verdict = _verdict(actual, hr_low, hr_high, HR_TOLERANCE_BPM, Verdict.LOWER, Verdict.HIGHER)
    return TargetResult(
        "hr", hr_low, hr_high, actual, verdict, planned, done, round(pace) if pace else None
    )


def _targets(definition: wd.AnyDefinition, activity: Activity) -> list[TargetResult]:
    if not isinstance(definition, wd.RunningDefinition | wd.CyclingDefinition):
        return []
    steps = _flat(definition.steps)

    def compared(step: Any) -> bool:
        return isinstance(step.target, wd.PaceTarget | wd.HrZoneTarget | wd.HrRangeTarget)

    # The work steps matter; a workout without targets there is judged by its other steps.
    chosen = [i for i, s in enumerate(steps) if compared(s) and s.type == "interval"]
    chosen = chosen or [i for i, s in enumerate(steps) if compared(s)]
    groups: dict[Any, list[int]] = {}
    for i in chosen:
        groups.setdefault(steps[i].target, []).append(i)
    details = queries.parse_details(activity)
    running = activity.kind == ActivityKind.RUNNING
    step_laps = _step_laps(steps, details.laps)
    results: list[TargetResult | None] = []
    if step_laps is not None and any(step_laps[i] for i in chosen):
        scale = progress.lap_scale(activity, details.laps)
        for target, indexes in groups.items():
            laps = [lap for i in indexes for lap in step_laps[i]]
            seconds = sum(lap.duration_s or 0 for lap in laps)
            metres = sum(lap.distance_m or 0 for lap in laps) * scale
            results.append(
                _result(
                    target,
                    pace=seconds / metres * 1000 if running and metres else None,
                    hr=progress.weighted([(lap.avg_hr, lap.duration_s or 0) for lap in laps]),
                    zones=details.hr_zones,
                    planned=len(indexes),
                    done=sum(1 for i in indexes if step_laps[i]),
                )
            )
    elif len(groups) == 1:
        # Laps unknown or not from this workout: one target can still be compared as a whole.
        ((target, indexes),) = groups.items()
        point = progress.run_point(activity)
        results.append(
            _result(
                target,
                pace=point.pace_s_per_km if running else None,
                hr=point.avg_hr,
                zones=details.hr_zones,
                planned=len(indexes),
                done=len(indexes),
            )
        )
    return [r for r in results if r is not None]


# --- result -------------------------------------------------------------------------------


def _compare(item: ScheduledWorkout, activity: Activity) -> Completion:
    definition = wd.parse_definition(item.workout.definition_json)
    planned, is_open = _planned_duration(definition, activity)
    ratio = _volume_ratio(definition, activity)
    sets_planned = sets_done = None
    if isinstance(definition, wd.StrengthDefinition):
        sets = queries.parse_details(activity).exercise_sets
        done = sum(1 for s in sets if (s.set_type or "ACTIVE").upper() == "ACTIVE")
        if done:  # without sets from the watch there is nothing to compare
            sets_planned, sets_done = sum(e.sets for e in definition.exercises), done
            ratio = min(done / sets_planned, 1.0)  # extra (warm-up) sets are fine
    changed = ratio is not None and not MIN_VOLUME <= ratio <= MAX_VOLUME
    has_length = not is_open or isinstance(definition, wd.OtherDefinition)
    return Completion(
        status=CompletionStatus.CHANGED if changed else CompletionStatus.DONE,
        activity=activity,
        planned_duration_s=round(planned) if planned and has_length else None,
        sets_planned=sets_planned,
        sets_done=sets_done,
        targets=_targets(definition, activity),
    )


def completions(
    session: Session, user: User, start: date, end: date, *, now: datetime, tz: ZoneInfo
) -> dict[int, Completion]:
    """Scheduled entry id -> what came of it, for entries on days [start, end]. Entries still
    ahead (or never sent and not done) are left out."""
    today = now.astimezone(tz).date()
    first, last = start - MARGIN, end + MARGIN
    items = list(
        session.scalars(
            select(ScheduledWorkout)
            .where(
                ScheduledWorkout.user_id == user.id,
                ScheduledWorkout.date >= first,
                ScheduledWorkout.date <= min(last, today + MARGIN),
                ScheduledWorkout.status.in_(MATCHABLE),
            )
            .options(selectinload(ScheduledWorkout.workout))
            .order_by(ScheduledWorkout.date, ScheduledWorkout.id)
        )
    )
    if not items:
        return {}
    reach = timedelta(days=NAME_DAYS)
    activities = queries.list_activities(
        session, user_id=user.id, start=first - reach, end=last + reach, tz=tz
    )
    matched = _match(items, activities, today)
    synced = queries.sync_status(session, user_id=user.id, tz=tz).last_success_at
    result: dict[int, Completion] = {}
    for item in items:
        if not start <= item.date <= end:
            continue
        if activity := matched.get(item.id):
            result[item.id] = _compare(item, activity)
        elif item.date < today and item.status == ScheduleStatus.SENT:
            day_over = datetime.combine(item.date + timedelta(days=1), time.min, tz)
            if synced is None or synced < day_over.astimezone(UTC):
                status = CompletionStatus.WAITING
            elif _moved(item, items, tz):
                status = CompletionStatus.MOVED
            else:
                status = CompletionStatus.MISSED
            result[item.id] = Completion(status)
    return result
