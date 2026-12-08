import re
import sqlite3
from pathlib import Path
from uuid import uuid4


SHARED_MEMORY_PROFILE_ID = "shared"
HISTORY_STOP_WORDS = {
    "а", "без", "бы", "в", "во", "вот", "все", "вы", "где", "да", "для",
    "до", "его", "ее", "если", "же", "за", "и", "из", "или", "им", "их",
    "к", "как", "ко", "когда", "кто", "ли", "мне", "мы", "на", "над",
    "не", "него", "нее", "нет", "но", "о", "об", "от", "по", "под",
    "при", "с", "со", "так", "там", "те", "то", "ты", "у", "уже",
    "что", "это", "я", "the", "a", "an", "and", "did", "do", "for",
    "from", "i", "me", "my", "of", "on", "or", "the", "to", "you",
}
HISTORY_TOKEN_PATTERN = re.compile(r"[a-zа-яё0-9]{3,}", re.IGNORECASE)
HISTORY_SUFFIXES = (
    "иями", "ями", "ами", "ией", "иям", "иях", "ого", "ему", "ому",
    "ыми", "ими", "ее", "ие", "ые", "ое", "ая", "яя", "ую", "юю",
    "ов", "ев", "ей", "ам", "ям", "ах", "ях", "ом", "ем", "ой",
    "ий", "ый", "ую", "юю", "а", "я", "ы", "и", "е", "у", "ю",
)


def _history_search_terms(query: str) -> list[str]:
    terms = []
    for token in HISTORY_TOKEN_PATTERN.findall(query.casefold()):
        if token in HISTORY_STOP_WORDS:
            continue
        stem = token
        for suffix in HISTORY_SUFFIXES:
            if stem.endswith(suffix) and len(stem) - len(suffix) >= 4:
                stem = stem[:-len(suffix)]
                break
        if stem not in terms:
            terms.append(stem)
    return terms


def _contains_link(text: str) -> bool:
    return bool(re.search(r"https?://", text, re.IGNORECASE))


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

    def relevant_history(
        self,
        query: str,
        session_id: str,
        limit: int = 8,
    ) -> list[dict[str, str]]:
        terms = _history_search_terms(query)
        link_recall = bool(
            re.search(
                r"\b(?:ссылк\w*|url|link\w*|отправлял\w*|присылал\w*|"
                r"посылал\w*|sent|shared)\b",
                query,
                re.IGNORECASE,
            )
        )
        if not terms and not link_recall:
            return []

        conditions = []
        parameters: list[str] = [session_id]
        for term in terms:
            conditions.append("content LIKE ?")
            parameters.append(f"%{term}%")
            capitalized_term = term[0].upper() + term[1:]
            if capitalized_term != term:
                conditions.append("content LIKE ?")
                parameters.append(f"%{capitalized_term}%")
        if link_recall:
            conditions.extend(
                [
                    "content LIKE '%http://%'",
                    "content LIKE '%https://%'",
                ]
            )

        with self._connect() as connection:
            candidates = connection.execute(
                f"""
                SELECT id, session_id, role, content
                FROM messages
                WHERE session_id != ?
                  AND ({' OR '.join(conditions)})
                ORDER BY id DESC
                LIMIT 500
                """,
                parameters,
            ).fetchall()

            ranked = []
            for row in candidates:
                content = row["content"]
                normalized_content = content.casefold()
                score = sum(term in normalized_content for term in terms)
                if link_recall and _contains_link(content):
                    score += 0.25
                if score:
                    ranked.append((score, row["id"], row["session_id"]))

            ranked.sort(key=lambda item: (item[0], item[1]), reverse=True)
            selected = ranked[: min(3, limit)]
            if not selected:
                return []

            context_rows = {}
            for _, message_id, source_session_id in selected:
                previous_rows = connection.execute(
                    """
                    SELECT id, role, content
                    FROM messages
                    WHERE session_id = ? AND id <= ?
                    ORDER BY id DESC
                    LIMIT 2
                    """,
                    (source_session_id, message_id),
                ).fetchall()
                next_rows = connection.execute(
                    """
                    SELECT id, role, content
                    FROM messages
                    WHERE session_id = ? AND id > ?
                    ORDER BY id
                    LIMIT 1
                    """,
                    (source_session_id, message_id),
                ).fetchall()
                for context_row in [*reversed(previous_rows), *next_rows]:
                    context_rows[context_row["id"]] = {
                        "role": context_row["role"],
                        "content": context_row["content"],
                    }

        ordered_context = [
            context_rows[message_id] for message_id in sorted(context_rows)
        ]
        return ordered_context[-limit:]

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
