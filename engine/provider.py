"""OpenAI-compatible profile checks with credential-safe diagnostics."""
import json
import os
import socket
import ssl
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def provider_operation(operation):
    base = os.environ.get("OPENAI_BASE_URL", "").rstrip("/")
    key = os.environ.get("OPENAI_API_KEY")
    model = os.environ.get("OPENAI_MODEL")
    endpoint = "/models" if operation == "provider-models" else "/chat/completions"
    failure = {"state": "failed", "endpoint": endpoint}
    try:
        url = urlsplit(base)
        if url.scheme != "https" or not url.hostname or url.username is not None or url.query or url.fragment:
            return {**failure, "error": "provider-url"}
        if not key:
            return {**failure, "error": "provider-key"}
        data = None
        if operation != "provider-models":
            if not model:
                return {**failure, "error": "provider-model"}
            data = json.dumps({"model": model, "messages": [
                {"role": "user", "content": "Reply with OK."}
            ], "max_tokens": 32}).encode()
        request = Request(base + endpoint, data=data, headers={
            "Authorization": "Bearer " + key, "Content-Type": "application/json",
        })
        timeout = min(600, max(1, int(os.environ.get("GRAPHIFY_API_TIMEOUT", "60"))))
        with build_opener(NoRedirect()).open(request, timeout=timeout) as response:
            payload = json.loads(response.read(2_000_001))
    except HTTPError as error:
        error.close()
        return {**failure, "error": "provider-http", "http_status": error.code}
    except (URLError, OSError) as error:
        reason = getattr(error, "reason", error)
        category = ("provider-timeout" if isinstance(reason, TimeoutError)
                    else "provider-tls" if isinstance(reason, ssl.SSLError)
                    else "provider-dns" if isinstance(reason, socket.gaierror)
                    else "provider-network")
        return {**failure, "error": category}
    except (ValueError, UnicodeError):
        return {**failure, "error": "provider-response"}
    if not isinstance(payload, dict):
        return {**failure, "error": "provider-response"}
    if operation == "provider-models":
        rows = payload.get("data")
        if not isinstance(rows, list):
            return {**failure, "error": "provider-response"}
        models = sorted({row["id"] for row in rows if isinstance(row, dict)
                         and isinstance(row.get("id"), str) and 0 < len(row["id"]) <= 256
                         and row["id"].isprintable() and key not in row["id"]})
        if not models:
            return {**failure, "error": "provider-empty"}
        return {"state": "ok", "models": models[:2000]}
    if not payload.get("choices"):
        return {**failure, "error": "provider-response"}
    return {"state": "ok"}
