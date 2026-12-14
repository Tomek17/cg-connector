"""Heart rate zones: parsing, validation, live change in (fake) Garmin, REST, MCP, sync."""

import json
from collections.abc import Iterator
from datetime import timedelta
from typing import Any

import httpx2
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from mcp import Client
from mcp.client.streamable_http import streamable_http_client
from sqlalchemy.orm import Session

from cg_server import hr_zones
from cg_server.app import create_app
from cg_server.config import Settings
from cg_server.crypto import encrypt
from cg_server.db import open_db
from cg_server.garmin.fake import FakeGarminGateway, default_hr_zones
from cg_server.garmin.gateway import GarminAuthError, GarminRateLimited
from cg_server.models import GarminCredentials, GarminStatus, HrZonesCache, User, utcnow
from cg_server.sync import SyncOptions, sync_user
from cg_server.user_secrets import SecretKind, issue_secret
from cg_server.users import add_user
from tests.helpers import BASE, PUBLIC_HOST, login_tokens, running

RUN = [100, 120, 140, 160, 175]


@pytest.fixture
def app_settings(settings: Settings) -> Settings:
    return settings.model_copy(
        update={"env": "test", "public_host": PUBLIC_HOST, "sync_request_delay_s": 0}
    )


@pytest.fixture
def fake() -> FakeGarminGateway:
    return FakeGarminGateway()


def with_garmin(session: Session, settings: Settings, name: str) -> User:
    user = add_user(session, name)
    user.garmin_credentials = GarminCredentials(
        status=GarminStatus.OK, encrypted_tokens=encrypt("{}", settings.encryption_key)
    )
    session.commit()
    return user


def live_update(
    session: Session, user: User, fake: FakeGarminGateway, settings: Settings, **kw: Any
) -> hr_zones.Outcome:
    args: dict[str, Any] = {"sport": "RUNNING", "floors": RUN, "max_hr": 195, **kw}
    return hr_zones.update(
        session,
        user,
        fake,
        key=settings.encryption_key or "",
        lock_dir=settings.data_dir,
        delay_s=0,
        **args,
    )


def test_parse_skips_bad_entries_and_puts_default_first() -> None:
    raw: list[Any] = [
        *reversed(default_hr_zones()),
        {"sport": "CYCLING", "zone1Floor": 90},  # incomplete
        "garbage",
    ]
    sets = hr_zones.parse(raw)
    assert [z.sport for z in sets] == ["DEFAULT", "RUNNING"]
    running_set = sets[1]
    assert running_set.floors == (98, 117, 136, 155, 174)
    assert (running_set.max_hr, running_set.resting_hr, running_set.lthr) == (193, 50, 170)
    assert running_set.method == "HR_MAX"
    assert hr_zones.parse(None) == []


@pytest.mark.parametrize(
    ("floors", "max_hr"),
    [
        ([100, 120, 140, 160], 190),  # four zones
        ([100, 120, 120, 160, 175], 190),  # not rising
        ([100, 120, 140, 160, 175], 170),  # max below zone 5
        ([20, 120, 140, 160, 175], 190),  # too low
        ([100, 120, 140, 160, 175], 260),  # too high
    ],
)
def test_validate_rejects(floors: list[int], max_hr: int) -> None:
    with pytest.raises(hr_zones.HrZonesError):
        hr_zones.validate(floors, max_hr)


def test_edited_changes_only_zones_and_max() -> None:
    entry = default_hr_zones()[1]
    new = hr_zones.edited(entry, tuple(RUN), 195)
    assert [new[f"zone{i}Floor"] for i in range(1, 6)] == RUN
    assert new["maxHeartRateUsed"] == 195
    assert new["changeState"] == "CHANGED"
    assert new["trainingMethod"] == entry["trainingMethod"]
    assert new["restingHeartRateUsed"] == entry["restingHeartRateUsed"]
    assert entry["changeState"] == "UNCHANGED"  # the original is not touched


def test_update_writes_to_garmin_and_keeps_copy(
    app_settings: Settings, fake: FakeGarminGateway
) -> None:
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        outcome = live_update(session, user, fake, app_settings)
        assert outcome.refusal is None and not outcome.mismatch
        sent = fake.call_args[fake.calls.index("update_heart_rate_zones")][1][0]
        assert len(sent) == 1 and sent[0]["sport"] == "RUNNING"
        assert [z for z in fake.hr_zones if z["sport"] == "RUNNING"][0]["zone3Floor"] == 140
        assert fake.calls == [
            "resume",
            "get_heart_rate_zones",
            "update_heart_rate_zones",
            "get_heart_rate_zones",
        ]
        zones, fetched_at = hr_zones.current(session, user.id)
        assert fetched_at is not None
        assert {z.sport: (z.floors, z.max_hr) for z in zones}["RUNNING"] == (tuple(RUN), 195)


