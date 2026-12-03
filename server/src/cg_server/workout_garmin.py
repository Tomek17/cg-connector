"""Our workout definition -> garminconnect 0.3.21 typed models -> Garmin JSON.

The JSON is built only through the library's Pydantic models and helpers
(docs/research/garmin.md section 3), never by hand. Notes:
- pace targets are in m/s, `targetValueOne` = slower limit, `targetValueTwo` = faster;
- `stepOrder` is unique and increasing in the whole workout, repeat groups included;
- strength weight is stored by Garmin in grams (`create_strength_set(weight_kg=...)`);
- swimming: distance steps in metres with `preferredEndConditionUnit` = metre, pool length
  on the workout and the segment, stroke ids as in Garmin Connect (0 = any stroke).
"""

import math
from collections.abc import Sequence
from typing import Any

from garminconnect import exercises as catalog
from garminconnect.workout import (
    BaseWorkout,
    CadenceTarget,
    ConditionType,
    CustomHeartRateTarget,
    CustomPowerTarget,
    CyclingWorkout,
    ExecutableStep,
    HeartRateZoneTarget,
    PaceTarget,
    PowerZoneTarget,
    RepeatGroup,
    RunningWorkout,
    SportType,
    StepType,
    StrengthWorkout,
    SwimmingWorkout,
    TargetType,
    WorkoutSegment,
    create_repeat_group,
    create_strength_exercise_step,
    create_strength_set,
    create_strength_timed_set,
    create_strength_timed_step,
)

from cg_server import workout_definition as wd

# Visible in Garmin Connect and on the watch: marks workouts created by CG-connector.
GARMIN_NAME_PREFIX = "CG "

STEP_TYPES = {
    "warmup": (StepType.WARMUP, 1),
    "cooldown": (StepType.COOLDOWN, 2),
    "interval": (StepType.INTERVAL, 3),
    "recovery": (StepType.RECOVERY, 4),
    "rest": (StepType.REST, 5),
}
END_TIME = {
    "conditionTypeId": ConditionType.TIME,
    "conditionTypeKey": "time",
    "displayOrder": 2,
    "displayable": True,
}
END_DISTANCE = {
    "conditionTypeId": ConditionType.DISTANCE,
    "conditionTypeKey": "distance",
    "displayOrder": 3,
    "displayable": True,
}
END_LAP_BUTTON = {
    "conditionTypeId": ConditionType.LAP_BUTTON,
    "conditionTypeKey": "lap.button",
    "displayOrder": 1,
    "displayable": True,
}
NO_TARGET = {
    "workoutTargetTypeId": TargetType.NO_TARGET,
    "workoutTargetTypeKey": "no.target",
    "displayOrder": 1,
}


METRE = {"unitId": 1, "unitKey": "meter", "factor": 100.0}
STROKES = {
    "any": (0, None),
    "back": (2, "backstroke"),
    "breast": (3, "breaststroke"),
    "fly": (5, "fly"),
    "free": (6, "free"),
}

GarminTarget = (
    PaceTarget
    | HeartRateZoneTarget
    | CustomHeartRateTarget
    | CustomPowerTarget
    | PowerZoneTarget
    | CadenceTarget
)


def _target(target: wd.AnyTarget | None) -> dict[str, Any]:
    """ExecutableStep fields of a target, via the library's target models."""
    garmin: GarminTarget
    if target is None:
        return {"targetType": dict(NO_TARGET)}
    if isinstance(target, wd.PaceTarget):
        garmin = PaceTarget(
            lower_limit=1000 / target.slowest_s, upper_limit=1000 / target.fastest_s
        )
    elif isinstance(target, wd.HrZoneTarget):
        garmin = HeartRateZoneTarget(zone_number=target.zone)
    elif isinstance(target, wd.HrRangeTarget):
        garmin = CustomHeartRateTarget(lower_limit=target.from_, upper_limit=target.to)
    elif isinstance(target, wd.PowerTarget):
        garmin = CustomPowerTarget(lower_limit=target.from_, upper_limit=target.to)
    elif isinstance(target, wd.PowerZoneTarget):
        garmin = PowerZoneTarget(zone_number=target.zone)
    else:
        garmin = CadenceTarget(lower_limit=target.from_, upper_limit=target.to)
    return {
        "targetType": {
            "workoutTargetTypeId": garmin.target_type,
            "workoutTargetTypeKey": garmin.target_type_key,
            "displayOrder": 1,
        },
        "targetValueOne": garmin.lower_limit,
        "targetValueTwo": garmin.upper_limit,
        "zoneNumber": garmin.zone_number,
    }


