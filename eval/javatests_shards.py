#!/usr/bin/env python3
"""Deal Java test classes into N shards for acceptance's javatests stage, heaviest first to the lightest shard.

  python3 eval/javatests_shards.py N <class,class,...> [seconds.tsv]
  python3 eval/javatests_shards.py --seconds-from <acceptance OUT> > eval/javatests_seconds.tsv   # refresh the weights

Prints one comma-separated class list per shard, space-separated (an empty shard is left out). The weights are the
seconds each class took in an acceptance run (seconds.tsv: "<simple class name>\t<seconds>"); a class not listed
counts 1 s. The deal is deterministic: the same inputs give the same shards.
"""
import datetime
import glob
import os
import sys
import xml.etree.ElementTree as ET


def weights(path):
    if not path:
        return {}
    with open(path, encoding="utf-8") as f:
        return weights_text(f.read())


def weights_text(text):
    out = {}
    for line in text.splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            name, sec = line.split()
            out[name] = float(sec)
    return out


def deal(n, classes, secs):
    shards = [[0.0, i, []] for i in range(n)]
    for c in sorted(classes, key=lambda c: (-secs.get(c.split(".")[-1], 1.0), c)):
        s = min(shards, key=lambda s: (s[0], s[1]))
        s[0] += secs.get(c.split(".")[-1], 1.0)
        s[2].append(c)
    return [sorted(s[2]) for s in shards if s[2]]


def seconds_from(out):
    """{simple class name: seconds} from the main shards' TestNG results of an acceptance OUT (part-javatests/ under a
    full run, OUT itself under STAGES=javatests): every test and configuration method of the class, summed. The
    keyword sweep runs in its own JVMs and is not dealt, so it is left out."""
    secs = {}
    for f in sorted(glob.glob(os.path.join(out, "testng-main*", "testng-results.xml"))
                    + glob.glob(os.path.join(out, "part-javatests", "testng-main*", "testng-results.xml"))):
        for c in ET.parse(f).iter("class"):
            name = c.get("name", "").split(".")[-1]
            secs[name] = secs.get(name, 0.0) + sum(int(m.get("duration-ms", 0)) for m in c.iter("test-method")) / 1000.0
    return secs


def tsv(secs, source):
    """The seconds file: a class that took under 1.5 s is left out (it counts 1 s)."""
    rows = sorted(((n, round(v)) for n, v in secs.items() if v >= 1.5), key=lambda r: (-r[1], r[0]))
    return ("# Seconds each Java test class took in acceptance (javatests main JVMs, %s, %s), the\n"
            "# weights eval/javatests_shards.py deals the classes by. A class not listed counts 1 s. Regenerate with\n"
            "# python3 eval/javatests_shards.py --seconds-from <acceptance OUT>.\n" % (source, datetime.date.today())
            + "".join("%s\t%d\n" % r for r in rows))


def main(argv=None):
    a = sys.argv[1:] if argv is None else argv
    if len(a) == 2 and a[0] == "--seconds-from":
        secs = seconds_from(a[1])
        if not secs:
            print("no testng-main*/testng-results.xml under %s" % a[1], file=sys.stderr)
            return 1
        # Only classes this checkout has: an OUT from another branch may time classes this one does not have.
        here = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                            "forge-overlay", "forge-gui-desktop", "src", "test", "java", "forge", "spike")
        names = {f[:-len(".java")] for f in os.listdir(here) if f.endswith(".java")} if os.path.isdir(here) else None
        sys.stdout.write(tsv({n: v for n, v in secs.items() if names is None or n in names},
                             os.path.basename(os.path.normpath(a[1]))))
        return 0
    if len(a) < 2 or not a[0].isdigit() or int(a[0]) < 1:
        print(__doc__, file=sys.stderr)
        return 2
    classes = [c for c in a[1].split(",") if c]
    print(" ".join(",".join(s) for s in deal(int(a[0]), classes, weights(a[2] if len(a) > 2 else None))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
