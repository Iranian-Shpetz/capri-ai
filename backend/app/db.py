import sqlite3
from pathlib import Path
from uuid import uuid4


SHARED_MEMORY_PROFILE_ID = "shared"


class Database:
    def __init__(self, path: str) -> None:
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._initialize()

    def _connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(self.path)
        connection.row_factory = sqlite3.Row
        return connection

    def _initialize(self) -> None:
        with self._connect() as connection:
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    role TEXT NOT NULL CHECK (role IN ('user', 'assistant')),
                    content TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """
            )
            connection.execute(
                "CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id)"
            )
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS conversations (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL DEFAULT 'Новый диалог',
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """
            )
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS user_memories (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    profile_id TEXT NOT NULL,
                    fact TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE(profile_id, fact)
                )
                """
            )
            connection.execute(
                "CREATE INDEX IF NOT EXISTS idx_memories_profile ON user_memories(profile_id, id)"
            )
            connection.execute(
                """
                INSERT OR IGNORE INTO user_memories(profile_id, fact, created_at)
                SELECT ?, fact, created_at
                FROM user_memories
                """,
                (SHARED_MEMORY_PROFILE_ID,),
            )
            connection.execute(
                "DELETE FROM user_memories WHERE profile_id != ?",
                (SHARED_MEMORY_PROFILE_ID,),
            )
            connection.execute(
                """
                INSERT OR IGNORE INTO conversations(id, title, created_at, updated_at)
                SELECT
                    session_id,
                    COALESCE(
                        (SELECT substr(content, 1, 80)
                         FROM messages first_message
                         WHERE first_message.session_id = grouped.session_id
                           AND first_message.role = 'user'
                         ORDER BY first_message.id
                         LIMIT 1),
                        'Новый диалог'
                    ),
                    MIN(created_at),
                    MAX(created_at)
                FROM messages grouped
                GROUP BY session_id
                """
            )

    def add_message(self, session_id: str, role: str, content: str) -> None:
        with self._connect() as connection:
            connection.execute(
                "INSERT OR IGNORE INTO conversations(id) VALUES (?)",
                (session_id,),
            )
            connection.execute(
                "INSERT INTO messages(session_id, role, content) VALUES (?, ?, ?)",
                (session_id, role, content),
            )
            connection.execute(
                """
                UPDATE conversations
                SET title = CASE
                        WHEN title = 'Новый диалог' AND ? = 'user' THEN substr(?, 1, 80)
                        ELSE title
                    END,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """,
                (role, content, session_id),
            )

    def create_conversation(self) -> dict[str, str]:
        conversation_id = str(uuid4())
        with self._connect() as connection:
            connection.execute(
                "INSERT INTO conversations(id) VALUES (?)",
                (conversation_id,),
            )
            row = connection.execute(
                "SELECT id, title, created_at, updated_at FROM conversations WHERE id = ?",
                (conversation_id,),
            ).fetchone()
        return dict(row)

    def conversations(self) -> list[dict[str, str]]:
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT id, title, created_at, updated_at
                FROM conversations
                ORDER BY updated_at DESC, created_at DESC, id DESC
                """
            ).fetchall()
        return [dict(row) for row in rows]

    def conversation_exists(self, conversation_id: str) -> bool:
        with self._connect() as connection:
            row = connection.execute(
                "SELECT 1 FROM conversations WHERE id = ?",
                (conversation_id,),
            ).fetchone()
        return row is not None

    def conversation_messages(self, conversation_id: str) -> list[dict[str, str]]:
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT role, content, created_at
                FROM messages
                WHERE session_id = ?
                ORDER BY id
                """,
                (conversation_id,),
            ).fetchall()
        return [dict(row) for row in rows]

    def delete_conversation(self, conversation_id: str) -> bool:
        with self._connect() as connection:
            cursor = connection.execute(
                "DELETE FROM conversations WHERE id = ?",
                (conversation_id,),
            )
            if cursor.rowcount == 0:
                return False
            connection.execute(
                "DELETE FROM messages WHERE session_id = ?",
                (conversation_id,),
            )
        return True

    def history(self, session_id: str, limit: int = 30) -> list[dict[str, str]]:
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT role, content
                FROM messages
                WHERE session_id = ?
                ORDER BY id DESC
                LIMIT ?
                """,
                (session_id, limit),
            ).fetchall()
        return [{"role": row["role"], "content": row["content"]} for row in reversed(rows)]

    def memories(self, limit: int = 50) -> list[str]:
        with self._connect() as connection:
            rows = connection.execute(
                """
                SELECT fact
                FROM user_memories
                WHERE profile_id = ?
                ORDER BY id DESC
                LIMIT ?
                """,
                (SHARED_MEMORY_PROFILE_ID, limit),
            ).fetchall()
        return [row["fact"] for row in reversed(rows)]

    def add_memories(self, facts: list[str]) -> None:
        if not facts:
            return
        with self._connect() as connection:
            connection.executemany(
                "INSERT OR IGNORE INTO user_memories(profile_id, fact) VALUES (?, ?)",
                [(SHARED_MEMORY_PROFILE_ID, fact) for fact in facts],
            )
            connection.execute(
                """
                DELETE FROM user_memories
                WHERE profile_id = ?
                  AND id NOT IN (
                      SELECT id FROM user_memories
                      WHERE profile_id = ?
                      ORDER BY id DESC
                      LIMIT 100
                  )
                """,
                (SHARED_MEMORY_PROFILE_ID, SHARED_MEMORY_PROFILE_ID),
            )

    def delete_memories(self, facts: list[str] | None = None) -> int:
        with self._connect() as connection:
            if facts is None:
                cursor = connection.execute(
                    "DELETE FROM user_memories WHERE profile_id = ?",
                    (SHARED_MEMORY_PROFILE_ID,),
                )
                return cursor.rowcount

            rows = connection.execute(
                "SELECT id, fact FROM user_memories WHERE profile_id = ?",
                (SHARED_MEMORY_PROFILE_ID,),
            ).fetchall()
            fact_keys = {fact.casefold() for fact in facts}
            ids = [
                row["id"]
                for row in rows
                if row["fact"].casefold() in fact_keys
            ]
            if not ids:
                return 0
            placeholders = ",".join("?" for _ in ids)
            cursor = connection.execute(
                f"DELETE FROM user_memories WHERE profile_id = ? AND id IN ({placeholders})",
                [SHARED_MEMORY_PROFILE_ID, *ids],
            )
            return cursor.rowcount
