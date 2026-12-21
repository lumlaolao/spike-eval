#!/usr/bin/env python3
"""Tests for eval/rl/endpoint_policy.py against a small server in this process.

    python3 eval/tests/test_endpoint_policy.py
"""
import json
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eval"))
import evalpath  # noqa: E402,F401
import endpoint_policy  # noqa: E402

OBS = {"messages": [{"role": "user", "content": "q"}], "tools": [{"type": "function", "function": {"name": "answer"}},
                                                                  {"type": "function", "function": {"name": "set_plan"}}]}


def reply(arguments, name="answer"):
    return {"choices": [{"message": {"tool_calls": [{"function": {"name": name, "arguments": arguments}}]}}]}


class PolicyTest(unittest.TestCase):
    def serve(self, answer, status=200):
        seen = self.seen = []

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                seen.append((self.path, self.headers, json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                data = json.dumps(answer).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
        srv = HTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        self.settings(RL_BASE_URL="http://127.0.0.1:%d/v1" % srv.server_port, RL_MODEL="m", RL_TEMPERATURE="0.5",
                      OPENROUTER_API_KEY="sk-secret")

    def settings(self, **env):
        patch = mock.patch.dict("os.environ", env)
        patch.start()
        self.addCleanup(patch.stop)

    def test_the_answer_call_is_the_action_and_the_request_is_the_harnesss(self):
        self.serve(reply('{"option": 3}'))
        self.assertEqual(endpoint_policy.policy(OBS), {"option": 3})
        path, headers, body = self.seen[0]
        self.assertEqual((path, body["messages"], body["temperature"]), ("/v1/chat/completions", OBS["messages"], 0.5))
        self.assertEqual((body["tools"], body["tool_choice"]), (OBS["tools"], "auto"))
        self.assertIsNone(headers.get("Authorization"))
        self.assertNotIn("sk-secret", json.dumps(body) + str(headers))

    def test_the_answer_call_is_forced_only_when_asked(self):
        self.serve(reply('{"option": 3}'))
        self.settings(RL_FORCE_ANSWER="1")
        endpoint_policy.policy(OBS)
        self.assertEqual(self.seen[0][2]["tool_choice"]["function"], {"name": "answer"})

    def test_an_unreadable_reply_is_an_empty_answer(self):
        for bad in (reply("{not json"), reply("[1]"), reply("{}", name="other"), {"choices": []}, {},
                    {"choices": [{"message": {"content": "I pass", "tool_calls": None}}]}):
            self.assertEqual(endpoint_policy.arguments(bad), {}, bad)

    def test_a_server_error_stops_the_run(self):
        self.serve({"error": "x"}, status=500)
        with self.assertRaises(endpoint_policy.EndpointError):
            endpoint_policy.policy(OBS)

    def test_only_a_server_on_this_machine_is_asked(self):
        for url in ("https://openrouter.ai/api/v1", "http://10.0.0.5:8000/v1", ""):
            self.settings(RL_BASE_URL=url, RL_MODEL="m")
            with self.assertRaises(endpoint_policy.EndpointError):
                endpoint_policy.policy(OBS)


if __name__ == "__main__":
    unittest.main()
