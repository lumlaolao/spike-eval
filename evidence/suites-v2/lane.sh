#!/bin/bash
# lane.sh <jobs> <unit>...: free arms at the final epoch-121 build, resumable. Units: a suite name, or
# grnd / mkm4 / rest (forge-builtin split so its two slow puzzles do not hold a worker of the others).
S=/tmp/claude-0/s/443346542116/scratchpad; cd /home/user/wt-train; J=$1; shift
E="env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY FORGE_HOME=/root/forge nice -n 5"
SLOW="forge-PS_GRND forge-PS_MKM4"
for s in "$@"; do
  arms=random,pass,first,floor,ai; case $s in hard-*) arms=$arms,greedy;; esac
  suite=$s; ids=(); n=40
  case $s in
    grnd) suite=forge-builtin; ids=(--ids forge-PS_GRND);;
    mkm4) suite=forge-builtin; ids=(--ids forge-PS_MKM4);;
    rest) suite=forge-builtin; ids=(--ids "$(python3 -c "import json;print(','.join(p['id'] for p in json.load(open('eval/suites/puzzles-forge-builtin-v1.json'))['puzzles'] if p['id'] not in '$SLOW'.split()))")");;
    rules-sample) n=50;;
  esac
  t0=$(date +%s)
  $E python3 eval/puzzles/puzzle_baselines.py --build $S/acr/acc5 --forge /root/forge run --suite eval/suites/puzzles-$suite-v1.json --rollouts $n --arms $arms \
    "${ids[@]}" -j $J --baselines-only --resume --out-dir $S/v4/out-$suite --write $S/v4/puzzles-$s.json > $S/v4/$s.log 2>&1
  echo "$s rc=$? $(( $(date +%s)-t0 )) s" >> $S/v4/status
done
echo "LANE-DONE $*" >> $S/v4/status
