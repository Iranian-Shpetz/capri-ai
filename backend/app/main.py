from pathlib import Path
from typing import Annotated

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException, Response
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from .config import Settings
from .db import Database
from .personality import SYSTEM_PROMPT

settings = Settings()
database = Database(settings.database_path)
app = FastAPI(title="Capri AI", version="0.1.0")

ROOT = Path(__file__).resolve().parents[2]
WEB_ROOT = ROOT / "web"


class ChatRequest(BaseModel):
    message: str = Field(min_length=1, max_length=8000)
    session_id: str = Field(default="main", min_length=1, max_length=100)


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
    database.add_message(request.session_id, "user", request.message)
    history = database.history(request.session_id)

    messages = [{"role": "system", "content": SYSTEM_PROMPT}, *history]
    payload = {
        "model": settings.ollama_model,
        "messages": messages,
        "stream": False,
        "options": {
            "num_ctx": 16384,
            "top_p": 0.92,
            "repeat_penalty": 1.05,
            "presence_penalty": 0.3,
        },
    }

    try:
        async with httpx.AsyncClient(timeout=300) as client:
            response = await client.post(
                f"{settings.ollama_base_url.rstrip('/')}/api/chat",
                json=payload,
            )
            response.raise_for_status()
            answer = response.json()["message"]["content"].strip()
    except httpx.HTTPError as exc:
        raise HTTPException(
            status_code=502,
            detail=f"Ollama unavailable or rejected the request: {exc}",
        ) from exc
    except (KeyError, ValueError) as exc:
        raise HTTPException(status_code=502, detail="Ollama returned an invalid response") from exc

    database.add_message(request.session_id, "assistant", answer)
    return ChatResponse(response=answer, session_id=request.session_id)


@app.get("/manifest.json")
async def manifest() -> FileResponse:
    return FileResponse(WEB_ROOT / "manifest.json")


@app.get("/sw.js")
async def service_worker() -> FileResponse:
    return FileResponse(WEB_ROOT / "sw.js", media_type="application/javascript")


app.mount("/", StaticFiles(directory=WEB_ROOT, html=True), name="web")
