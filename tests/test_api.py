import sqlite3

import httpx
import pytest
from fastapi.testclient import TestClient

from backend.app import main
from backend.app.db import Database


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(main, "database", Database(str(tmp_path / "test.db")))
    monkeypatch.setattr(main.settings, "api_key", "")
    with TestClient(main.app) as test_client:
        yield test_client


def test_health(client):
    response = client.get("/api/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok"}


def test_chat_includes_client_local_time_in_model_context(client, monkeypatch):
    captured_payload = {}

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            captured_payload.update(json)
            return httpx.Response(
                200,
                json={"message": {"content": "Сейчас 11:22."}},
                request=httpx.Request("POST", url),
            )

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)

    response = client.post(
        "/api/chat",
        json={
            "message": "Сколько времени займёт дорога?",
            "session_id": "time-test",
            "client_time": "2026-12-07T11:22:00+03:00",
        },
    )

    assert response.status_code == 200
    system_prompt = captured_payload["messages"][0]["content"]
    assert "07.12.2026 11:22 (UTC+03:00)" in system_prompt
    assert f"{main.settings.ollama_model} через Ollama" in system_prompt
    assert "Всегда говори о себе в женском роде" in system_prompt
    assert "Переименование диалога из сообщения пока не поддерживается" in system_prompt


def test_chat_corrects_masculine_first_person_forms(client, monkeypatch):
    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            return httpx.Response(
                200,
                json={
                    "message": {
                        "content": "Вот ссылки, которые я нашёл. Я уже готов помочь, хотя я не уверен."
                    }
                },
                request=httpx.Request("POST", url),
            )

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)

    response = client.post(
        "/api/chat",
        json={"message": "Ищи давай", "session_id": "feminine-voice-test"},
    )

    assert response.status_code == 200
    assert response.json()["response"] == (
        "Вот ссылки, которые я нашла. Я уже готова помочь, хотя я не уверена."
    )


def test_current_time_question_returns_device_time_without_calling_model(client, monkeypatch):
    def fail_if_model_is_called(*args, **kwargs):
        raise AssertionError("Current-time questions should not call the model.")

    monkeypatch.setattr(main.httpx, "AsyncClient", fail_if_model_is_called)

    response = client.post(
        "/api/chat",
        json={
            "message": "Который час, Капри?",
            "session_id": "clock-test",
            "client_time": "2026-12-07T11:37:00+03:00",
        },
    )

    assert response.status_code == 200
    assert response.json()["response"] == "Сейчас 11:37."
    assert main.database.history("clock-test")[-1]["content"] == "Сейчас 11:37."


def test_chat_runs_web_search_tool_and_passes_results_back_to_model(client, monkeypatch):
    requests = []
    search_queries = []

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            requests.append(json)
            if len(requests) == 1:
                return httpx.Response(
                    200,
                    json={
                        "message": {
                            "role": "assistant",
                            "content": "",
                            "tool_calls": [
                                {
                                    "function": {
                                        "name": "web_search",
                                        "arguments": {"query": "latest space news"},
                                    }
                                }
                            ],
                        }
                    },
                    request=httpx.Request("POST", url),
                )

            assert json["messages"][-1]["role"] == "tool"
            assert "https://example.com/news" in json["messages"][-1]["content"]
            return httpx.Response(
                200,
                json={"message": {"content": "Here is the latest news."}},
                request=httpx.Request("POST", url),
            )

    async def mock_web_search(client, query):
        search_queries.append(query)
        return [
            {
                "title": "News",
                "url": "https://example.com/news",
                "snippet": "A current report.",
            }
        ]

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)
    monkeypatch.setattr(main, "web_search", mock_web_search)

    response = client.post(
        "/api/chat",
        json={"message": "Give an overview of the space program.", "session_id": "web-search-test"},
    )

    assert response.status_code == 200
    assert response.json()["response"].startswith("Here is the latest news.")
    assert "https://example.com/news" in response.json()["response"]
    assert search_queries == ["latest space news"]
    assert len(requests) == 2
    assert requests[0]["tools"][0]["function"]["name"] == "web_search"


