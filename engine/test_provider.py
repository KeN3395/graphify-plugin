import io
import json
import os
import unittest
from urllib.error import HTTPError, URLError
from unittest.mock import patch

from provider import provider_operation


class ProviderTest(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, {"OPENAI_BASE_URL": "https://example.invalid/v1",
                                      "OPENAI_API_KEY": "fixture-key", "OPENAI_MODEL": "fixture"})
        env.start()
        self.addCleanup(env.stop)
        opener = patch("provider.build_opener")
        self.opener = opener.start().return_value
        self.addCleanup(opener.stop)

    def test_models_use_authenticated_get_and_return_unique_ids(self):
        self.opener.open.return_value.__enter__.return_value.read.return_value = json.dumps({
            "data": [{"id": "qwen"}, {"id": "another"}, {"id": "qwen"}, {"id": "fixture-key"}],
        }).encode()
        self.assertEqual(provider_operation("provider-models")["models"], ["another", "qwen"])
        request = self.opener.open.call_args.args[0]
        self.assertEqual(request.get_method(), "GET")
        self.assertEqual(request.full_url, "https://example.invalid/v1/models")
        self.assertEqual(request.get_header("Authorization"), "Bearer fixture-key")

    def test_forbidden_displays_status_without_provider_response_or_key(self):
        self.opener.open.side_effect = HTTPError("https://example.invalid", 403, "fixture-key", {}, io.BytesIO())
        self.assertEqual(provider_operation("provider-models"), {
            "state": "failed", "endpoint": "/models", "error": "provider-http", "http_status": 403,
        })

    def test_timeout_is_reported_for_model_test(self):
        self.opener.open.side_effect = URLError(TimeoutError())
        self.assertEqual(provider_operation("test-provider")["error"], "provider-timeout")
        request = self.opener.open.call_args.args[0]
        self.assertEqual(request.get_method(), "POST")
        self.assertEqual(json.loads(request.data)["model"], "fixture")
