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


def format_memory_fact_for_prompt(fact: str) -> str:
    fact = fact.strip()

    match = re.match(
        r"^мне\s+((?:(?:очень|особенно)\s+)?)(не\s+)?(нравится|нравятся)\s+",
        fact,
        re.IGNORECASE,
    )
    if match:
        return (
            f"Пользователю {match.group(1)}{match.group(2) or ''}"
            f"{match.group(3).lower()} {fact[match.end():]}"
        )

    match = re.match(r"^я\s+((?:(?:очень|особенно)\s+)?)(не\s+)?", fact, re.IGNORECASE)
    if match:
        verb_match = re.match(
            r"(люблю|обожаю|предпочитаю|увлекаюсь|работаю|живу)\s+",
            fact[match.end():],
            re.IGNORECASE,
        )
        if verb_match:
            third_person_verbs = {
                "люблю": "любит",
                "обожаю": "обожает",
                "предпочитаю": "предпочитает",
                "увлекаюсь": "увлекается",
                "работаю": "работает",
                "живу": "живёт",
            }
            verb = third_person_verbs[verb_match.group(1).lower()]
            rest = fact[match.end() + verb_match.end():]
            return (
                f"Пользователь {match.group(1)}{match.group(2) or ''}"
                f"{verb} {rest}"
            )

    match = re.match(r"^меня\s+зовут\s+", fact, re.IGNORECASE)
    if match:
        return f"Пользователя зовут {fact[match.end():]}"

    match = re.match(r"^у\s+меня\s+есть\s+", fact, re.IGNORECASE)
    if match:
        return f"У пользователя есть {fact[match.end():]}"

    return fact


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
