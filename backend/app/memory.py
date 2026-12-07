import re


MEMORY_PATTERNS = (
    re.compile(
        r"\bмне\s+(?:(?:очень|особенно)\s+)?(?:не\s+)?нрав(?:ится|ятся)\s+[^.!?\n;]{1,200}",
        re.IGNORECASE,
    ),
    re.compile(
        r"\bя\s+(?:(?:очень|особенно)\s+)?(?:не\s+)?(?:люблю|обожаю|предпочитаю|увлекаюсь|работаю|живу)\s+[^.!?\n;]{1,200}",
        re.IGNORECASE,
    ),
    re.compile(r"\bменя\s+зовут\s+[^.!?\n;]{1,100}", re.IGNORECASE),
    re.compile(r"\bу\s+меня\s+есть\s+[^.!?\n;]{1,200}", re.IGNORECASE),
)
SENSITIVE_CONTENT_PATTERN = re.compile(
    r"\b(?:парол\w*|password|api[\s_-]?key|токен|token|секрет\w*)\b",
    re.IGNORECASE,
)
FORGET_ALL_PATTERN = re.compile(
    r"^\s*(?:забудь\s+(?:всё|все|всё\s+обо\s+мне|все\s+обо\s+мне)|"
    r"очисти\s+(?:всю\s+)?память|удали\s+(?:всю\s+)?память|"
    r"forget\s+(?:everything|all)|clear\s+(?:my\s+)?memory)\s*[.!]*$",
    re.IGNORECASE,
)
FORGET_REQUEST_PATTERN = re.compile(
    r"^\s*(?:забудь|удали\s+из\s+памяти|forget)\b",
    re.IGNORECASE,
)


def extract_memories(message: str) -> list[str]:
    if SENSITIVE_CONTENT_PATTERN.search(message):
        return []

    facts = []
    for pattern in MEMORY_PATTERNS:
        for match in pattern.finditer(message):
            fact = match.group().strip().rstrip(" ,")
            if fact:
                facts.append(fact[0].upper() + fact[1:])
    return list(dict.fromkeys(facts))[:5]


def is_forget_request(message: str) -> bool:
    return bool(
        FORGET_REQUEST_PATTERN.search(message)
        or is_forget_all_request(message)
    )


def is_forget_all_request(message: str) -> bool:
    return bool(FORGET_ALL_PATTERN.fullmatch(message))
