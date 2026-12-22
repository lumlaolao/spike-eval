#!/bin/bash
S=/tmp/claude-0/s/443346542116/scratchpad
until [ "$(grep -c '^LANE-DONE' $S/v4/status 2>/dev/null)" -ge 2 ]; do sleep 20; done
bash $S/v4/build_v2.sh forge-builtin rules-sample hard-gen3 hard-gen hard-gen2
echo ALL-DONE >> $S/v4/build.status
