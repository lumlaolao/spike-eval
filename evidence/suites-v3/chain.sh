#!/bin/bash
S=/tmp/claude-0/s/443346542116/scratchpad
until [ "$(grep -c '^LANE-DONE' $S/v5/status 2>/dev/null || echo 0)" -ge 2 ] 2>/dev/null; do sleep 20; done
bash $S/v5/build_v3.sh forge-builtin rules-sample hard-gen3 hard-gen hard-gen2
echo ALL-DONE >> $S/v5/build.status
