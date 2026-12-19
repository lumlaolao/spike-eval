#!/usr/bin/env python3
"""Random decks from Forge's whole card pool for the free gauntlet (eval/keyword_gauntlet.sh, GAUNTLET_DECKS).

The keyword gauntlet's 29 decks (eval/gauntlet/) reach 564 cards; Forge has about 34,000 card scripts. This writes
N decks of the gauntlet's shape (20 distinct nonland cards, two copies each, and four of each basic land), sampled
by seed from the cards a normal constructed game can hold, without replacement across the decks, so a block of 40
decks plays 800 new cards:

    python3 eval/gauntlet_decks.py --forge /root/forge --seed fz1 --decks 40 --out DIR
    GAUNTLET_DECKS=DIR GAUNTLET_BUILD=<acceptance OUT> bash eval/keyword_gauntlet.sh <run-dir> 4

The pool is every card printed in a paper set of a normal kind (an edition file's Type= in PAPER_TYPES: no un-set,
no Alchemy or other online-only set, no promo-only card) whose script's faces carry no excluded type (EXCLUDED_TYPES:
schemes, planes, vanguards, conspiracies, dungeons, attractions, contraptions, stickers, tokens), whose front face is
not a land, that the keyword gauntlet does not already hold (eval/gauntlet/*.txt) and that is not in EXCLUDED_NAMES.
DIR/manifest.json records the seed, the pool size, what was excluded and every deck's cards, so a run repeats.
Standard library only.
"""
import argparse
import glob
import json
import os
import random
import re
import sys

PAPER_TYPES = {"Core", "Expansion", "Starter", "Reprint", "Duel_Deck", "Commander", "Draft", "Boxed_Set",
               "Collector_Edition"}
EXCLUDED_TYPES = {"Scheme", "Plane", "Phenomenon", "Vanguard", "Conspiracy", "Dungeon", "Attraction", "Contraption",
                  "Sticker", "Token", "Emblem", "Hero"}
# Cards that cannot make a fair free game, each with its reason.
EXCLUDED_NAMES = {
    "1996 World Champion": "its discard-your-hand search can be activated with an empty hand forever "
                           "(eval/keyword_gauntlet.sh header)",
}
BASICS = ("Plains", "Island", "Swamp", "Mountain", "Forest")
NONLAND_PER_DECK = 20
CARD_LINE = re.compile(r"^\S+\s+[A-Z]\s+(.+?)(?:\s+@.*)?$")


def edition_cards(forge):
    """{card name: True} for the names in the [cards] section of every paper-type edition, plus the counts of the
    edition types left out."""
    names, skipped = set(), {}
    for path in sorted(glob.glob(os.path.join(forge, "forge-gui", "res", "editions", "*.txt"))):
        with open(path, encoding="utf-8", errors="replace") as f:
            text = f.read()
        m = re.search(r"^Type=(\S+)", text, re.M)
        kind = m.group(1) if m else "?"
        if kind not in PAPER_TYPES:
            skipped[kind] = skipped.get(kind, 0) + 1
            continue
        section = None
        for line in text.splitlines():
            line = line.strip()
            if line.startswith("["):
                section = line.lower()
                continue
            if section == "[cards]":
                cm = CARD_LINE.match(line)
                if cm:
                    names.add(cm.group(1).strip())
    return names, skipped


def card_scripts(forge):
    """{front-face name: (front-face types, every face's types)} from Forge's card scripts."""
    scripts = {}
    for path in glob.glob(os.path.join(forge, "forge-gui", "res", "cardsfolder", "*", "*.txt")):
        with open(path, encoding="utf-8", errors="replace") as f:
            text = f.read()
        names = re.findall(r"^Name:(.+)$", text, re.M)
        types = [t.split() for t in re.findall(r"^Types:(.+)$", text, re.M)]
        if names and types:
            scripts[names[0].strip()] = (set(types[0]), set(w for t in types for w in t))
    return scripts


def covered(repo):
    """Card names the keyword gauntlet's decks already hold."""
    names = set()
    for path in glob.glob(os.path.join(repo, "eval", "gauntlet", "*.txt")):
        with open(path, encoding="utf-8") as f:
            for line in f:
                m = re.match(r"^\s*(\d+)\s+(.+?)\s*$", line)
                if m:
                    names.add(m.group(2))
    return names


def pool(forge, repo):
    """(sorted eligible names, {reason: count})."""
    printed, skipped_kinds = edition_cards(forge)
    scripts = card_scripts(forge)
    have = covered(repo)
    excluded = {"edition types left out (files)": skipped_kinds, "no script": 0, "excluded type": 0,
                "land front face": 0, "in eval/gauntlet": 0, "excluded by name": 0}
    out = []
    for name in sorted(printed):
        front = name.split(" // ")[0].strip()
        if front not in scripts:
            excluded["no script"] += 1
            continue
        front_types, all_types = scripts[front]
        if all_types & EXCLUDED_TYPES:
            excluded["excluded type"] += 1
        elif "Land" in front_types:
            excluded["land front face"] += 1
        elif name in have or front in have:
            excluded["in eval/gauntlet"] += 1
        elif name in EXCLUDED_NAMES or front in EXCLUDED_NAMES:
            excluded["excluded by name"] += 1
        else:
            out.append(name)
    return out, excluded


def decks(names, seed, n):
    """n lists of NONLAND_PER_DECK names drawn from names by seed, without replacement while the pool lasts."""
    rng = random.Random(str(seed))
    bag, out = [], []
    for _ in range(n):
        if len(bag) < NONLAND_PER_DECK:
            bag = list(names)
            rng.shuffle(bag)
        out.append(sorted(bag[-NONLAND_PER_DECK:]))
        del bag[-NONLAND_PER_DECK:]
    return out


def deck_text(cards):
    return "".join("2 %s\n" % c for c in cards) + "".join("4 %s\n" % b for b in BASICS)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--forge", default=os.environ.get("FORGE_HOME") or os.path.expanduser("~/code/forge"))
    ap.add_argument("--seed", required=True)
    ap.add_argument("--decks", type=int, default=40)
    ap.add_argument("--out", required=True)
    ap.add_argument("--prefix", default="fz", help="deck file names: <prefix>00.txt, ...")
    a = ap.parse_args(argv)
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    names, excluded = pool(a.forge, repo)
    if len(names) < NONLAND_PER_DECK or a.decks < 2:
        sys.exit("pool of %d cards, %d decks: need %d cards and two decks" % (len(names), a.decks, NONLAND_PER_DECK))
    os.makedirs(a.out, exist_ok=True)
    drawn = decks(names, a.seed, a.decks)
    width = max(2, len(str(a.decks - 1)))
    manifest = {"seed": a.seed, "pool": len(names), "excluded": excluded, "excluded_names": EXCLUDED_NAMES,
                "decks": {}}
    for i, cards in enumerate(drawn):
        tag = "%s%0*d" % (a.prefix, width, i)
        with open(os.path.join(a.out, tag + ".txt"), "w", encoding="utf-8") as f:
            f.write(deck_text(cards))
        manifest["decks"][tag] = cards
    with open(os.path.join(a.out, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=1, ensure_ascii=False)
    print("pool %d cards; %d decks in %s (seed %s)" % (len(names), a.decks, a.out, a.seed))


if __name__ == "__main__":
    main()