def test_update_reports_when_garmin_keeps_other_values(
    app_settings: Settings, fake: FakeGarminGateway
) -> None:
    fake.hr_zones_ignore_updates = True
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        outcome = live_update(session, user, fake, app_settings)
        assert outcome.refusal is None and outcome.mismatch
        running_set = [z for z in outcome.zones if z.sport == "RUNNING"][0]
        assert running_set.floors == (98, 117, 136, 155, 174)


def test_update_refusals(app_settings: Settings, fake: FakeGarminGateway) -> None:
    with open_db(app_settings)() as session:
        bare = add_user(session, "bez-garmina")
        session.commit()
        assert live_update(session, bare, fake, app_settings).refusal == hr_zones.Refusal.NO_GARMIN

        user = with_garmin(session, app_settings, "tomek")
        unknown = live_update(session, user, fake, app_settings, sport="ROWING")
        assert unknown.refusal == hr_zones.Refusal.UNKNOWN_SPORT
        assert "update_heart_rate_zones" not in fake.calls

        fake.error = GarminRateLimited()
        limited = live_update(session, user, fake, app_settings)
        assert limited.refusal == hr_zones.Refusal.RATE_LIMITED
        assert limited.retry_at is not None
        assert user.garmin_credentials is not None
        assert user.garmin_credentials.rate_limited_at is not None
        calls = len(fake.calls)
        # During the 24 h pause Garmin is not contacted at all.
        again = live_update(session, user, fake, app_settings)
        assert again.refusal == hr_zones.Refusal.RATE_LIMITED
        assert len(fake.calls) == calls

        other = with_garmin(session, app_settings, "brat")
        fake.error = GarminAuthError()
        assert live_update(session, other, fake, app_settings).refusal == (
            hr_zones.Refusal.NEEDS_LOGIN
        )
        assert other.garmin_credentials is not None
        assert other.garmin_credentials.status == GarminStatus.NEEDS_LOGIN


def test_refresh_uses_recent_copy(app_settings: Settings, fake: FakeGarminGateway) -> None:
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        kw: dict[str, Any] = {
            "key": app_settings.encryption_key or "",
            "lock_dir": app_settings.data_dir,
            "delay_s": 0,
        }
        first = hr_zones.refresh(session, user, fake, **kw)
        assert [z.sport for z in first.zones] == ["DEFAULT", "RUNNING"]
        calls = len(fake.calls)
        hr_zones.refresh(session, user, fake, **kw)
        assert len(fake.calls) == calls  # under a minute old: no Garmin request
        row = hr_zones.cached(session, user.id)
        assert row is not None
        row.fetched_at = utcnow() - timedelta(minutes=5)
        session.commit()
        hr_zones.refresh(session, user, fake, **kw)
        assert len(fake.calls) > calls


def test_sync_copies_zones(app_settings: Settings, fake: FakeGarminGateway) -> None:
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        sync_user(
            session,
            user,
            fake,
            key=app_settings.encryption_key or "",
            options=SyncOptions(request_delay_s=0, history_days=30),
            lock_dir=app_settings.data_dir,
        )
        assert "get_heart_rate_zones" in fake.calls
        zones, _ = hr_zones.current(session, user.id)
        assert [z.sport for z in zones] == ["DEFAULT", "RUNNING"]


def test_sync_survives_zone_errors(app_settings: Settings, fake: FakeGarminGateway) -> None:
    def broken(name: str, _args: tuple[Any, ...]) -> None:
        if name == "get_heart_rate_zones":
            raise ValueError("unexpected answer")

    fake.on_call = broken
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        result = sync_user(
            session,
            user,
            fake,
            key=app_settings.encryption_key or "",
            options=SyncOptions(request_delay_s=0, history_days=30),
            lock_dir=app_settings.data_dir,
        )
        assert result.status.value == "ok"
        assert result.activities_new > 0
        assert hr_zones.cached(session, user.id) is None


def test_user_delete_removes_zones(app_settings: Settings) -> None:
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        hr_zones.store(session, user.id, default_hr_zones())
        session.commit()
        session.delete(user)
        session.commit()
        assert session.query(HrZonesCache).count() == 0


# REST ---------------------------------------------------------------------------------


