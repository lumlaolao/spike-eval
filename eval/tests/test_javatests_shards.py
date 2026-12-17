"""javatests_shards.py: acceptance's Java test classes dealt into shards, every class exactly once."""
import io
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout, redirect_stderr

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import javatests_shards as js  # noqa: E402

CLASSES = ["forge.spike.%s" % n for n in ("ATest", "BTest", "CTest", "DTest", "ETest")]


class JavatestsShardsTest(unittest.TestCase):
    def test_every_class_is_in_exactly_one_shard_heaviest_first_to_the_lightest(self):
        secs = {"ATest": 10, "BTest": 6, "CTest": 5}
        shards = js.deal(2, CLASSES, secs)
        self.assertEqual(sorted(c for s in shards for c in s), sorted(CLASSES))
        # A (10) to the first; B (6) and C (5) to the second (11); D and E (1 s each, unlisted) to the lighter first.
        self.assertEqual(shards, [["forge.spike.ATest", "forge.spike.DTest", "forge.spike.ETest"],
                                  ["forge.spike.BTest", "forge.spike.CTest"]])
        self.assertEqual(js.deal(2, CLASSES, secs), shards, "the same inputs, the same deal")

    def test_more_shards_than_classes_leaves_no_empty_shard(self):
        self.assertEqual(js.deal(4, CLASSES[:2], {}), [["forge.spike.ATest"], ["forge.spike.BTest"]])

    def test_the_command_line_reads_the_seconds_file(self):
        with tempfile.TemporaryDirectory() as d:
            tsv = os.path.join(d, "s.tsv")
            with open(tsv, "w") as f:
                f.write("# a comment\nETest\t30\n")
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(js.main(["2", ",".join(CLASSES), tsv]), 0)
        self.assertEqual(out.getvalue().split(), ["forge.spike.ETest",
                                                  "forge.spike.ATest,forge.spike.BTest,forge.spike.CTest,forge.spike.DTest"])
        with redirect_stderr(io.StringIO()):
            self.assertEqual(js.main(["0", "x"]), 2)

    def test_the_seconds_are_regenerated_from_the_main_shards_results_of_an_acceptance_run(self):
        xml = ('<testng-results><suite><test><class name="forge.spike.%s">'
               '<test-method is-config="true" duration-ms="%d"/><test-method duration-ms="%d"/></class>'
               '</test></suite></testng-results>')
        with tempfile.TemporaryDirectory() as d:
            for shard, (name, a, b) in (("testng-main0", ("LlmSpikeTest", 3000, 9400)),
                                        ("testng-main1", ("TranscriptTest", 0, 1200)),
                                        ("testng-sweep0", ("KeywordSurfaceSweepTest", 0, 180000)),
                                        ("testng-main2", ("NoSuchClassTest", 0, 5000))):
                os.makedirs(os.path.join(d, "part-javatests", shard))
                with open(os.path.join(d, "part-javatests", shard, "testng-results.xml"), "w") as f:
                    f.write(xml % (name, a, b))
            self.assertEqual(js.seconds_from(d), {"LlmSpikeTest": 12.4, "TranscriptTest": 1.2,
                                                  "NoSuchClassTest": 5.0})                # the sweep is not dealt
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(js.main(["--seconds-from", d]), 0)
        # Under 1.5 s counts 1 s unlisted; a class this checkout does not have (another branch's run) is left out.
        rows = [l for l in out.getvalue().splitlines() if not l.startswith("#")]
        self.assertEqual(rows, ["LlmSpikeTest\t12"])
        self.assertEqual(js.weights_text(out.getvalue()), {"LlmSpikeTest": 12.0})
        with tempfile.TemporaryDirectory() as d, redirect_stderr(io.StringIO()):
            self.assertEqual(js.main(["--seconds-from", d]), 1)

    def test_the_committed_table_names_only_existing_test_classes(self):
        names = {f[:-5] for f in os.listdir(evalpath.REPO / "forge-overlay/forge-gui-desktop/src/test/java/forge/spike")
                 if f.endswith("Test.java")}
        table = js.weights(str(evalpath.REPO / "eval" / "javatests_seconds.tsv"))
        self.assertTrue(table)
        self.assertEqual(sorted(set(table) - names), [])


if __name__ == "__main__":
    unittest.main()
