#!/bin/bash
# Checks the batch 9 re-check (chain3) and, only if it is completely as expected, fills prs/batch-9.md and
# evidence/batch-9. Prints "LAND OK <head>" or "DO NOT LAND: <reason>". It merges nothing.
W=/tmp/claude-0/s/443346542116/scratchpad/wt-b9; st=$W/chain3.status; N=/home/user/notes
no() { echo "DO NOT LAND: $*"; exit 1; }
[ -f "$st" ] || no "no chain3.status"
grep -q "^ALL DONE" $st || no "chain3 is not ALL DONE ($(tail -1 $st | cut -c1-80))"
grep -q "^acc1 rc=0 .*HARNESS ACCEPTANCE: PASS" $st || no "first acceptance"
grep -q "^final rc=0 .*HARNESS ACCEPTANCE: PASS" $st || no "final acceptance"
want="rules-sample:harness-epoch-118:36: forge-builtin:harness-epoch-118:30:forge-PS_GRND,forge-PS_WAR1 hard-gen3:harness-epoch-118:68: hard-gen:harness-epoch-118:116: hard-gen2:harness-epoch-118:236:"
grep -qxF "$want" $st || no "the replay line is not the expected one"
[ "$(grep -c '^kw-.* rc=0 29 games, 0 defect lines' $st)" = 3 ] || no "a gauntlet arm"
grep -q "^fz1 random rc=0 40 games, 0 defect lines" $st || no "fz1 random"
grep -q "^fz1 first rc=0 40 games, 0 defect lines" $st || no "fz1 first"
grep -q "^fz10 random rc=0 40 games, 0 defect lines" $st || no "fz10 random"
f10=$(sed -n '/^[0-9]* games/,/Forge AI opponent/p' $W/c3/f-fz10.log | grep -v "Forge AI opponent" | sed 1d | grep -v "decision lost: blockers" | grep -v "AUTO-LEGAL\] blockers(unparsed)" | grep -c .)
[ "$f10" = 0 ] || no "fz10 first has a line other than the known blockers answer"
head=$(git -C /home/user/wt-b9 rev-parse HEAD); short=${head:0:8}
[ "$head" = "$(git -C /home/user/wt-b9 rev-parse origin/fix/known-library-cards)" ] || no "the branch head is not pushed"
[ -z "$(git -C /home/user/wt-b9 status --short)" ] || no "the worktree is not clean"
grep -q "^final rc=0 .* head=$short " $st || no "final acceptance was not on the branch head $short"
sum=$W/final3/summary.txt
[ "$(grep -c '^PASS' $sum)" = 23 ] && [ "$(grep -c '^FAIL' $sum)" = 0 ] || no "summary.txt is not 23 PASS"
grep -q "canary-floor: seed 42: winner=A turns=108 decisions=1828" $sum || no "floor pin"
grep -q "canary-random: seed 42: winner=A turns=55 decisions=365" $sum || no "random pin"
java=$(grep -oE "^PASS javatests: [0-9]+" $sum | grep -oE "[0-9]+$"); py=$(grep -oE "^PASS pytests: Ran [0-9]+" $sum | grep -oE "[0-9]+$")
f10n=$(grep "^fz10 first" $st | grep -oE "[0-9]+ defect lines" | grep -oE "^[0-9]+")
mkdir -p $N/evidence/batch-9
cp $sum $N/evidence/batch-9/summary.txt; cp $st $N/evidence/batch-9/chain-status.txt
cp $W/chain.status.run3-b78cdf8a $N/evidence/batch-9/chain-status-b78cdf8a.txt 2>/dev/null
echo $head > $N/evidence/batch-9/head.txt; echo "TIER=full" > $N/evidence/batch-9/tier.txt
python3 - "$short" "$java" "$py" "$f10n" <<'PY'
import sys
short,java,py,f10=sys.argv[1:5]
p='/home/user/notes/prs/batch-9.md'; s=open(p).read()
s=s.replace('FINAL_HEAD',short).replace('JAVA3',java).replace('PY3',py)
s=s.replace('KW3','0 defect lines and 0 untested tries failed in each')
s=s.replace('SWEEP3','fz1 random and first 0 defect lines (Builder\'s Bane is gone), fz10 random 0, fz10\n  first %s (the fake model\'s blockers answer, as above)'%f10)
s=s.replace('REPLAY3','rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68 with 0\n  failed; forge-builtin 30 replayed, 2 failed (forge-PS_WAR1, forge-PS_GRND), as at epoch 117')
open(p,'w').write(s)
PY
grep -q "FINAL_HEAD\|JAVA3\|PY3\|KW3\|SWEEP3\|REPLAY3" $N/prs/batch-9.md && no "a placeholder is left in prs/batch-9.md"
echo "LAND OK $head"