AnyStep = wd.RunStep | wd.CycleStep | wd.SwimStep
AnyRepeat = wd.RepeatStep | wd.CycleRepeat | wd.SwimRepeat


def _run_step(step: AnyStep, order: int) -> ExecutableStep:
    type_id, display = STEP_TYPES[step.type]
    extra: dict[str, Any] = {}
    if step.seconds is not None:
        end, value = END_TIME, float(step.seconds)
    elif isinstance(step, wd.SwimStep) and step.distance_m is not None:
        end, value = END_DISTANCE, float(step.distance_m)
        extra["preferredEndConditionUnit"] = dict(METRE)
    elif not isinstance(step, wd.SwimStep) and step.distance_km is not None:
        end, value = END_DISTANCE, round(step.distance_km * 1000, 1)
    else:
        end, value = END_LAP_BUTTON, None
    if isinstance(step, wd.SwimStep):
        target = _target(None)
        if step.type != "rest":
            stroke_id, stroke_key = STROKES[step.stroke or "any"]
            extra["strokeType"] = {
                "strokeTypeId": stroke_id,
                "strokeTypeKey": stroke_key,
                "displayOrder": stroke_id,
            }
    else:
        target = _target(step.target)
    return ExecutableStep(
        stepOrder=order,
        stepType={"stepTypeId": type_id, "stepTypeKey": step.type, "displayOrder": display},
        endCondition=dict(end),
        endConditionValue=value,
        **target,
        **extra,
    )


def _run_steps(
    steps: Sequence[AnyStep | AnyRepeat], order: int
) -> tuple[list[ExecutableStep | RepeatGroup], int]:
    """Garmin steps for `steps`, numbered from `order`; returns them and the next order."""
    result: list[ExecutableStep | RepeatGroup] = []
    for step in steps:
        if isinstance(step, AnyRepeat):
            group_order = order
            inner, order = _run_steps(step.steps, order + 1)
            result.append(create_repeat_group(step.times, inner, group_order))
        else:
            result.append(_run_step(step, order))
            order += 1
    return result, order


def _estimated_seconds(steps: Sequence[AnyStep | AnyRepeat]) -> float:
    """Time steps plus distance steps with a pace target (middle of the range)."""
    total = 0.0
    for step in steps:
        if isinstance(step, AnyRepeat):
            total += step.times * _estimated_seconds(step.steps)
        elif step.seconds is not None:
            total += step.seconds
        elif (
            isinstance(step, wd.RunStep)
            and step.distance_km is not None
            and isinstance(step.target, wd.PaceTarget)
        ):
            total += step.distance_km * (step.target.fastest_s + step.target.slowest_s) / 2
    return total


def _exercise_block(exercise: wd.Exercise, order: int) -> tuple[RepeatGroup, int]:
    entry = catalog.resolve(exercise.exercise)
    if entry is None:  # the definition was validated against the same catalog
        raise ValueError(f"Unknown exercise: {exercise.exercise}")
    category, name = entry["category"], entry["exercise"]
    weight = exercise.weight_kg or None
    if exercise.rest_seconds:
        if exercise.reps is not None:
            block = create_strength_set(
                category, order, exercise.sets, exercise.reps, exercise.rest_seconds, name, weight
            )
        else:
            block = create_strength_timed_set(
                category,
                order,
                exercise.sets,
                exercise.seconds or 0,
                exercise.rest_seconds,
                name,
                weight,
            )
        return block, order + 3
    if exercise.reps is not None:
        step = create_strength_exercise_step(category, order + 1, exercise.reps, name, weight)
    else:
        step = create_strength_timed_step(category, order + 1, exercise.seconds or 0, name, weight)
    return create_repeat_group(exercise.sets, [step], order), order + 2