@pytest.fixture
def tokens(app_settings: Settings) -> dict[str, str]:
    with open_db(app_settings)() as session:
        return {
            name: issue_secret(session, with_garmin(session, app_settings, name), kind)
            for name, kind in (("tomek", SecretKind.APP_TOKEN), ("brat", SecretKind.APP_TOKEN))
        }


@pytest.fixture
def client(app_settings: Settings, fake: FakeGarminGateway) -> Iterator[TestClient]:
    yield TestClient(create_app(app_settings, gateway_factory=lambda: fake), base_url=BASE)


def test_rest_read_refresh_and_change(
    client: TestClient, tokens: dict[str, str], fake: FakeGarminGateway
) -> None:
    tomek = {"Authorization": f"Bearer {tokens['tomek']}"}
    brat = {"Authorization": f"Bearer {tokens['brat']}"}
    empty = client.get("/api/v1/hr-zones", headers=tomek).json()
    assert empty["zones"] == [] and empty["fetched_at"] is None

    fresh = client.post("/api/v1/hr-zones/refresh", headers=tomek).json()
    assert fresh["done"] and [z["sport"] for z in fresh["zones"]] == ["DEFAULT", "RUNNING"]
    assert fresh["fetched_at"].endswith(("+01:00", "+02:00"))

    body = {"floors": RUN, "max_hr": 195}
    changed = client.put("/api/v1/hr-zones/running", json=body, headers=tomek).json()
    assert changed["done"] and not changed["mismatch"]
    assert changed["zones"][1]["floors"] == RUN and changed["zones"][1]["max_hr"] == 195
    assert client.get("/api/v1/hr-zones", headers=tomek).json()["zones"] == changed["zones"]

    # Each person has their own copy.
    assert client.get("/api/v1/hr-zones", headers=brat).json()["zones"] == []

    bad = client.put(
        "/api/v1/hr-zones/RUNNING", json={"floors": [1, 2, 3, 4, 5], "max_hr": 195}, headers=tomek
    )
    assert bad.status_code == 422
    short = client.put(
        "/api/v1/hr-zones/RUNNING", json={"floors": [100], "max_hr": 195}, headers=tomek
    )
    assert short.status_code == 422
    assert client.get("/api/v1/hr-zones").status_code == 401


def test_rest_reports_refusal(
    client: TestClient, tokens: dict[str, str], fake: FakeGarminGateway
) -> None:
    fake.error = GarminRateLimited()
    headers = {"Authorization": f"Bearer {tokens['tomek']}"}
    answer = client.put(
        "/api/v1/hr-zones/RUNNING", json={"floors": RUN, "max_hr": 195}, headers=headers
    ).json()
    assert answer["done"] is False and answer["reason"] == "rate_limited"
    assert answer["retry_at"] is not None


# MCP ----------------------------------------------------------------------------------


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


@pytest.fixture
def codes(app_settings: Settings) -> dict[str, str]:
    with open_db(app_settings)() as session:
        user = with_garmin(session, app_settings, "tomek")
        return {"tomek": issue_secret(session, user, SecretKind.CG_CODE)}


async def mcp_call(
    http: httpx2.AsyncClient, token: str, name: str, args: dict[str, Any]
) -> tuple[bool, str]:
    http.headers["Authorization"] = f"Bearer {token}"
    try:
        async with Client(streamable_http_client(f"{BASE}/mcp", http_client=http)) as mcp:
            result = await mcp.call_tool(name, args)
    finally:
        del http.headers["Authorization"]
    return result.is_error, " ".join(getattr(c, "text", "") for c in result.content)


@pytest.mark.anyio
async def test_mcp_get_and_set_zones(
    app_settings: Settings, fake: FakeGarminGateway, codes: dict[str, str]
) -> None:
    app: FastAPI = create_app(app_settings, gateway_factory=lambda: fake)
    async with running(app) as http:
        token = (await login_tokens(http, codes["tomek"]))["access_token"]
        is_error, text = await mcp_call(http, token, "get_hr_zones", {})
        assert not is_error and json.loads(text) == {"zones": []}

        args = {"sport": "RUNNING", "floors": RUN, "max_hr": 195}
        is_error, text = await mcp_call(http, token, "set_hr_zones", args)
        assert not is_error, text
        data = json.loads(text)
        running_set = [z for z in data["zones"] if z["sport"] == "RUNNING"][0]
        assert running_set["floors"] == RUN and running_set["max"] == 195
        assert "done" not in data and "warning" not in data

        is_error, text = await mcp_call(
            http, token, "set_hr_zones", {**args, "floors": [100, 90, 140, 160, 175]}
        )
        assert is_error and "higher" in text
