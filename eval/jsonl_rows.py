"""Read a game log (JSONL) and count the rows that do not parse.

A game killed mid-write ends in a half row; skipping it silently made a cut log read as a clean, shorter game.
read_rows keeps every row that parses (dicts or not, in file order, with its 1-based line number) and counts the rest,
so each review tool can say the log is cut. A blank line is not a row.
"""
import json


def read_rows(path):
    """([(line_number, row), ...], unreadable): the parsed rows of `path` and how many non-blank lines did not parse."""
    rows, unreadable = [], 0
    with open(path, errors="replace") as f:
        for n, line in enumerate(f, 1):
            if not line.strip():
                continue
            try:
                rows.append((n, json.loads(line)))
            except ValueError:
                unreadable += 1
    return rows, unreadable