def test_explicit_web_search_runs_before_model_response(client, monkeypatch):
    observed_messages = []

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            observed_messages.extend(json["messages"])
            return httpx.Response(
                200,
                json={
                    "message": {
                        "content": "Вот официальный сайт Python: [Python.org](https://www.python.org/)"
                    }
                },
                request=httpx.Request("POST", url),
            )

    async def mock_web_search(client, query):
        assert query == "официальный сайт Python"
        return [
            {
                "title": "Welcome to Python.org",
                "url": "https://www.python.org/",
                "snippet": "The official Python website.",
            }
        ]

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)
    monkeypatch.setattr(main, "web_search", mock_web_search)

    response = client.post(
        "/api/chat",
        json={
            "message": "Найди в интернете официальный сайт Python и дай одну ссылку.",
            "session_id": "explicit-web-search-test",
        },
    )

    assert response.status_code == 200
    assert any(message.get("role") == "tool" for message in observed_messages)
    assert response.json()["response"].endswith("https://www.python.org/")
    assert "[Python.org]" not in response.json()["response"]


def test_company_questions_use_search_with_the_company_name(client, monkeypatch):
    observed_messages = []
    search_queries = []

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            observed_messages.extend(json["messages"])
            return httpx.Response(
                200,
                json={
                    "message": {
                        "content": "По найденным сведениям, это ООО Торговая группа Союз."
                    }
                },
                request=httpx.Request("POST", url),
            )

    async def mock_web_search(client, query):
        search_queries.append(query)
        return [
            {
                "title": "ООО Торговая группа Союз",
                "url": "https://example.com/company",
                "snippet": "Юридическое лицо с указанным названием.",
            }
        ]

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)
    monkeypatch.setattr(main, "web_search", mock_web_search)

    response = client.post(
        "/api/chat",
        json={
            "message": "Что за компания, ООО Торговая группа Союз?",
            "session_id": "company-lookup-test",
        },
    )

    assert response.status_code == 200
    assert search_queries == ["ООО Торговая группа Союз"]
    assert any(message.get("role") == "tool" for message in observed_messages)
    assert "Не переноси факты с одноимённых или похожих организаций" in (
        observed_messages[0]["content"]
    )
    assert "сверяй не менее двух независимых источников" in observed_messages[0]["content"]
    assert "Не соглашайся автоматически" in observed_messages[0]["content"]
    assert "https://example.com/company" in response.json()["response"]


def test_search_results_are_returned_if_model_refuses_to_use_them(client, monkeypatch):
    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            return httpx.Response(
                200,
                json={"message": {"content": "I cannot search the web."}},
                request=httpx.Request("POST", url),
            )

    async def mock_web_search(client, query):
        return [
            {
                "title": "Welcome to Python.org",
                "url": "https://www.python.org/",
                "snippet": "The official Python website.",
            }
        ]

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)
    monkeypatch.setattr(main, "web_search", mock_web_search)

    response = client.post(
        "/api/chat",
        json={
            "message": "Найди в интернете официальный сайт Python.",
            "session_id": "search-refusal-test",
        },
    )

    assert response.status_code == 200
    assert "I cannot search" not in response.json()["response"]
    assert "https://www.python.org/" in response.json()["response"]


def test_search_does_not_invent_an_answer_when_no_results_are_found(client, monkeypatch):
    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            return httpx.Response(
                200,
                json={"message": {"content": "An invented search answer."}},
                request=httpx.Request("POST", url),
            )

    async def mock_web_search(client, query):
        return []

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)
    monkeypatch.setattr(main, "web_search", mock_web_search)

    response = client.post(
        "/api/chat",
        json={"message": "Найди в интернете неизвестный факт", "session_id": "empty-search-test"},
    )

    assert response.status_code == 200
    assert response.json()["response"] == "Не удалось найти результаты веб-поиска по этому запросу."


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


def test_long_term_memory_is_shared_across_conversations_and_clients(client, monkeypatch):
    captured_payloads = []

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            captured_payloads.append(json)
            return httpx.Response(
                200,
                json={"message": {"content": "Поняла."}},
                request=httpx.Request("POST", url),
            )

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)

    first = client.post(
        "/api/chat",
        json={
            "message": "Мне нравится зелёный чай.",
            "session_id": "memory-first-chat",
            "profile_id": "profile-one",
        },
    )
    second = client.post(
        "/api/chat",
        json={
            "message": "Что мне нравится?",
            "session_id": "memory-second-chat",
            "profile_id": "profile-one",
        },
    )
    other_profile = client.post(
        "/api/chat",
        json={
            "message": "Что ты обо мне помнишь?",
            "session_id": "memory-other-profile",
            "profile_id": "profile-two",
        },
    )

    assert first.status_code == second.status_code == other_profile.status_code == 200
    assert "- Пользователю нравится зелёный чай" in captured_payloads[1]["messages"][0]["content"]
    assert "- Пользователю нравится зелёный чай" in captured_payloads[2]["messages"][0]["content"]


