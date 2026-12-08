import json
import re
from datetime import datetime
from pathlib import Path
from typing import Annotated

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException, Response
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from .config import Settings
from .db import Database
from .memory import (
    extract_memories,
    is_forget_all_request,
    is_forget_request,
)
from .personality import build_system_prompt, enforce_feminine_self_reference
from .search import WebSearchError, web_search

settings = Settings()
database = Database(settings.database_path)
app = FastAPI(title="Capri AI", version="0.1.0")

ROOT = Path(__file__).resolve().parents[2]
WEB_ROOT = ROOT / "web"
MAX_WEB_SEARCH_CALLS = 2
WEB_SEARCH_TOOL = {
    "type": "function",
    "function": {
        "name": "web_search",
        "description": (
            "Search and verify public facts using relevant sources. For ambiguous company "
            "names, search the exact legal name and check identifiers; cross-check important "
            "claims with independent sources when available. Cite useful result URLs."
        ),
        "parameters": {
            "type": "object",
            "required": ["query"],
            "properties": {
                "query": {
                    "type": "string",
                    "description": "A concise web search query. Search only for information needed to answer.",
                }
            },
        },
    },
}
SEARCH_REQUEST_PATTERN = re.compile(
    r"\b(?:найди|поищи|проверь|загугли|search|look up|find)\b"
    r"|\bвеб[- ]поиск\b"
    r"|\b(?:в интернете|в сети|онлайн|on the web|online)\b",
    re.IGNORECASE,
)
COMPANY_LOOKUP_PATTERN = re.compile(
    r"\bчто\s+(?:это\s+)?за\s+(?:компан\w*|организац\w*|предприяти\w*)\b"
    r"|\b(?:расскажи|расскажите)\s+(?:мне\s+)?(?:о|про)\s+"
    r"(?:компан\w*|организац\w*|предприяти\w*)\b"
    r"|\bwhat\s+(?:is|company)\b.{0,100}\b(?:company|business|organization)\b"
    r"|\bwho\s+(?:is|are)\b.{0,100}\b(?:company|business|organization)\b",
    re.IGNORECASE,
)
COMPANY_QUESTION_PREFIX_PATTERN = re.compile(
    r"^\s*(?:что\s+(?:это\s+)?за\s+(?:компан\w*|организац\w*|предприяти\w*)|"
    r"(?:расскажи|расскажите)\s+(?:мне\s+)?(?:о|про)\s+"
    r"(?:компан\w*|организац\w*|предприяти\w*))\s*[,;:\-–]?\s*",
    re.IGNORECASE,
)
FRESH_INFORMATION_PATTERN = re.compile(
    r"\b(?:сегодня|сейчас|последн\w*|свеж\w*|актуальн\w*|новост\w*|"
    r"текущ\w*|погод\w*|курс\w*|цен\w*|расписан\w*|"
    r"latest|recent|current|today|news|newest|this week|this month)\b",
    re.IGNORECASE,
)
SEARCH_REFUSAL_PATTERN = re.compile(
    r"(?:не могу.{0,120}(?:искать|поиск|интернет|найти)|"
    r"(?:can't|cannot|do not have|don't have).{0,120}(?:search|browse|internet|web))",
    re.IGNORECASE | re.DOTALL,
)
HISTORY_RECALL_PATTERN = re.compile(
    r"\b(?:помнишь|напомин\w*|отправлял\w*|присылал\w*|посылал\w*|"
    r"говорил\w*|писал\w*|просил\w*|спрашивал\w*|обсуждал\w*|"
    r"упоминал\w*|sent|shared|gave|told|asked|mentioned|showed|"
    r"раньше|прежде|ранее|прошл\w*)\b"
    r"|\b(?:what did i|what have i|do you remember|previous chat|earlier)\b"
    r"|\bкакую?\s+ссылк\w*",
    re.IGNORECASE,
)


class ChatRequest(BaseModel):
    message: str = Field(min_length=1, max_length=8000)
    session_id: str = Field(default="main", min_length=1, max_length=100)
    client_time: datetime | None = None


class ChatResponse(BaseModel):
    response: str
    session_id: str


class ConversationSummary(BaseModel):
    id: str
    title: str
    created_at: str
    updated_at: str


class ConversationMessage(BaseModel):
    role: str
    content: str
    created_at: str


def require_api_key(x_api_key: Annotated[str | None, Header()] = None) -> None:
    if settings.api_key and x_api_key != settings.api_key:
        raise HTTPException(status_code=401, detail="Invalid API key")


