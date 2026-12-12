import json,glob,re
LANGS=['de','es','fr','id','it','ja','ko','pl','pt-BR','ru','tr','zh-Hans','zh-Hant']
PH=re.compile(r'%(?:\d+\$)?(?:@|lld|ld|d|u|lu)')
def norm(k): return PH.sub('%s',k)
def load(ios):
    cat={}   # normalized key -> (orig key, {lang: value})
    for f in sorted(glob.glob(ios+'/Conduit/**/*.xcstrings',recursive=True)):
        if 'InfoPlist' in f or 'AppShortcuts' in f: continue
        for k,v in json.load(open(f))['strings'].items():
            loc=v.get('localizations',{})
            tr={}
            for l in LANGS:
                x=loc.get(l)
                if not x: continue
                if 'stringUnit' in x: tr[l]=x['stringUnit']['value']
                else:
                    pl=x.get('variations',{}).get('plural')
                    if pl and set(x['variations'])=={'plural'} and all('stringUnit' in c for c in pl.values()) and 'other' in pl:
                        tr[l]={c:v['stringUnit']['value'] for c,v in pl.items()}
            if len(tr)<len(LANGS): continue          # device variations etc.
            if not any(isinstance(v,dict) for v in tr.values()):
                en_su=loc.get('en',{}).get('stringUnit',{}).get('value')
                if en_su is not None: tr['en']=en_su
            else:
                en=loc.get('en',{}).get('variations',{}).get('plural')
                tr['en']={c:v['stringUnit']['value'] for c,v in en.items()} if en else k
            if re.search(r'%(?!\d*\$?(?:@|lld|ld|d|u|lu|%))',k): continue
            if len(PH.findall(k))>1 and any(isinstance(v,dict) for v in tr.values()): continue  # %f etc.
            nk=norm(k)
            cat.setdefault(nk,(k,tr))
    return cat
