"""Response shapes of workouts and scheduled workouts, shared by REST and MCP."""

from datetime import date, datetime

from pydantic import BaseModel, Field

from cg_server.completion import Completion
from cg_server.models import ScheduledWorkout, Workout
from cg_server.workout_definition import preview
from cg_server.workouts import definition_of


class WorkoutOut(BaseModel):
    id: int
    client_id: str
    name: str
    sport: str
    created_by: str
    created_at: datetime
    preview: str
    definition: dict[str, object]


class TargetOut(BaseModel):
    """Etapy z tym samym celem: plan kontra wykonanie."""

    # pace (s/km, `from` = najszybsze) | hr (bpm)
    kind: str
    from_: int | None = Field(default=None, serialization_alias="from")
    to: int | None = None
    actual: int
    # ok | faster | slower | higher | lower
    verdict: str
    steps_planned: int
    steps_done: int
    pace_s_per_km: int | None = None


class CompletionOut(BaseModel):
    """Co wyszło z zaplanowanego treningu."""

    # done | changed | moved | missed | waiting
    status: str
    activity_id: int | None = None
    # Lokalny dzień wykonania; może być inny niż zaplanowany.
    activity_date: date | None = None
    duration_s: int | None = None
    planned_duration_s: int | None = None
    distance_m: float | None = None
    pace_s_per_km: int | None = None
    avg_hr: int | None = None
    sets_done: int | None = None
    sets_planned: int | None = None
    targets: list[TargetOut] = []


class ScheduledOut(BaseModel):
    id: int
    workout_id: int
    name: str
    sport: str
    date: date
    # pending | sent | failed | deleting | deleted
    status: str
    last_error: str | None = None
    # Definicja treningu (wersja 1), żeby aplikacja pokazała szczegóły i mogła go edytować.
    definition: dict[str, object] | None = None
    # Wykonanie; brak dla treningów, które są dopiero przed nami.
    completion: CompletionOut | None = None


class ScheduledList(BaseModel):
    items: list[ScheduledOut]


def workout_out(workout: Workout) -> WorkoutOut:
    return WorkoutOut(
        id=workout.id,
        client_id=workout.client_id,
        name=workout.name,
        sport=workout.sport.value,
        created_by=workout.created_by.value,
        created_at=workout.created_at,
        preview=preview(definition_of(workout)),
        definition=workout.definition_json,
    )


def _whole(value: float | None) -> int | None:
    return round(value) if value is not None else None


def completion_out(done: Completion) -> CompletionOut:
    activity = done.activity
    if activity is None:
        return CompletionOut(status=done.status.value)
    return CompletionOut(
        status=done.status.value,
        activity_id=activity.garmin_activity_id,
        activity_date=activity.start_time_local.date(),
        duration_s=_whole(activity.duration_s),
        planned_duration_s=done.planned_duration_s,
        distance_m=activity.distance_m,
        pace_s_per_km=_whole(activity.avg_pace_s_per_km),
        avg_hr=_whole(activity.avg_hr),
        sets_done=done.sets_done,
        sets_planned=done.sets_planned,
        targets=[
            TargetOut(
                kind=t.kind,
                from_=t.low,
                to=t.high,
                actual=t.actual,
                verdict=t.verdict.value,
                steps_planned=t.steps_planned,
                steps_done=t.steps_done,
                pace_s_per_km=t.pace_s_per_km,
            )
            for t in done.targets
        ],
    )


def scheduled_out(item: ScheduledWorkout, completion: Completion | None = None) -> ScheduledOut:
    return ScheduledOut(
        id=item.id,
        workout_id=item.workout_id,
        name=item.workout.name,
        sport=item.workout.sport.value,
        date=item.date,
        status=item.status.value,
        last_error=item.last_error,
        definition=item.workout.definition_json,
        completion=completion_out(completion) if completion else None,
    )
