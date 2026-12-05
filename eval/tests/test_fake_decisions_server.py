"""fake_decisions_server: the loopback Decisions API the jev: tests and the `jev` acceptance stage ask. What it
answers and what it records decide what those can prove, so both are pinned here."""
import json
import os
import sys
import tempfile
import threading
import unittest

import module_tmp
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import fake_decisions_server as fds  # noqa: E402

BODY = {"model": "fake/decisions-model", "state": {"goal": "win", "decision": "Choose ONE action"},
        "questions": {
            "decision": {"type": "choice", "instructions": "Which?", "criteria": {"1": "CAST Bolt", "2": "PASS"}},
            "keep": {"type": "noul", "instructions": "Keep?", "criteria": {"true": "Keep.", "false": "Mulligan."}},
            "value": {"type": "score", "instructions": "How good?", "criteria": ["loss", "even", "win"]}}}


def setUpModule():
    module_tmp.isolate(__name__)


class AnswerTest(unittest.TestCase):
    def test_first_and_last_answer_in_the_apis_shapes(self):
        a = fds.answer_request(BODY, "first")["answers"]
        self.assertEqual((a["decision"]["type"], a["decision"]["choice"]), ("choice", "1"))
        self.assertAlmostEqual(sum(a["decision"]["probabilities"].values()), 1.0, places=3)
        self.assertEqual(a["keep"], {"type": "noul", "noul": 0.6})
        self.assertEqual(a["value"]["legend"], {"0": "loss", "1": "even", "2": "win"})
        self.assertEqual(max(a["value"]["probabilities"], key=a["value"]["probabilities"].get), "2")
        b = fds.answer_request(BODY, "last")["answers"]
        self.assertEqual(b["decision"]["choice"], "2")      # a play menu lists PASS last
        self.assertEqual(b["keep"]["noul"], 0.4)
        self.assertLess(b["value"]["score"], a["value"]["score"])

    def test_random_is_seeded_per_request_and_its_choice_is_its_likeliest_key(self):
        one = fds.answer_request(BODY, "random", seed=3)["answers"]
        self.assertEqual(one, fds.answer_request(BODY, "random", seed=3)["answers"])
        self.assertNotEqual(one, fds.answer_request(BODY, "random", seed=4)["answers"])
        p = one["decision"]["probabilities"]
        self.assertEqual(one["decision"]["choice"], max(p, key=p.get))
        self.assertTrue(0 <= one["keep"]["noul"] <= 1)
        exp = sum(int(k) * v for k, v in one["value"]["probabilities"].items())
        self.assertAlmostEqual(one["value"]["score"], exp, places=3)
        # A different state draws differently: two asks do not share their draws.
        other = dict(BODY, state={"goal": "win", "decision": "another"})
        self.assertNotEqual(one, fds.answer_request(other, "random", seed=3)["answers"])

    def test_what_the_api_would_refuse_is_refused(self):
        for bad in ({"state": {}, "questions": BODY["questions"]},
                    {"model": "m", "questions": BODY["questions"]},
                    {"model": "m", "state": {}, "questions": {}},
                    {"model": "m", "state": {}, "questions": {"q": {"type": "choice", "criteria": {}}}},
                    {"model": "m", "state": {}, "questions": {"q": {"type": "noul", "criteria": {"yes": "y"}}}},
                    {"model": "m", "state": {}, "questions": {"q": {"type": "score", "criteria": {"0": "x"}}}},
                    {"model": "m", "state": {}, "questions": {"q": {"type": "rank"}}}):
            with self.assertRaises(ValueError, msg=bad):
                fds.answer_request(bad)

    def test_a_choice_past_the_apis_255_keys_is_refused_as_the_api_does(self):
        big = {"model": "m", "state": {}, "questions": {"q": {"type": "choice", "criteria": {"k%d" % i: "x" for i in range(256)}}}}
        with self.assertRaises(fds.TooLong):
            fds.answer_request(big)
        big["questions"]["q"]["criteria"].pop("k0")
        self.assertEqual(fds.answer_request(big)["answers"]["q"]["type"], "choice")

    def test_usage_is_billed_on_the_request_size(self):
        r = fds.answer_request(BODY, usd_per_mtok=0.042)
        self.assertGreater(r["usage"]["input_tokens"], 10)
        self.assertEqual(r["usage"]["output_tokens"], 0)
        self.assertAlmostEqual(r["usage"]["cost"], r["usage"]["input_tokens"] * 0.042e-6, places=12)
        self.assertEqual(fds.answer_request(BODY)["usage"]["cost"], 0)


class ServerTest(unittest.TestCase):
    def serve(self, *argv):
        log = tempfile.NamedTemporaryFile("w", suffix=".jsonl", delete=False).name
        self.addCleanup(os.unlink, log)
        srv = fds.serve(fds.parser().parse_args(list(argv) + ["--log", log]))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        return "http://127.0.0.1:%d" % srv.server_address[1], log

    @staticmethod
    def post(url, body, headers=None):
        req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                     headers=dict({"Content-Type": "application/json"}, **(headers or {})))
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_every_request_is_recorded_whole_and_answered(self):
        base, log = self.serve("--policy", "first")
        status, out = self.post(base + "/api/alpha/decisions", BODY)
        self.assertEqual(status, 200)
        self.assertEqual(out["answers"]["decision"]["choice"], "1")
        rows = [json.loads(l) for l in open(log)]
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["state"], BODY["state"])
        self.assertEqual(rows[0]["questions"], BODY["questions"])
        self.assertEqual(rows[0]["answers"], out["answers"])
        self.assertFalse(rows[0]["has_authorization"])
        self.assertGreater(rows[0]["state_bytes"], 0)

    def test_a_key_another_path_or_a_forced_error_is_refused_and_logged(self):
        base, log = self.serve()
        self.assertEqual(self.post(base + "/api/alpha/decisions", BODY, {"Authorization": "Bearer x"})[0], 401)
        self.assertEqual(self.post(base + "/api/v1/chat/completions", BODY)[0], 404)
        self.assertEqual(self.post(base + "/api/alpha/decisions", {"model": "m"})[0], 400)
        rows = [json.loads(l) for l in open(log)]
        self.assertEqual([r["status"] for r in rows], [401, 404, 400])
        base2, _ = self.serve("--http-error", "402")
        self.assertEqual(self.post(base2 + "/api/alpha/decisions", BODY)[0], 402)


if __name__ == "__main__":
    unittest.main()