def is_current_time_question(message: str) -> bool:
    normalized = " ".join(message.casefold().split())
    return any(
        re.search(pattern, normalized)
        for pattern in (
            r"\bкоторый\s+час\b",
            r"\bсколько\s+(?:сейчас\s+)?времени(?:\s*,?\s*(?:капри|каприкорн))?\s*[?!.]*$",
            r"\bкакое\s+(?:сейчас\s+)?время(?:\s*,?\s*(?:капри|каприкорн))?\s*[?!.]*$",
            r"\bwhat\s+time\s+is\s+it\b",
        )
    )


def should_search_web(message: str) -> bool:
    return bool(
        SEARCH_REQUEST_PATTERN.search(message)
        or COMPANY_LOOKUP_PATTERN.search(message)
        or FRESH_INFORMATION_PATTERN.search(message)
    )


def get_web_search_query(message: str) -> str:
    query = SEARCH_REQUEST_PATTERN.sub(" ", message)
    query = COMPANY_QUESTION_PREFIX_PATTERN.sub("", query)
    query = re.sub(
        r"\b(?:и\s+)?(?:дай|покажи|расскажи|объясни|суммируй|перечисли|"
        r"and\s+(?:give|show|tell|explain|summarize)|provide)\b.*$",
        "",
        query,
        flags=re.IGNORECASE,
    )
    query = " ".join(query.split()).strip(" ,.!?;:")
    return query or message.strip()[:300]


def format_search_results(results: list[dict[str, str]]) -> str:
    lines = ["Нашла результаты в интернете:"]
    for result in results[:3]:
        lines.append(f"\n{result['title']}")
        if result["snippet"]:
            lines.append(result["snippet"])
        lines.append(result["url"])
    return "\n".join(lines)


@app.get("/api/health")
async def health() -> dict[str, str]:
    return {"status": "ok"}


@app.get(
    "/api/conversations",
    response_model=list[ConversationSummary],
    dependencies=[Depends(require_api_key)],
)
async def list_conversations() -> list[dict[str, str]]:
    return database.conversations()


@app.post(
    "/api/conversations",
    response_model=ConversationSummary,
    dependencies=[Depends(require_api_key)],
)
async def create_conversation() -> dict[str, str]:
    return database.create_conversation()


@app.get(
    "/api/conversations/{conversation_id}/messages",
    response_model=list[ConversationMessage],
    dependencies=[Depends(require_api_key)],
)
async def get_conversation_messages(conversation_id: str) -> list[dict[str, str]]:
    if not database.conversation_exists(conversation_id):
        raise HTTPException(status_code=404, detail="Conversation not found")
    return database.conversation_messages(conversation_id)


@app.delete(
    "/api/conversations/{conversation_id}",
    status_code=204,
    dependencies=[Depends(require_api_key)],
)
async def remove_conversation(conversation_id: str) -> Response:
    if not database.delete_conversation(conversation_id):
        raise HTTPException(status_code=404, detail="Conversation not found")
    return Response(status_code=204)


