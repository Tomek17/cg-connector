"""Plan versus done: matching scheduled workouts to activities and comparing them."""

import json
import uuid
from collections.abc import Iterator
from datetime import UTC, date, datetime, timedelta
from typing import Any
from zoneinfo import ZoneInfo

import pytest
from sqlalchemy.orm import Session

from cg_server.completion import Completion, completions
from cg_server.config import Settings
from cg_server.db import open_db
from cg_server.models import (
    ActivityDetails,
    ActivityKind,
    ScheduledWorkout,
    ScheduleStatus,
    SyncStatus,
    User,
    Workout,
    WorkoutOrigin,
)
from cg_server.users import add_user
from cg_server.workout_definition import parse_definition, to_json
from cg_server.workout_views import scheduled_out
from tests.seed import add_activity, add_sync

WARSAW = ZoneInfo("Europe/Warsaw")
MONDAY = date(2026, 12, 7)
NOW = datetime(2026, 12, 20, 12, tzinfo=WARSAW)
PACE = {"type": "pace", "from": "6:50", "to": "6:10"}


def easy(minutes: int = 50, name: str = "Spokojnie", **target: Any) -> dict[str, Any]:
    return {
        "sport": "running",
        "name": name,
        "steps": [{"type": "interval", "seconds": minutes * 60, **target}],
    }


INTERVALS = {
    "sport": "running",
    "name": "3x1km",
    "steps": [
        {"type": "warmup", "seconds": 600, "target": {"type": "hr_zone", "zone": 2}},
        {
            "type": "repeat",
            "times": 3,
            "steps": [
                {
                    "type": "interval",
                    "distance_km": 1,
                    "target": {"type": "pace", "from": "4:40", "to": "4:30"},
                },
                {"type": "recovery", "seconds": 120},
            ],
        },
        {"type": "cooldown", "lap_button": True},
    ],
}
STRENGTH = {
    "sport": "strength",
    "name": "FBW A",
    "exercises": [{"exercise": "Barbell Back Squat", "sets": 2, "reps": 5}],
}
BOULDERING = {"sport": "bouldering", "name": "Ścianka", "minutes": 90}


@pytest.fixture
def session(settings: Settings) -> Iterator[Session]:
    with open_db(settings)() as session:
        yield session


@pytest.fixture
def user(session: Session) -> User:
    user = add_user(session, "tomek")
    add_sync(session, user, NOW.astimezone(UTC) - timedelta(hours=4))
    return user


def plan(
    session: Session,
    user: User,
    definition: dict[str, Any],
    day: date,
    status: ScheduleStatus = ScheduleStatus.SENT,
    created: datetime = datetime(2026, 12, 1, tzinfo=UTC),
) -> ScheduledWorkout:
    parsed = parse_definition(definition)
    workout = Workout(
        user_id=user.id,
        client_id=str(uuid.uuid4()),
        name=parsed.name,
        sport=parsed.sport,
        definition_json=to_json(parsed),
        created_by=WorkoutOrigin.MCP,
    )
    session.add(workout)
    session.flush()
    item = ScheduledWorkout(
        user_id=user.id, workout_id=workout.id, date=day, status=status, created_at=created
    )
    session.add(item)
    session.flush()
    return item


def at(day: date, hour: int = 18) -> datetime:
    return datetime(day.year, day.month, day.day, hour)


def result(
    session: Session, user: User, item: ScheduledWorkout, now: datetime = NOW
) -> Completion | None:
    return completions(session, user, item.date, item.date, now=now, tz=WARSAW).get(item.id)


def lap(kind: str | None, seconds: float, metres: float, hr: float = 150) -> dict[str, Any]:
    return {
        "duration": seconds,
        "distance": metres,
        "averageHR": hr,
        "averageSpeed": metres / seconds,
        **({"intensityType": kind} if kind else {}),
    }


def laps(session: Session, user: User, activity: Any, items: list[dict[str, Any]]) -> None:
    activity.details = ActivityDetails(
        user_id=user.id,
        laps_json={"lapDTOs": items},
        hr_zones_json=[
            {"zoneNumber": z, "secsInZone": 60, "zoneLowBoundary": 90 + 20 * z} for z in range(1, 6)
        ],
        fetch_failed=False,
    )
    session.flush()


