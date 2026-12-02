from pathlib import Path
from typing import Annotated

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException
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


def require_api_key(x_api_key: Annotated[str | None, Header()] = None) -> None:
    if settings.api_key and x_api_key != settings.api_key:
        raise HTTPException(status_code=401, detail="Invalid API key")


@app.get("/api/health")
async def health() -> dict[str, str]:
    return {"status": "ok"}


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