@app.post("/api/chat", response_model=ChatResponse, dependencies=[Depends(require_api_key)])
async def chat(request: ChatRequest) -> ChatResponse:
    current_time = request.client_time or datetime.now().astimezone()
    database.add_message(request.session_id, "user", request.message)
    if is_forget_request(request.message):
        if is_forget_all_request(request.message):
            deleted = database.delete_memories()
            answer = f"Готово, очистила память. Удалила записей: {deleted}."
        else:
            deleted = database.delete_memories(
                extract_memories(request.message),
            )
            answer = (
                "Хорошо, забыла эту информацию."
                if deleted
                else "Не нашла такую запись в памяти."
            )
        database.add_message(request.session_id, "assistant", answer)
        return ChatResponse(response=answer, session_id=request.session_id)

    database.add_memories(extract_memories(request.message))

    if is_current_time_question(request.message):
        answer = f"Сейчас {current_time:%H:%M}."
        database.add_message(request.session_id, "assistant", answer)
        return ChatResponse(response=answer, session_id=request.session_id)

    history = database.history(request.session_id)

    offset = current_time.strftime("%z")
    formatted_offset = f"UTC{offset[:3]}:{offset[3:]}" if offset else "локальное время"
    memory_facts = database.memories()
    history_context = (
        database.relevant_history(request.message, request.session_id)
        if HISTORY_RECALL_PATTERN.search(request.message)
        else []
    )
    system_prompt = build_system_prompt(
        model_name=settings.ollama_model,
        local_time=f"{current_time:%d.%m.%Y %H:%M} ({formatted_offset})",
        memory_facts=memory_facts,
        history_context=history_context,
    )
    messages = [
        {"role": "system", "content": system_prompt},
        *history,
    ]
    payload = {
        "model": settings.ollama_model,
        "messages": messages,
        "stream": False,
        "tools": [WEB_SEARCH_TOOL],
        "options": {
            "num_ctx": 16384,
            "top_p": 0.92,
            "repeat_penalty": 1.05,
            "presence_penalty": 0.3,
        },
    }

    try:
        search_calls = 0
        search_attempted = False
        search_results: list[dict[str, str]] = []
        async with httpx.AsyncClient(timeout=20 * 60) as client:
            if should_search_web(request.message):
                search_attempted = True
                query = get_web_search_query(request.message)
                results = await web_search(client, query)
                search_results.extend(results)
                tool_result = (
                    json.dumps(results, ensure_ascii=False)
                    if results
                    else "No web results found."
                )
                messages.extend(
                    [
                        {
                            "role": "assistant",
                            "content": "",
                            "tool_calls": [
                                {
                                    "type": "function",
                                    "function": {
                                        "index": 0,
                                        "name": "web_search",
                                        "arguments": {"query": query},
                                    },
                                }
                            ],
                        },
                        {
                            "role": "tool",
                            "tool_name": "web_search",
                            "content": tool_result,
                        },
                    ]
                )
                search_calls += 1
                payload["messages"] = messages

            while True:
                response = await client.post(
                    f"{settings.ollama_base_url.rstrip('/')}/api/chat",
                    json=payload,
                )
                response.raise_for_status()
                assistant_message = response.json()["message"]
                if not isinstance(assistant_message, dict):
                    raise ValueError("Ollama returned an invalid message.")

                tool_calls = assistant_message.get("tool_calls") or []
                if not isinstance(tool_calls, list):
                    raise ValueError("Ollama returned invalid tool calls.")
                if not tool_calls:
                    content = assistant_message.get("content", "")
                    if not isinstance(content, str):
                        raise ValueError("Ollama returned an invalid response.")
                    answer = content.strip()
                    break

                if search_calls + len(tool_calls) > MAX_WEB_SEARCH_CALLS:
                    raise HTTPException(
                        status_code=502,
                        detail="Ollama requested too many web searches for one message.",
                    )

                messages.append(assistant_message)
                for tool_call in tool_calls:
                    if not isinstance(tool_call, dict):
                        raise ValueError("Ollama returned an invalid tool call.")
                    function = tool_call.get("function")
                    if not isinstance(function, dict) or function.get("name") != "web_search":
                        raise ValueError("Ollama requested an unsupported tool.")
                    arguments = function.get("arguments")
                    query = arguments.get("query") if isinstance(arguments, dict) else None
                    if not isinstance(query, str):
                        raise ValueError("Ollama returned an invalid web search query.")

                    search_attempted = True
                    results = await web_search(client, query)
                    search_results.extend(results)
                    tool_result = (
                        json.dumps(results, ensure_ascii=False)
                        if results
                        else "No web results found."
                    )
                    messages.append(
                        {
                            "role": "tool",
                            "tool_name": "web_search",
                            "content": tool_result,
                        }
                    )
                    search_calls += 1
                payload["messages"] = messages
    except httpx.HTTPError as exc:
        raise HTTPException(
            status_code=502,
            detail=f"Ollama unavailable or rejected the request: {exc}",
        ) from exc
    except WebSearchError as exc:
        raise HTTPException(status_code=502, detail=f"Web search failed: {exc}") from exc
    except (KeyError, TypeError, ValueError) as exc:
        raise HTTPException(status_code=502, detail="Ollama returned an invalid response") from exc

    if search_attempted and not search_results:
        answer = "Не удалось найти результаты веб-поиска по этому запросу."
    elif search_results:
        if SEARCH_REFUSAL_PATTERN.search(answer):
            answer = format_search_results(search_results)
        elif not any(result["url"] in answer for result in search_results):
            sources = "\n".join(
                f"- {result['title']}: {result['url']}"
                for result in search_results[:3]
            )
            answer = f"{answer}\n\nИсточники:\n{sources}"
        answer = re.sub(r"\[[^\]]+\]\((https?://[^)\s]+)\)", r"\1", answer)

    answer = enforce_feminine_self_reference(answer)
    database.add_message(request.session_id, "assistant", answer)
    return ChatResponse(response=answer, session_id=request.session_id)


@app.get("/manifest.json")
async def manifest() -> FileResponse:
    return FileResponse(WEB_ROOT / "manifest.json")


@app.get("/sw.js")
async def service_worker() -> FileResponse:
    return FileResponse(WEB_ROOT / "sw.js", media_type="application/javascript")


app.mount("/", StaticFiles(directory=WEB_ROOT, html=True), name="web")