# Garmin has no climbing workout type: "other" and "bouldering" both go as Garmin "other".
OTHER_SPORT = {"sportTypeId": SportType.OTHER, "sportTypeKey": "other"}


def _other_workout(definition: wd.OtherDefinition, name: str) -> BaseWorkout:
    """One open step (until lap button, or for `minutes`); the description shows on it."""
    if definition.minutes:
        end, value = END_TIME, float(definition.minutes * 60)
    else:
        end, value = END_LAP_BUTTON, None
    step = ExecutableStep(
        stepOrder=1,
        stepType={"stepTypeId": StepType.INTERVAL, "stepTypeKey": "interval", "displayOrder": 3},
        endCondition=dict(end),
        endConditionValue=value,
        description=definition.description,
        **_target(None),
    )
    return BaseWorkout(
        workoutName=name,
        sportType={**OTHER_SPORT, "displayOrder": 3},
        estimatedDurationInSecs=(definition.minutes or 0) * 60,
        description=definition.description,
        workoutSegments=[
            WorkoutSegment(segmentOrder=1, sportType=dict(OTHER_SPORT), workoutSteps=[step])
        ],
    )


def to_garmin_workout(definition: wd.AnyDefinition) -> BaseWorkout:
    name = f"{GARMIN_NAME_PREFIX}{definition.name}"
    if isinstance(definition, wd.OtherDefinition):
        return _other_workout(definition, name)
    if isinstance(definition, wd.StrengthDefinition):
        blocks: list[ExecutableStep | RepeatGroup] = []
        order = 1
        for exercise in definition.exercises:
            block, order = _exercise_block(exercise, order)
            blocks.append(block)
        return StrengthWorkout(
            workoutName=name,
            estimatedDurationInSecs=0,
            description=definition.description,
            workoutSegments=[
                WorkoutSegment(
                    segmentOrder=1,
                    sportType={
                        "sportTypeId": SportType.STRENGTH_TRAINING,
                        "sportTypeKey": "strength_training",
                    },
                    workoutSteps=blocks,
                )
            ],
        )
    steps, _ = _run_steps(definition.steps, 1)
    common: dict[str, Any] = {
        "workoutName": name,
        "estimatedDurationInSecs": math.ceil(_estimated_seconds(definition.steps)),
        "description": definition.description,
    }
    if isinstance(definition, wd.CyclingDefinition):
        sport = {"sportTypeId": SportType.CYCLING, "sportTypeKey": "cycling"}
        segment = WorkoutSegment(segmentOrder=1, sportType=sport, workoutSteps=steps)
        return CyclingWorkout(**common, workoutSegments=[segment])
    if isinstance(definition, wd.SwimmingDefinition):
        sport = {"sportTypeId": SportType.SWIMMING, "sportTypeKey": "swimming"}
        pool: dict[str, Any] = {
            "poolLength": float(definition.pool_m),
            "poolLengthUnit": dict(METRE),
        }
        segment = WorkoutSegment(segmentOrder=1, sportType=sport, workoutSteps=steps, **pool)
        return SwimmingWorkout(**common, workoutSegments=[segment], **pool)
    sport = {"sportTypeId": SportType.RUNNING, "sportTypeKey": "running"}
    segment = WorkoutSegment(segmentOrder=1, sportType=sport, workoutSteps=steps)
    return RunningWorkout(**common, workoutSegments=[segment])


def garmin_json(definition: wd.AnyDefinition) -> dict[str, Any]:
    """The body of `POST /workout-service/workout`."""
    return to_garmin_workout(definition).to_dict()
