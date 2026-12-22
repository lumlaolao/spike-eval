#!/bin/bash
# land.sh <pr number> <branch> <sha> <pr text file>: the merge commit of one opened PR, pushed to main
set -e
N=$1 B=$2 SHA=$3 T=$4; cd /home/user/spike-eval
git fetch -q origin; [ "$(git rev-parse origin/$B)" = "$SHA" ]
git ls-remote origin "refs/pull/$N/head" | grep -q "^$SHA"
git checkout -q main; git merge -q --ff-only origin/main
git merge --no-ff --no-commit origin/$B > /dev/null
git diff --cached --quiet origin/$B || { echo "tree differs from $B"; git merge --abort; exit 1; }
python3 - "$N" "$B" "$T" > /tmp/claude-0/s/443346542116/scratchpad/merge.msg <<'PY'
import sys,textwrap
n,b,t=sys.argv[1:]; s=open(t).read().split('\n---\n')[0].rstrip()
title,body=s.split('\n',1); out=["Merge pull request #%s from lumlaolao/%s"%(n,b),"",]
for l in (title+"\n"+body).split('\n'):
    ind=len(l)-len(l.lstrip()); sub=' '*(ind+(2 if l.lstrip().startswith('- ') else 0))
    out+=textwrap.wrap(l,100,subsequent_indent=sub,break_long_words=False,break_on_hyphens=False) or ['']
m='\n'.join(out); assert 'openrouter:' not in m
print(m+"\n\nCo-Authored-By: Claude Fable 5.2 <noreply@anthropic.com>\nClaude-Session: https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz")
PY
git commit -q -F /tmp/claude-0/s/443346542116/scratchpad/merge.msg
git push origin main 2>&1 | tail -1; git fetch -q origin; git log --oneline -1 origin/main | cat
