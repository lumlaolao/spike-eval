#!/usr/bin/env python3
"""eval/gauntlet_decks.py: random gauntlet decks from Forge's card pool, repeatable by seed."""
import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import gauntlet_decks as gd  # noqa: E402


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def fake_forge(root, n=60):
    """A Forge tree with n normal creatures, a land, an un-set card, a scheme, a token and a promo-only card."""
    res = os.path.join(root, "forge-gui", "res")
    cards = ["%d R Card %02d @Artist" % (i, i) for i in range(n)]
    cards += ["90 C Some Land", "91 R Big Scheme", "92 C Goblin Token Card", "93 U Split A // Split B"]
    write(os.path.join(res, "editions", "Set.txt"), "[metadata]\nType=Expansion\n[cards]\n" + "\n".join(cards)
          + "\n[tokens]\n1 Not A Card\n")
    write(os.path.join(res, "editions", "Un.txt"), "[metadata]\nType=Funny\n[cards]\n1 R Silly Card\n")
    write(os.path.join(res, "editions", "Promo.txt"), "[metadata]\nType=Promo\n[cards]\n1 R Promo Only\n")
    script = os.path.join(res, "cardsfolder", "x", "%s.txt")
    for i in range(n):
        write(script % ("c%d" % i), "Name:Card %02d\nTypes:Creature Bear\n" % i)
    write(script % "land", "Name:Some Land\nTypes:Land\n")
    write(script % "scheme", "Name:Big Scheme\nTypes:Ongoing Scheme\n")
    write(script % "tok", "Name:Goblin Token Card\nTypes:Creature Token Goblin\n")
    write(script % "silly", "Name:Silly Card\nTypes:Creature Clown\n")
    write(script % "promo", "Name:Promo Only\nTypes:Creature Bear\n")
    write(script % "split", "Name:Split A\nTypes:Instant\nALTERNATE\nName:Split B\nTypes:Sorcery\n")


class GauntletDecksTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.forge = os.path.join(self.tmp.name, "forge")
        fake_forge(self.forge)

    def tearDown(self):
        self.tmp.cleanup()

    def run_main(self, seed, out, decks=3):
        gd.main(["--forge", self.forge, "--seed", seed, "--decks", str(decks), "--out", out])
        files = sorted(f for f in os.listdir(out) if f.endswith(".txt"))
        return {f: open(os.path.join(out, f), encoding="utf-8").read() for f in files}

    def test_same_seed_same_decks_other_seed_other_decks(self):
        a = self.run_main("s1", os.path.join(self.tmp.name, "a"))
        b = self.run_main("s1", os.path.join(self.tmp.name, "b"))
        c = self.run_main("s2", os.path.join(self.tmp.name, "c"))
        self.assertEqual(a, b)
        self.assertNotEqual(a, c)
        self.assertEqual(sorted(a), ["fz00.txt", "fz01.txt", "fz02.txt"])

    def test_shape_and_exclusions(self):
        out = os.path.join(self.tmp.name, "d")
        decks = self.run_main("s1", out)
        seen = []
        for text in decks.values():
            rows = [line.split(" ", 1) for line in text.splitlines()]
            nonland = [name for n, name in rows if name not in gd.BASICS]
            self.assertEqual([n for n, name in rows if name not in gd.BASICS], ["2"] * 20)
            self.assertEqual(len(set(nonland)), 20)
            self.assertEqual([(n, name) for n, name in rows if name in gd.BASICS], [("4", b) for b in gd.BASICS])
            for bad in ("Some Land", "Big Scheme", "Goblin Token Card", "Silly Card", "Promo Only", "Not A Card"):
                self.assertNotIn(bad, nonland)
            seen += nonland
        self.assertEqual(len(seen), len(set(seen)), "no card in two decks while the pool lasts")
        manifest = json.load(open(os.path.join(out, "manifest.json"), encoding="utf-8"))
        self.assertEqual(manifest["seed"], "s1")
        self.assertEqual(manifest["pool"], 61)  # 60 creatures and the split card
        self.assertEqual(sorted(manifest["decks"]), ["fz00", "fz01", "fz02"])

    def test_split_card_keeps_its_deck_name(self):
        names, _ = gd.pool(self.forge, self.tmp.name)
        self.assertIn("Split A // Split B", names)

    def test_real_pool_has_no_excluded_type(self):
        forge = os.environ.get("FORGE_HOME", "/root/forge")
        if not os.path.isdir(os.path.join(forge, "forge-gui", "res", "cardsfolder")):
            self.skipTest("no Forge checkout")
        scripts = gd.card_scripts(forge)
        names, _ = gd.pool(forge, os.path.dirname(os.path.dirname(HERE)))
        have = gd.covered(os.path.dirname(os.path.dirname(HERE)))
        self.assertGreater(len(names), 20000)
        for name in names:
            front, every = scripts[name.split(" // ")[0]]
            self.assertFalse(every & gd.EXCLUDED_TYPES, name)
            self.assertNotIn("Land", front, name)
            self.assertNotIn(name, have)
        self.assertNotIn("1996 World Champion", names)


if __name__ == "__main__":
    unittest.main()
