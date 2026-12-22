#!/usr/bin/env python3
"""After the v3 files exist in the worktree: point the how-to-run places at v3 and write the versions table row."""
import json, re, sys, collections
names=('forge-builtin','rules-sample','hard-gen','hard-gen2','hard-gen3')
def sub(path, a, b, allow_zero=False):
    s=open(path).read(); n=s.count(a)
    if n==0 and not allow_zero: raise SystemExit('%s: %r not found'%(path,a))
    open(path,'w').write(s.replace(a,b)); return n
for f in ('README.md','eval/rl/README.md','docs/harness/JEV.md','docs/harness/DEMO.md','eval/puzzles/puzzle_solve.py','eval/puzzles/puzzle_twin.py','eval/harness_acceptance.sh','docs/harness/ARCHITECTURE.md','docs/harness/EXPLAINER.md'):
    n=0
    for s in names: n+=sub(f,'eval/suites/puzzles-%s-v2.json'%s,'eval/suites/puzzles-%s-v3.json'%s,True)
    print(f,n)
print('EXPLAINER',sub('docs/harness/EXPLAINER.md','(`puzzles-hard-gen-v2`, `-gen2-v2`','(`puzzles-hard-gen-v3`, `-gen2-v3`'),sub('docs/harness/EXPLAINER.md','`-gen3-v2` with token engines','`-gen3-v3` with token engines'))
for s in names:
    a=json.load(open('eval/suites/puzzles-%s-v2.json'%s)); b=json.load(open('eval/suites/puzzles-%s-v3.json'%s))
    A={p['id']:p for p in a['puzzles']}; B={p['id']:p for p in b['puzzles']}
    act=[p for p in b['puzzles'] if p['status']=='active']; sp=collections.Counter(p['split'] for p in act)
    ch=[(i,A[i]['status'],B[i]['status'],B[i]['flags'],B[i]['baselines']['random']['solved'],B[i]['baselines']['random']['n']) for i in B if A[i]['status']!=B[i]['status']]
    fl=[(i,(A[i]['baselines'][k]['solved'],A[i]['baselines'][k]['n']),(v['solved'],v['n'])) for i in B for k,v in B[i]['baselines'].items() if k in A[i]['baselines'] and (A[i]['baselines'][k]['solved'],A[i]['baselines'][k]['n'],A[i]['baselines'][k].get('invalid'))!=(v['solved'],v['n'],v.get('invalid'))]
    print(s,len(b['puzzles']),'active',len(act),dict(sp),'status changes',ch,'| floor changes',len(fl),fl[:6],'| sha',b['suite_sha256'][:12],'| epochs',{x.get('harness_epoch') for p in b['puzzles'] for x in p['baselines'].values()})
