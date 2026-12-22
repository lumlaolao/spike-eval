#!/bin/bash
# the demo replay of the whole pool on the fixed build
S=/tmp/claude-0/s/443346542116/scratchpad; cd /home/user/wt-rl; R=$S/rl
t0=$(date +%s)
env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY FORGE_HOME=/root/forge python3 eval/rl/rollout.py --puzzle $R/pool --demos $R/demos.jsonl --policy demo --build $S/acr/accrl3 --jobs 3 --out $R/full-rollouts.jsonl > $R/full.log 2>&1
echo "rollout rc=$? $(( $(date +%s)-t0 )) s $(grep -c '"type": "episode"' $R/full-rollouts.jsonl) episodes" > $R/full.status
env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY python3 eval/rl/export.py sft $R/full-rollouts.jsonl --val 0.05 --out $R/full-sft.jsonl > $R/full-export.log 2>&1
echo "export rc=$? $(tail -3 $R/full-export.log | tr '\n' ' ')" >> $R/full.status
echo DONE >> $R/full.status