def test_done_by_name_on_the_day(session: Session, user: User) -> None:
    item = plan(session, user, easy(target=PACE), MONDAY)
    add_activity(session, user, 1, at(MONDAY, 9), name="Bieg", duration_s=2900)
    add_activity(
        session, user, 2, at(MONDAY), name="CG Spokojnie", duration_s=2950, avg_pace_s_per_km=380
    )
    done = result(session, user, item)
    assert done is not None and done.activity is not None
    assert (done.status, done.activity.garmin_activity_id) == ("done", 2)
    (target,) = done.targets
    assert (target.kind, target.low, target.high) == ("pace", 370, 410)
    assert (target.actual, target.verdict) == (380, "ok")


def test_name_cut_by_garmin_and_done_a_day_early(session: Session, user: User) -> None:
    item = plan(session, user, easy(name="Spokojnie 30' + 6x20s przebieżki (HR)"), MONDAY)
    early = MONDAY - timedelta(days=1)
    add_activity(session, user, 1, at(early), name="CG Spokojnie 30' + 6x20s przebie")
    done = result(session, user, item)
    assert done is not None and done.activity is not None and done.status == "done"
    assert scheduled_out(item, done).completion.activity_date == early  # type: ignore[union-attr]


def test_weekly_workout_takes_the_activity_of_its_own_day(session: Session, user: User) -> None:
    first = plan(session, user, STRENGTH, MONDAY)
    second = plan(session, user, STRENGTH, MONDAY + timedelta(days=1))
    add_activity(
        session, user, 1, at(second.date), ActivityKind.STRENGTH, name="CG FBW A", details=True
    )
    assert result(session, user, first).status == "missed"  # type: ignore[union-attr]
    done = result(session, user, second)
    assert done is not None and done.status == "done"
    assert (done.sets_done, done.sets_planned) == (2, 2)


def test_same_sport_without_the_workout(session: Session, user: User) -> None:
    climb = plan(session, user, BOULDERING, MONDAY)
    add_activity(session, user, 1, at(MONDAY), ActivityKind.CLIMBING, name="Bouldering")
    assert result(session, user, climb).status == "done"  # type: ignore[union-attr]
    # Next day: only with a similar volume.
    run = plan(session, user, easy(50), MONDAY + timedelta(days=2))
    late = run.date + timedelta(days=1)
    short = add_activity(session, user, 2, at(late), name="Bieżnia", duration_s=1200)
    assert result(session, user, run).status == "missed"  # type: ignore[union-attr]
    short.duration_s = 2900
    session.flush()
    assert result(session, user, run).status == "done"  # type: ignore[union-attr]


def test_shorter_is_changed(session: Session, user: User) -> None:
    item = plan(session, user, easy(50), MONDAY)
    add_activity(session, user, 1, at(MONDAY), name="CG Spokojnie", duration_s=1500)
    done = result(session, user, item)
    assert done is not None
    assert (done.status, done.planned_duration_s) == ("changed", 3000)
    lift = plan(
        session,
        user,
        {**STRENGTH, "exercises": [{"exercise": "Barbell Back Squat", "sets": 5, "reps": 5}]},
        MONDAY,
    )
    add_activity(session, user, 2, at(MONDAY), ActivityKind.STRENGTH, name="CG FBW A", details=True)
    done = result(session, user, lift)
    assert done is not None
    assert (done.status, done.sets_done, done.sets_planned) == ("changed", 2, 5)


def test_planned_again_is_moved(session: Session, user: User) -> None:
    def again(first: ScheduledWorkout, days: int, created: datetime) -> None:
        session.add(
            ScheduledWorkout(
                user_id=user.id,
                workout_id=first.workout_id,
                date=first.date + timedelta(days=days),
                status=ScheduleStatus.SENT,
                created_at=created,
            )
        )
        session.flush()

    batch = plan(session, user, STRENGTH, MONDAY)
    again(batch, 2, datetime(2026, 12, 1, tzinfo=UTC))
    assert result(session, user, batch).status == "missed"  # type: ignore[union-attr]
    moved = plan(session, user, easy(), MONDAY)
    again(moved, 2, datetime(2026, 12, 7, 20, tzinfo=UTC))
    assert result(session, user, moved).status == "moved"  # type: ignore[union-attr]


def test_missed_only_after_a_later_sync(session: Session, user: User) -> None:
    item = plan(session, user, easy(), NOW.date() - timedelta(days=1))
    assert result(session, user, item).status == "missed"  # type: ignore[union-attr]
    other = add_user(session, "brat")
    late = plan(session, other, easy(), item.date)
    add_sync(session, other, datetime.combine(item.date, datetime.min.time(), UTC))
    add_sync(session, other, NOW.astimezone(UTC), SyncStatus.FAILED)
    assert result(session, other, late).status == "waiting"  # type: ignore[union-attr]


