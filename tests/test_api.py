import sqlite3

import pytest
from fastapi.testclient import TestClient

from backend.app import main
from backend.app.db import Database


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(main, "database", Database(str(tmp_path / "test.db")))
    with TestClient(main.app) as test_client:
        yield test_client


def test_health(client):
    response = client.get("/api/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok"}


def test_conversation_can_be_created_listed_loaded_and_deleted(client):
    created = client.post("/api/conversations")
    assert created.status_code == 200
    conversation = created.json()

    main.database.add_message(conversation["id"], "user", "Привет, Капри")
    main.database.add_message(conversation["id"], "assistant", "На связи!")

    listed = client.get("/api/conversations")
    assert listed.status_code == 200
    assert listed.json()[0]["title"] == "Привет, Капри"

    history = client.get(f"/api/conversations/{conversation['id']}/messages")
    assert history.status_code == 200
    assert [message["role"] for message in history.json()] == ["user", "assistant"]

    deleted = client.delete(f"/api/conversations/{conversation['id']}")
    assert deleted.status_code == 204
    assert client.get(f"/api/conversations/{conversation['id']}/messages").status_code == 404


def test_existing_messages_are_backfilled_into_conversations(tmp_path):
    database_path = tmp_path / "legacy.db"
    with sqlite3.connect(database_path) as connection:
        connection.execute(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                role TEXT NOT NULL CHECK (role IN ('user', 'assistant')),
                content TEXT NOT NULL,
                created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
            """
        )
        connection.execute(
            "INSERT INTO messages(session_id, role, content) VALUES (?, ?, ?)",
            ("legacy-session", "user", "Старый диалог"),
        )

    migrated = Database(str(database_path))

    assert migrated.conversations()[0]["id"] == "legacy-session"
    assert migrated.conversations()[0]["title"] == "Старый диалог"
    assert migrated.conversation_messages("legacy-session")[0]["content"] == "Старый диалог"
