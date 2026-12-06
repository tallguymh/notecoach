"""Tests for the demo session lock (NOTECOACH_SINGLE_SESSION=1).

The lock is off by default (public/self-hosted default); these tests flip the
module flag to simulate a demo server and assert:
  - with no active session, API calls get 423 no_session (clients acquire
    explicitly via POST /v1/session)
  - a session id other than a held slot is rejected with 423 {"detail":"in_use"}
  - POST /v1/session returns 409 while all slots are held
  - POST /v1/session/release frees a slot
  - an idle session expires after NOTECOACH_SESSION_TTL and the slot frees
  - NOTECOACH_MAX_SESSIONS=2 lets two devices hold slots concurrently while a
    third is refused, and same-device re-attach still returns its own slot
  - with the flag off, everything works without any session header
"""
from __future__ import annotations

import importlib.util
import os
import sys
import tempfile
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(ROOT / "prototype"))
sys.path.insert(0, str(ROOT / "api-service"))

_TMP = tempfile.mkdtemp(prefix="notecoach-sess-test-")
os.environ["NOTECOACH_API_KEY"] = "test-key-123"
os.environ["NOTECOACH_LIBRARY_DIR"] = os.path.join(_TMP, "library")
os.environ["NOTECOACH_OMR_URL"] = "http://127.0.0.1:1"

_spec = importlib.util.spec_from_file_location("apiserver_sess", ROOT / "api-service" / "server.py")
server = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(server)

from fastapi.testclient import TestClient  # noqa: E402

HEADERS = {"X-API-Key": "test-key-123"}


@pytest.fixture()
def lock_on():
    server.SINGLE_SESSION = True
    server.SESSION_TTL = 180.0
    server.MAX_SESSIONS = 1
    server._active_sessions.clear()
    yield
    server.SINGLE_SESSION = False
    server.MAX_SESSIONS = 1
    server._active_sessions.clear()


@pytest.fixture()
def client():
    return TestClient(server.app)


def test_lock_off_by_default(client):
    r = client.get("/v1/songs", headers=HEADERS)
    assert r.status_code == 200
    assert client.get("/v1/references", headers=HEADERS).status_code == 200


def test_no_implicit_session_and_second_is_locked_out(client, lock_on):
    # with no active session, API calls get 423 no_session (client must acquire
    # explicitly — implicit acquire would self-lock the first client)
    r0 = client.get("/v1/songs", headers=HEADERS)
    assert r0.status_code == 423
    assert r0.json()["detail"] == "no_session"
    # acquire takes the slot
    r1 = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
    sid = r1.json()["session_id"]
    assert sid
    # holder continues fine
    assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid}).status_code == 200
    # a different session id is rejected
    r2 = client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": "someone-else"})
    assert r2.status_code == 423
    assert r2.json()["detail"] == "in_use"
    # acquiring a new session while held -> 409
    r3 = client.post("/v1/session", headers=HEADERS, json={"device": "other phone"})
    assert r3.status_code == 409
    assert r3.json()["detail"] == "in_use"


def test_session_acquire_and_release(client, lock_on):
    r = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
    assert r.status_code == 200
    sid_a = r.json()["session_id"]
    assert sid_a
    # holder can use the API
    assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_a}).status_code == 200
    # second acquirer is refused
    assert client.post("/v1/session", headers=HEADERS, json={"device": "phone B"}).status_code == 409
    # release frees the slot
    rr = client.post("/v1/session/release", headers={**HEADERS, "X-Session-Id": sid_a})
    assert rr.json()["released"] is True
    r2 = client.post("/v1/session", headers=HEADERS, json={"device": "phone B"})
    assert r2.status_code == 200
    sid_b = r2.json()["session_id"]
    assert sid_b != sid_a
    # old session id no longer works
    assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_a}).status_code == 423
    assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_b}).status_code == 200


def test_idle_session_expires(client, lock_on):
    server.SESSION_TTL = 0.05
    r = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
    sid_a = r.json()["session_id"]
    time.sleep(0.1)
    # slot expired -> a new acquirer succeeds
    r2 = client.post("/v1/session", headers=HEADERS, json={"device": "phone B"})
    assert r2.status_code == 200
    assert r2.json()["session_id"] != sid_a


def test_session_endpoints_require_key(client, lock_on):
    assert client.post("/v1/session", json={}).status_code == 401
    assert client.post("/v1/session/release").status_code == 401


def test_same_device_reacquire_keeps_slot(client, lock_on):
    """An app process restart must not lock out its own device: the same stable
    device id re-acquires the slot it already owns (same session id, 200)."""
    r = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
    sid_a = r.json()["session_id"]
    assert sid_a
    # restart: same device id -> 200 with the SAME session, not 409
    r2 = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
    assert r2.status_code == 200
    assert r2.json()["session_id"] == sid_a
    # a different device is still refused
    assert client.post("/v1/session", headers=HEADERS, json={"device": "phone B"}).status_code == 409
    # and the original session still works
    assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_a}).status_code == 200


def test_max_two_concurrent_sessions(client, lock_on):
    """NOTECOACH_MAX_SESSIONS=2: two devices hold slots at once, a third is
    refused, and same-device re-attach still returns its own slot."""
    server.MAX_SESSIONS = 2
    try:
        r = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
        assert r.status_code == 200
        sid_a = r.json()["session_id"]
        assert r.json()["max_sessions"] == 2
        r = client.post("/v1/session", headers=HEADERS, json={"device": "phone B"})
        assert r.status_code == 200
        sid_b = r.json()["session_id"]
        assert sid_b != sid_a
        # both holders can use the API concurrently
        assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_a}).status_code == 200
        assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_b}).status_code == 200
        # a third device is refused while both slots are held
        assert client.post("/v1/session", headers=HEADERS, json={"device": "phone C"}).status_code == 409
        # same device re-attaching gets its own slot back (200, same id)
        r = client.post("/v1/session", headers=HEADERS, json={"device": "phone A"})
        assert r.status_code == 200
        assert r.json()["session_id"] == sid_a
        # releasing one slot lets a new device in
        rr = client.post("/v1/session/release", headers={**HEADERS, "X-Session-Id": sid_a})
        assert rr.json()["released"] is True
        r = client.post("/v1/session", headers=HEADERS, json={"device": "phone C"})
        assert r.status_code == 200
        # the released session id no longer works
        assert client.get("/v1/songs", headers={**HEADERS, "X-Session-Id": sid_a}).status_code == 423
    finally:
        server.MAX_SESSIONS = 1
