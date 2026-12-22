#!/bin/bash
# the README's training steps 2-4 on main, whole pool, free
S=/tmp/claude-0/s/443346542116/scratchpad; cd /home/user/spike-eval; B=$S/acr/acc7; R=$S/rl
E="env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY FORGE_HOME=/root/forge"
t0=$(date +%s)
$E python3 eval/rl/train_pool.py write --name train-v1 --boards $R/pool > $R/write.log 2>&1; echo "write rc=$? $(( $(date +%s)-t0 )) s $(ls $R/pool | wc -l) files" >> $R/status
$E python3 eval/rl/demos.py --puzzles $R/pool --build $B --jobs 3 --out $R/demos.jsonl > $R/demos.log 2>&1; echo "demos rc=$? $(( $(date +%s)-t0 )) s $(wc -l < $R/demos.jsonl) rows" >> $R/status
$E python3 eval/rl/rollout.py --puzzle $R/pool --demos $R/demos.jsonl --policy demo --build $B --jobs 3 --out $R/demo-rollouts.jsonl > $R/rollout.log 2>&1; echo "rollout rc=$? $(( $(date +%s)-t0 )) s $(wc -l < $R/demo-rollouts.jsonl) rows" >> $R/status
$E python3 eval/rl/export.py sft $R/demo-rollouts.jsonl --val 0.05 --out $R/sft.jsonl > $R/export.log 2>&1; echo "export rc=$? $(( $(date +%s)-t0 )) s $(wc -l < $R/sft.jsonl) rows" >> $R/status
echo DONE >> $R/status
