#!/usr/bin/env python3
"""A policy behind an OpenAI-compatible server on this machine (vLLM, SGLang, llama.cpp, a trainer's own):

    RL_BASE_URL=http://127.0.0.1:8000/v1 RL_MODEL=my-model python3 eval/rl/rollout.py \\
        --policy endpoint_policy:policy --puzzle runs/rl/pools/train-v1 --group-size 8 --jobs 4 --out runs/rl/r.jsonl

Loopback only: the game state never leaves the machine, and no key is sent. A server on a GPU box is reached
through an ssh tunnel (`ssh -L 8000:127.0.0.1:8000 box`). RL_TEMPERATURE (default 1.0) and RL_MAX_TOKENS (2048)
are the sampling settings. The request is the harness's own: its messages, its tools and tool_choice "auto", so a model
trains on the prompt the benchmark gives it. RL_FORCE_ANSWER=1 forces the `answer` call, for a base model that does not
call tools yet; the benchmark never does that for it.

A reply with no readable `answer` call is passed on as an empty answer, which the engine refuses: the harness asks
once more, and a second bad reply makes the episode invalid (never trained on), as it does for a benchmark model.
"""
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # eval/, for evalpath, which adds eval/rl
import evalpath  # noqa: E402,F401

LOOPBACK = ("127.0.0.1", "localhost", "::1")


class EndpointError(RuntimeError):
    pass


def _settings():
    base = os.environ.get("RL_BASE_URL", "").rstrip("/")
    if not base or not os.environ.get("RL_MODEL"):
        raise EndpointError("set RL_BASE_URL (http://127.0.0.1:<port>/v1) and RL_MODEL")
    if urlparse(base).hostname not in LOOPBACK:
        raise EndpointError("RL_BASE_URL must be on this machine (loopback); reach a remote server through a tunnel")
    return base


def arguments(reply):
    """The `answer` call's arguments in a chat completion, or {} when it holds none that can be read."""
    try:
        calls = reply["choices"][0]["message"].get("tool_calls") or []
        args = next(c["function"]["arguments"] for c in calls if c["function"]["name"] == "answer")
        args = json.loads(args) if isinstance(args, str) else args
        return args if isinstance(args, dict) else {}
    except (KeyError, IndexError, TypeError, ValueError, StopIteration, AttributeError):
        return {}


def policy(obs, timeout_s=280):
    body = {"model": os.environ.get("RL_MODEL"), "messages": obs["messages"],
            "temperature": float(os.environ.get("RL_TEMPERATURE", "1.0")),
            "max_tokens": int(os.environ.get("RL_MAX_TOKENS", "2048")),
            "tools": obs["tools"], "tool_choice": "auto"}   # as the benchmark asks a model that is not OpenAI's
    if os.environ.get("RL_FORCE_ANSWER") == "1":
        body["tool_choice"] = {"type": "function", "function": {"name": "answer"}}
    req = urllib.request.Request(_settings() + "/chat/completions", json.dumps(body).encode("utf-8"),
                                 {"Content-Type": "application/json"})
    try:   # no proxy: a loopback address must not be handed to one
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=timeout_s) as r:
            return arguments(json.load(r))
    except (urllib.error.URLError, OSError, ValueError) as e:   # a dead server is not a bad answer: stop the run
        raise EndpointError("no reply from RL_BASE_URL: %s" % e)
