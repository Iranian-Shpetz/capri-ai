const form = document.querySelector("#chat-form");
const input = document.querySelector("#message");
const send = document.querySelector("#send");
const messages = document.querySelector("#messages");
const status = document.querySelector("#status");
const sessionId = crypto.randomUUID();

function addMessage(role, content) {
  const element = document.createElement("article");
  element.className = `message ${role}`;
  element.textContent = content;
  messages.append(element);
  messages.scrollTop = messages.scrollHeight;
}

async function checkHealth() {
  try {
    const response = await fetch("/api/health");
    const data = await response.json();
    status.textContent = data.status === "ok" ? "Онлайн" : "Недоступна";
    status.className = `status ${data.status === "ok" ? "online" : "offline"}`;
  } catch {
    status.textContent = "Офлайн";
    status.className = "status offline";
  }
}

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  const message = input.value.trim();
  if (!message) return;

  addMessage("user", message);
  input.value = "";
  send.disabled = true;

  try {
    const response = await fetch("/api/chat", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        message,
        session_id: sessionId,
      }),
    });
    if (!response.ok) throw new Error(await response.text());
    const data = await response.json();
    addMessage("assistant", data.response);
  } catch (error) {
    addMessage("assistant", `Не могу сейчас ответить: ${error.message}`);
  } finally {
    send.disabled = false;
    input.focus();
  }
});

checkHealth();
setInterval(checkHealth, 30000);

if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("/sw.js").catch(() => {});
}
