"""Cycling and swimming: new values of `activities.kind` and `workouts.sport`.

SQLite cannot change a CHECK constraint, so both tables are rebuilt by a batch operation
(new table, copy, DROP old). With foreign keys on, that DROP would delete their children
through ON DELETE CASCADE (`activity_details`, `scheduled_workouts`; see 0006), so the
children are kept in temporary tables and put back after the rebuild.

Activities synced before this migration were saved as "other"; their Garmin type keys
are classified again here (same rules as `cg_server.sync.normalize_kind`).

Revision ID: 0010
Revises: 0009
Create Date: 2026-12-03
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "0010"
down_revision: str | None = "0009"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None

OLD_KINDS = ("running", "strength", "climbing", "other")
NEW_KINDS = ("running", "strength", "climbing", "cycling", "swimming", "other")
OLD_SPORTS = ("running", "strength", "other", "bouldering")
NEW_SPORTS = (*OLD_SPORTS, "cycling", "swimming")

SWIM = "lower(type_key) LIKE '%swim%'"
CYCLE = " OR ".join(f"lower(type_key) LIKE '%{k}%'" for k in ("cycl", "bik", "ride", "spin"))


def _enum(name: str, values: tuple[str, ...]) -> sa.Enum:
    return sa.Enum(*values, name=name, native_enum=False, create_constraint=True, length=16)


def _rebuild(
    table: str,
    column: str,
    enum: str,
    old: tuple[str, ...],
    new: tuple[str, ...],
    child: str,
    child_fk: str,
) -> None:
    """Change the CHECK of `table.column`, keeping the rows of `child` (ON DELETE CASCADE)."""
    keep = f"_{child}_keep"
    op.execute(f"DROP TABLE IF EXISTS {keep}")
    # Only constant table names from this module go into the SQL below.
    op.execute(f"CREATE TEMP TABLE {keep} AS SELECT * FROM {child}")  # noqa: S608
    with op.batch_alter_table(table, schema=None) as batch_op:
        batch_op.alter_column(column, existing_type=_enum(enum, old), type_=_enum(enum, new))
    op.execute(
        f"INSERT OR IGNORE INTO {child} SELECT * FROM {keep}"  # noqa: S608
        f" WHERE {child_fk} IN (SELECT id FROM {table})"
    )
    op.execute(f"DROP TABLE {keep}")


def upgrade() -> None:
    _rebuild(
        "activities",
        "kind",
        "activity_kind",
        OLD_KINDS,
        NEW_KINDS,
        "activity_details",
        "activity_id",
    )
    _rebuild(
        "workouts",
        "sport",
        "workout_sport",
        OLD_SPORTS,
        NEW_SPORTS,
        "scheduled_workouts",
        "workout_id",
    )
    op.execute(f"UPDATE activities SET kind = 'swimming' WHERE kind = 'other' AND {SWIM}")  # noqa: S608
    op.execute(f"UPDATE activities SET kind = 'cycling' WHERE kind = 'other' AND ({CYCLE})")  # noqa: S608


def downgrade() -> None:
    op.execute("UPDATE activities SET kind = 'other' WHERE kind IN ('cycling', 'swimming')")
    op.execute("DELETE FROM workouts WHERE sport IN ('cycling', 'swimming')")
    _rebuild(
        "activities",
        "kind",
        "activity_kind",
        NEW_KINDS,
        OLD_KINDS,
        "activity_details",
        "activity_id",
    )
    _rebuild(
        "workouts",
        "sport",
        "workout_sport",
        NEW_SPORTS,
        OLD_SPORTS,
        "scheduled_workouts",
        "workout_id",
    )
