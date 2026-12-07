from urllib.parse import parse_qs, urlsplit

import httpx
from bs4 import BeautifulSoup

DUCKDUCKGO_HTML_URL = "https://html.duckduckgo.com/html/"
MAX_RESULTS = 5


class WebSearchError(Exception):
    pass


def parse_search_results(html: str, limit: int = MAX_RESULTS) -> list[dict[str, str]]:
    if limit <= 0:
        return []

    soup = BeautifulSoup(html, "html.parser")
    results: list[dict[str, str]] = []
    seen_urls: set[str] = set()

    for item in soup.select(".result"):
        link = item.select_one(".result__a")
        if link is None:
            continue

        title = " ".join(link.stripped_strings)
        href = link.get("href")
        if not title or not isinstance(href, str):
            continue

        try:
            parsed_url = urlsplit(f"https:{href}" if href.startswith("//") else href)
            if (
                parsed_url.hostname in {"duckduckgo.com", "www.duckduckgo.com"}
                and parsed_url.path == "/l/"
            ):
                href = parse_qs(parsed_url.query).get("uddg", [""])[0]
            result_url = urlsplit(href)
        except ValueError:
            continue
        if (
            result_url.scheme not in {"http", "https"}
            or href in seen_urls
            or len(href) > 2000
        ):
            continue

        snippet_element = item.select_one(".result__snippet")
        snippet = " ".join(snippet_element.stripped_strings) if snippet_element else ""
        results.append(
            {
                "title": title[:300],
                "url": href,
                "snippet": snippet[:800],
            }
        )
        seen_urls.add(href)
        if len(results) >= limit:
            break

    return results


async def web_search(client: httpx.AsyncClient, query: str) -> list[dict[str, str]]:
    query = " ".join(query.split())
    if not query:
        raise WebSearchError("Search query is empty.")
    if len(query) > 300:
        raise WebSearchError("Search query is too long.")

    try:
        response = await client.get(
            DUCKDUCKGO_HTML_URL,
            params={"q": query},
            headers={"User-Agent": "Mozilla/5.0 (compatible; CapriAI/1.0)"},
            timeout=15,
            follow_redirects=True,
        )
        response.raise_for_status()
    except httpx.HTTPError as exc:
        raise WebSearchError(f"DuckDuckGo request failed: {exc}") from exc

    results = parse_search_results(response.text)
    if not results and "captcha" in response.text.casefold():
        raise WebSearchError("DuckDuckGo returned a CAPTCHA instead of search results.")
    return results
