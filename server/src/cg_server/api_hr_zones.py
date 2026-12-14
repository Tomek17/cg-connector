"""REST for heart rate zones (Android app, `/api/v1`, app token).

- `GET /hr-zones`: the copy from the last sync or change (no Garmin request).
- `POST /hr-zones/refresh`: read the zones from Garmin now.
- `PUT /hr-zones/{sport}`: change one sport's zones in Garmin Connect; the answer shows
  what Garmin has afterwards. Both Garmin calls take a few seconds.
`reason` when not done: no_garmin | needs_login | rate_limited | busy | unknown_sport |
failed. `mismatch`: Garmin kept other values than sent.
"""

from datetime import datetime
from typing import Annotated

from fastapi import APIRouter, HTTPException, Path, Request, status
from pydantic import BaseModel, Field

from cg_server import hr_zones
from cg_server.api import CurrentUser, DbSession, LocalTz

router = APIRouter(prefix="/api/v1")


class ZoneSetOut(BaseModel):
    sport: str = Field(description="Klucz Garmina: DEFAULT (wszystkie sporty), RUNNING, ...")
    method: str | None = Field(description="HR_MAX | HR_RESERVE | LACTATE_THRESHOLD")
    max_hr: int
    resting_hr: int | None
    lthr: int | None
    floors: list[int] = Field(description="Dolna granica stref 1-5 (bpm); strefa 5 do max_hr")


class HrZonesState(BaseModel):
    zones: list[ZoneSetOut]
    fetched_at: datetime | None
    done: bool = True
    reason: str | None = None
    retry_at: datetime | None = None
    mismatch: bool = False


class HrZonesBody(BaseModel):
    floors: list[int] = Field(min_length=5, max_length=5)
    max_hr: int


def _service(request: Request) -> hr_zones.HrZonesService:
    service: hr_zones.HrZonesService = request.app.state.hr_zones
    return service


def state(outcome: hr_zones.Outcome, tz: LocalTz) -> HrZonesState:
    return HrZonesState(
        zones=[
            ZoneSetOut(
                sport=z.sport,
                method=z.method,
                max_hr=z.max_hr,
                resting_hr=z.resting_hr,
                lthr=z.lthr,
                floors=list(z.floors),
            )
            for z in outcome.zones
        ],
        fetched_at=outcome.fetched_at.astimezone(tz) if outcome.fetched_at else None,
        done=outcome.refusal is None,
        reason=outcome.refusal.value if outcome.refusal else None,
        retry_at=outcome.retry_at.astimezone(tz) if outcome.retry_at else None,
        mismatch=outcome.mismatch,
    )


@router.get("/hr-zones")
def get_hr_zones(user: CurrentUser, session: DbSession, tz: LocalTz) -> HrZonesState:
    """Strefy tętna z Garmina (kopia z ostatniej synchronizacji lub zmiany)."""
    zones, fetched_at = hr_zones.current(session, user.id)
    return state(hr_zones.Outcome(zones, fetched_at), tz)


@router.post("/hr-zones/refresh")
def refresh_hr_zones(
    request: Request, user: CurrentUser, session: DbSession, tz: LocalTz
) -> HrZonesState:
    """Pobiera strefy tętna z Garmina teraz."""
    return state(_service(request).refresh(session, user), tz)


@router.put("/hr-zones/{sport}", responses={422: {"description": "Złe wartości stref"}})
def put_hr_zones(
    request: Request,
    body: HrZonesBody,
    user: CurrentUser,
    session: DbSession,
    tz: LocalTz,
    sport: Annotated[str, Path(pattern=r"^[A-Za-z_]{1,40}$")],
) -> HrZonesState:
    """Zmienia strefy tętna jednego sportu w Garmin Connect (zegarek dostaje je przy
    następnej synchronizacji z Garminem)."""
    try:
        outcome = _service(request).update(session, user, sport, body.floors, body.max_hr)
    except hr_zones.HrZonesError as e:
        raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, detail=str(e)) from None
    return state(outcome, tz)
