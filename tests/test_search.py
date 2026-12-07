from backend.app.search import parse_search_results


def test_parse_search_results_extracts_redirect_url_and_snippet():
    html = """
    <div class="result">
      <a class="result__a"
         href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Farticle">
        Example Article
      </a>
      <a class="result__snippet">A useful summary.</a>
    </div>
    """

    assert parse_search_results(html) == [
        {
            "title": "Example Article",
            "url": "https://example.com/article",
            "snippet": "A useful summary.",
        }
    ]