def test_nothing_for_plans_ahead_or_never_sent(session: Session, user: User) -> None:
    today = NOW.date()
    ahead = plan(session, user, easy(), today)
    failed = plan(session, user, easy(), MONDAY, ScheduleStatus.FAILED)
    # A short run in the morning does not use up today's plan.
    add_activity(session, user, 1, at(today, 8), name="Bieg", duration_s=900)
    assert result(session, user, ahead) is None
    assert result(session, user, failed) is None


def test_activity_before_the_plan_was_made_is_another_session(session: Session, user: User) -> None:
    created = datetime(2026, 12, 7, 12, tzinfo=UTC)
    item = plan(session, user, easy(), MONDAY, created=created)
    add_activity(session, user, 1, at(MONDAY, 8), name="Bieg", duration_s=3000)
    assert result(session, user, item).status == "missed"  # type: ignore[union-attr]


def test_result_does_not_depend_on_the_range(session: Session, user: User) -> None:
    items = [plan(session, user, STRENGTH, MONDAY + timedelta(days=d)) for d in (0, 2, 4)]
    for n, d in enumerate((1, 4)):
        add_activity(
            session,
            user,
            n + 1,
            at(MONDAY + timedelta(days=d)),
            ActivityKind.STRENGTH,
            name="CG FBW A",
        )
    whole = completions(session, user, MONDAY, MONDAY + timedelta(days=6), now=NOW, tz=WARSAW)
    for item in items:
        assert result(session, user, item) == whole[item.id]
    assert [whole[i.id].status for i in items] == ["done", "missed", "done"]


def test_other_users_activities_do_not_count(session: Session, user: User) -> None:
    item = plan(session, user, easy(), MONDAY)
    add_activity(session, add_user(session, "brat"), 1, at(MONDAY), name="CG Spokojnie")
    assert result(session, user, item).status == "missed"  # type: ignore[union-attr]


@pytest.mark.parametrize("with_intensity", [True, False])
def test_intervals_compared_step_by_step(
    session: Session, user: User, with_intensity: bool
) -> None:
    item = plan(session, user, INTERVALS, MONDAY)
    run = add_activity(session, user, 1, at(MONDAY), name="CG 3x1km", duration_s=2100)

    def k(kind: str) -> str | None:
        return kind if with_intensity else None

    # The warm-up is split by an auto lap at 1 km; two of three intervals done.
    laps(session, user, run, [
        lap(k("WARMUP"), 390, 1000), lap(k("WARMUP"), 210, 540),
        lap(k("INTERVAL"), 260, 1000), lap(k("RECOVERY"), 120, 250),
        lap(k("INTERVAL"), 264, 1000), lap(k("RECOVERY"), 120, 250),
    ])  # fmt: skip
    done = result(session, user, item)
    assert done is not None
    (target,) = done.targets
    assert (target.actual, target.verdict) == (262, "faster")
    assert (target.steps_done, target.steps_planned) == (2, 3)


def test_hr_zone_target_uses_the_zones_of_the_activity(session: Session, user: User) -> None:
    definition = {
        "sport": "running",
        "name": "Spokojnie HR",
        "steps": [
            {"type": "warmup", "seconds": 600},
            {"type": "interval", "seconds": 1200, "target": {"type": "hr_zone", "zone": 2}},
        ],
    }
    item = plan(session, user, definition, MONDAY)
    run = add_activity(session, user, 1, at(MONDAY), name="CG Spokojnie HR", duration_s=1800)
    laps(session, user, run, [
        lap("WARMUP", 600, 1500, 120),
        lap("ACTIVE", 400, 1000, 152), lap("ACTIVE", 800, 2000, 158),
    ])  # fmt: skip
    done = result(session, user, item)
    assert done is not None
    (target,) = done.targets
    assert (target.kind, target.low, target.high) == ("hr", 130, 149)
    assert (target.actual, target.verdict, target.pace_s_per_km) == (156, "higher", 400)


def test_api_shape(session: Session, user: User) -> None:
    item = plan(session, user, easy(target=PACE), MONDAY)
    add_activity(session, user, 7, at(MONDAY), name="CG Spokojnie", avg_pace_s_per_km=300)
    out = scheduled_out(item, result(session, user, item)).model_dump_json(by_alias=True)
    completion = json.loads(out)["completion"]
    assert completion["activity_id"] == 7
    assert completion["targets"][0]["from"] == 370
    assert completion["targets"][0]["verdict"] == "faster"
