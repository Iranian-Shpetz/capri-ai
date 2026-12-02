# Capri AI

Локальный AI-компаньон с общим бэкендом для ПК и Android-клиентов.

## Архитектура

- FastAPI: единый API для Windows-, Android- и PWA-клиентов
- Ollama: локальная языковая модель
- SQLite: общая история разговоров
- Docker Compose: воспроизводимый запуск
- Tailscale: приватный доступ с других сетей

## Быстрый запуск без Docker

```powershell
python -m venv .venv
.\\.venv\\Scripts\\Activate.ps1
pip install -e .
copy .env.example .env
uvicorn backend.app.main:app --reload --host 0.0.0.0 --port 8000
```

Установите модель Ollama:

```powershell
ollama pull qwen2.5:14b
```

Откройте `http://localhost:8000`.

## Docker

```powershell
docker compose up --build -d
docker compose exec ollama ollama pull qwen2.5:14b
```

Для внешнего доступа используйте Tailscale на ПК и смартфоне. Не открывайте порт
8000 в интернет без API-ключа.

## Клиенты

- `desktop/` — WinUI 3 для Windows.
- `android/` — Kotlin и Jetpack Compose для Android.

Оба клиента отправляют API-ключ в заголовке `X-API-Key`. Значение задаётся в
`API_KEY` бэкенда и хранится локально на каждом устройстве вне исходного кода.

История диалогов хранится на сервере: Windows- и Android-клиенты могут открыть
общие диалоги, создать новые и удалить ненужные. Удаление диалога удаляет его
сообщения на сервере, поэтому он исчезает и на остальных устройствах.