def test_memory_context_keeps_user_preferences_and_responsibilities_about_the_user(
    client,
    monkeypatch,
):
    captured_payload = {}

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            captured_payload.update(json)
            return httpx.Response(
                200,
                json={"message": {"content": "Поняла."}},
                request=httpx.Request("POST", url),
            )

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)
    main.database.add_memories(
        [
            "Мне особенно нравятся EDM и Phonk",
            "Я люблю концерты",
            "У меня есть задача помочь отделу маркетинга",
        ]
    )

    response = client.post(
        "/api/chat",
        json={"message": "Что ты обо мне помнишь?", "session_id": "memory-attribution"},
    )

    assert response.status_code == 200
    system_prompt = captured_payload["messages"][0]["content"]
    assert "- Пользователю особенно нравятся EDM и Phonk" in system_prompt
    assert "- Пользователь любит концерты" in system_prompt
    assert "- У пользователя есть задача помочь отделу маркетинга" in system_prompt
    assert "Все факты ниже описывают пользователя, не тебя" in system_prompt


def test_chat_retrieves_a_link_from_a_previous_conversation(client, monkeypatch):
    captured_payload = {}
    main.database.add_message(
        "old-link-chat",
        "user",
        "Вот ссылка на таблицу с задачами: https://example.com/tasks",
    )
    main.database.add_message("old-link-chat", "assistant", "Сохранила ссылку.")

    class MockAsyncClient:
        def __init__(self, timeout):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def post(self, url, json):
            captured_payload.update(json)
            return httpx.Response(
                200,
                json={"message": {"content": "Это https://example.com/tasks"}},
                request=httpx.Request("POST", url),
            )

    monkeypatch.setattr(main.httpx, "AsyncClient", MockAsyncClient)

    response = client.post(
        "/api/chat",
        json={
            "message": "Какую ссылку на таблицу с задачами я тебе отправлял?",
            "session_id": "new-link-chat",
        },
    )

    assert response.status_code == 200
    system_prompt = captured_payload["messages"][0]["content"]
    assert "Вот ссылка на таблицу с задачами: https://example.com/tasks" in system_prompt
    assert "Не утверждай, что у тебя нет доступа к предыдущим диалогам" in system_prompt


def test_relevant_history_excludes_the_current_conversation(client):
    main.database.add_message(
        "same-chat",
        "user",
        "Вот ссылка на таблицу с задачами: https://example.com/tasks",
    )

    assert main.database.relevant_history(
        "Какую ссылку на таблицу с задачами я тебе отправлял?",
        "same-chat",
    ) == []


def test_user_can_forget_a_saved_memory_without_calling_the_model(client, monkeypatch):
    def fail_if_model_is_called(*args, **kwargs):
        raise AssertionError("A forget command should not call the model.")

    monkeypatch.setattr(main.httpx, "AsyncClient", fail_if_model_is_called)
    main.database.add_memories(["Мне нравится зелёный чай"])

    response = client.post(
        "/api/chat",
        json={
            "message": "Забудь, что мне нравится зелёный чай.",
            "session_id": "memory-forget-chat",
            "profile_id": "profile-one",
        },
    )

    assert response.status_code == 200
    assert response.json()["response"] == "Хорошо, забыла эту информацию."
    assert main.database.memories() == []


def test_memories_from_old_profiles_are_migrated_into_shared_memory(tmp_path):
    database_path = tmp_path / "legacy-memories.db"
    with sqlite3.connect(database_path) as connection:
        connection.execute(
            """
            CREATE TABLE user_memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id TEXT NOT NULL,
                fact TEXT NOT NULL,
                created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                UNIQUE(profile_id, fact)
            )
            """
        )
        connection.executemany(
            "INSERT INTO user_memories(profile_id, fact) VALUES (?, ?)",
            [
                ("windows-profile", "Мне нравится зелёный чай"),
                ("android-profile", "Я люблю настольные игры"),
            ],
        )

    migrated = Database(str(database_path))

    assert migrated.memories() == [
        "Мне нравится зелёный чай",
        "Я люблю настольные игры",
    ]
    with sqlite3.connect(database_path) as connection:
        profiles = connection.execute(
            "SELECT DISTINCT profile_id FROM user_memories"
        ).fetchall()
    assert profiles == [("shared",)]
