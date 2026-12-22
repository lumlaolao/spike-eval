#!/bin/bash
# build_v2.sh <suite>...: measured manifest -> lines replayed, failures retired -> frozen as v2 -> replay recorded
S=/tmp/claude-0/s/443346542116/scratchpad; W=/home/user/wt-ec; cd $W
E="env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY FORGE_HOME=/root/forge"
PB="python3 eval/puzzles/puzzle_baselines.py --build $S/acr/acc122 --forge /root/forge"
for s in "$@"; do
  t0=$(date +%s)
  python3 - $s <<'PY' || { echo "$s measured: REFUSED" >> $S/v5/build.status; continue; }
import json,sys
S='/tmp/claude-0/s/443346542116/scratchpad/v5/'; s=sys.argv[1]
if s=='forge-builtin':
    m=json.load(open(S+'puzzles-rest.json'))
    for part in ('grnd','mkm4'):
        g={p['id']:p for p in json.load(open(S+'puzzles-%s.json'%part))['puzzles']}
        pid={'grnd':'forge-PS_GRND','mkm4':'forge-PS_MKM4'}[part]
        m['puzzles']=[g[pid] if p['id']==pid else p for p in m['puzzles']]
else: m=json.load(open(S+'puzzles-%s.json'%s))
bad=[p['id'] for p in m['puzzles'] if 'runner_error' in p
     or {b.get('harness_epoch') for b in p['baselines'].values()}!={'harness-epoch-122'}]
if bad: sys.exit("not measured cleanly at epoch 122: %s"%bad[:8])
json.dump(m,open(S+'measured-%s.json'%s,'w'),indent=2)
PY
  $E $PB verify --suite $S/v5/measured-$s.json -j 3 --out-dir $S/v5/verify1-$s --write $S/v5/verified-$s.json > $S/v5/verify1-$s.log 2>&1; r1=$?
  python3 -c "
import json,sys
c=[p['id'] for p in json.load(open('$S/v5/verified-$s.json'))['puzzles'] if p['status']=='candidate']
sys.exit('still candidates after verify --write: %s'%c if c else 0)" || { echo "$s verified: REFUSED (candidates left)" >> $S/v5/build.status; continue; }
  python3 eval/puzzles/puzzle_format.py freeze $S/v5/verified-$s.json --version 3 --out eval/suites/puzzles-$s-v3.json > $S/v5/freeze-$s.log 2>&1; r2=$?
  $E $PB verify --suite eval/suites/puzzles-$s-v3.json -j 3 --out-dir $S/v5/verify2-$s --record > $S/v5/verify2-$s.log 2>&1; r3=$?
  echo "$s verify=$r1 freeze=$r2 record=$r3 $(( $(date +%s)-t0 )) s | $(tail -1 $S/v5/verify1-$s.log) | $(tail -1 $S/v5/freeze-$s.log) | $(tail -1 $S/v5/verify2-$s.log)" >> $S/v5/build.status
done
