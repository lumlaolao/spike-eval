import sys,json,os
sys.path.insert(0,'eval'); import evalpath
sys.path.insert(0,'eval/rl'); import demos, mtg_env, eval_only
S='/tmp/claude-0/s/443346542116/scratchpad/rl/'
pz=S+'one/'+sys.argv[1]+'.pzl'
d=demos.load(S+'demos.jsonl')[eval_only.puzzle_sha(pz)]
steps=list(d['steps'])
launcher=mtg_env.JvmLauncher(os.environ.get('DBG_BUILD',S+'../acr/acc7'),'/root/forge',allow_stale=False)
env=mtg_env.MtgEnv(launcher=launcher,keep_out=False,allow_eval_only=False,attempts=1)
obs=env.reset(puzzle=pz,seed=d['seed'])
i=0; done=False
try:
    while not done and steps:
        want=steps.pop(0); legal=obs.get('legal') or {}
        why=mtg_env.prefix_mismatch(want,obs)
        ask=obs['messages'][-1]['content']; a=ask[ask.rfind('DECISION:'):][:230].replace('\n',' | ')
        print(i,'demo',want.get('field'),str(want.get('picked'))[:90],'| env',legal.get('field'),'|',a)
        if why:
            print('MISMATCH',why); print(ask[ask.rfind('DECISION:'):][:1500]); break
        obs,reward,done,info=env.step(want['args']); i+=1
finally:
    env.close()
