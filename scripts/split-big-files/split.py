#!/usr/bin/env python3
"""split.py [ROOT [SPEC...]] : moves the parts of the mod's three biggest Java files into files of their own, by the
fixed lists beside this script (travel.cut, dig.cut, screen.cut). Works on any commit that still has the big files and
rewrites the files under ROOT (default: here) in place; it commits nothing.

Only the address of a name changes: `x` becomes `trip.x`, `swim.x` or a static import. A name the lists don't know stays
in the big file, so the same lists fit main and any lane's branch. The same commit always gives the same files, and a
second run changes nothing. Before anything is written it counts every line of the big files in the new files; when one is
missing or changed by more than an address, it names that line and writes nothing.

split.py --unlisted ROOT : the names in the big files that are on no list, so that carry.sh can tell a branch about its own.

For a branch with work of its own on the big files use carry.sh. Delete this folder once no open branch has the big files."""
import collections,hashlib,os,re,sys
ID=r'[A-Za-z_$][\w$]*'
PRIM='int|long|double|float|boolean|var|byte|short|char'
DECL=re.compile(r'(?<![\w.$])(?:(?:[a-z]\w*\.)*[A-Z][\w.$]*(?:<(?:[^;(){}<>]|<(?:[^;(){}<>]|<[^;(){}<>]*>)*>)*>)?(?:\[\])*|(?:%s)(?:\[\])*)(?:\.\.\.)?\s+([a-z_]\w*)\s*(?=[=;,:)&|?]|instanceof)'%PRIM)
NOTTYPE={'return','new','throw','else','case','instanceof','assert','yield','package','import'}

written={}   # nothing reaches the disk before all of it has gone well
def read(path):
    if path in written: return written[path]
    with open(path,encoding='utf-8',newline='') as f: return f.read()   # line ends stay as they are
def write(path,s): written[path]=s
def finish():
    for path,s in written.items():
        with open(path,'w',encoding='utf-8',newline='') as f: f.write(s)

def mask(s):
    # same length text with comments, strings and chars blanked (newlines kept)
    out=list(s);i=0;n=len(s)
    def blank(a,b):
        for k in range(a,b):
            if out[k]!='\n': out[k]=' '
    while i<n:
        if s.startswith('//',i):
            j=s.find('\n',i); j=n if j<0 else j; blank(i,j); i=j
        elif s.startswith('/*',i):
            j=s.find('*/',i+2)+2; blank(i,j); i=j
        elif s.startswith('"""',i):
            j=s.find('"""',i+3)+3; blank(i+1,j-1); i=j
        elif s[i] in '"\'':
            q=s[i]; j=i+1
            while s[j]!=q: j+=2 if s[j]=='\\' else 1
            blank(i+1,j); i=j+1
        else: i+=1
    return ''.join(out)
def members(s):
    m=mask(s); cls=re.search(r'\b(?:class|interface|enum|record)\s+(\w+)[^{]*\{',m)
    i=cls.end(); start=i; depth=0; par=0; res=[]; body=None; eq=False
    while i<len(m):
        c=m[i]
        if c in '([': par+=1
        elif c in ')]': par-=1
        elif c=='=' and depth==0 and par==0 and body is None: eq=True
        elif c=='{':
            if depth==0 and body is None: body=i
            depth+=1
        elif c=='}':
            if depth==0: tail=(start,i); break
            depth-=1
            if depth==0 and not eq and par==0:
                res.append((start,i+1,body,'block')); start=i+1; body=None
        elif c==';' and depth==0 and par==0:
            res.append((start,i+1,None,'field' if True else '')); start=i+1; body=None; eq=False
        i+=1
    out=[]
    for a,b,bd,k in res:
        # the span starts at the first non-blank line after the previous member
        raw=s[a:b]; lead=len(raw)-len(raw.lstrip()); a2=a+lead
        head=m[a2:(bd if bd else b)]
        h=re.sub(r'@\w+(\([^)]*\))?','',head).strip()
        ln=s.count('\n',0,a2)+1; le=s.count('\n',0,b)+1
        if k=='block':
            t=re.search(r'\b(class|interface|enum|record)\s+(\w+)',h)
            if t: kind,names='type',[t.group(2)]
            else:
                x=re.search(r'(\w+)\s*\(',h); kind='method' if x else 'init'; names=[x.group(1)] if x else ['<init>']
        else:
            h1=h.rstrip(';')
            # abstract/interface method
            if '=' not in h1 and '(' in h1: kind,names='method',[re.search(r'(\w+)\s*\(',h1).group(1)]
            else:
                kind='field'; 
                # split top-level commas after removing generics and initialisers
                g=h1; d=0; o=''
                for ch in g:
                    if ch in '<([{': d+=1; 
                    if d==0: o+=ch
                    if ch in '>)]}': d=max(0,d-1)
                parts=o.split(','); names=[re.findall(r'\w+',p.split('=')[0])[-1] for p in parts]
        out.append(dict(kind=kind,names=names,start=a2,end=b,line=ln,to=le,static=bool(re.search(r'\bstatic\b',h)) ,mods=h.split('(')[0][:160]))
    return m,out,tail

def spec(path):
    d=dict(keep=set(),pieces=[],home={},docs={},var={},static=set(),inherit={},imports=[]); cur=None
    for l in read(path).split('\n'):
        l=l.split('#')[0].rstrip()
        if not l.strip(): continue
        w=l.split()
        if w[0]=='FILE': d['file']=w[1]; d['back']=w[2]
        elif w[0]=='KEEP': d['keep']|=set(w[1:])
        elif w[0]=='ADD': d.setdefault('add',[]).append(l.split(None,1)[1])
        elif w[0]=='INHERIT': d['inherit'].update(x.split('=') for x in w[1:])
        elif w[0]=='IMPORT': d['imports']+=[f'import {x};\n' for x in w[1:]]
        elif w[0]=='PIECE': cur=w[1]; d['pieces'].append(cur); d['var'][cur]=w[2]; d['docs'][cur]=l.split('"')[1]
        elif w[0]=='STATIC': cur=w[1]; d['pieces'].append(cur); d['static'].add(cur); d['docs'][cur]=l.split('"')[1]
        else:
            for n in w: 
                assert n not in d['home'],f'{n} listed twice'
                d['home'][n]=cur
    return d

def close(m,i):
    """index just past the bracket matching m[i]"""
    o=m[i]; c={'(':')','{':'}','[':']'}[o]; d=0
    for k in range(i,len(m)):
        if m[k]==o: d+=1
        elif m[k]==c:
            d-=1
            if d==0: return k+1
    return len(m)
def enclosing_end(m,i,a):
    """end of the innermost bracket around i (within the span starting at a), and its kind"""
    st=[]
    for k in range(a,i):
        if m[k] in '({[': st.append(k)
        elif m[k] in ')}]' and st: st.pop()
    return (st[-1] if st else None)
def locals_of(m,a,b,names):
    """[(name,from,to)] where a local, parameter or lambda parameter hides a member"""
    out=[]
    found=[]
    for d in DECL.finditer(m,a,b):
        if re.match(r'\w+',d.group(0)).group(0) in NOTTYPE: continue
        found.append((d.group(1),d.start(),d.start(1)))
        k=d.end(1); dep=0
        while k<b and not(dep==0 and m[k]==';'):
            if m[k] in '({[': dep+=1
            elif m[k] in ')}]':
                dep-=1
                if dep<0: break
            elif m[k]==',' and dep==0:
                q=re.compile(r'\s*(%s)\s*[=,;]'%ID).match(m,k+1)
                if q: found.append((q.group(1),d.start(),q.start(1)))
            k+=1
    for n,ds,d1 in found:
        if n not in names: continue
        o=enclosing_end(m,ds,a)
        if o is None: continue        # the member's own name
        if m[o]=='{': out.append((n,d1,close(m,o)))
        else:
            e=close(m,o); before=m[max(a,o-40):o]
            if re.search(r'\binstanceof\s*$',m[max(a,ds-14):ds]) :
                oo=o
                while oo is not None and m[oo]!='{': oo=enclosing_end(m,oo,a)
                out.append((n,d1,close(m,oo) if oo is not None else b)); continue
            j=e
            while j<b and m[j].isspace(): j+=1
            if m.startswith('->',j): j+=2
            while j<b and m[j].isspace(): j+=1
            if re.match(r'throws\b',m[j:j+7]): j=m.index('{',j)
            if j<b and m[j]=='{': e=close(m,j)
            elif re.search(r'\b(for|while|if)\s*$',before):
                k=j; dep=0
                while k<b and not(m[k]==';' and dep==0):
                    dep+= m[k] in '({['; dep-= m[k] in ')}]'; k+=1
                e=k
            out.append((n,d1,e))
    for d in re.finditer(r'(\(\s*%s(?:\s*,\s*%s)*\s*\)|(?<![\w.$])%s)\s*->'%(ID,ID,ID),m[a:b]):
        for n in re.findall(ID,d.group(1)):
            if n not in names: continue
            if re.search(r'\bcase\b[^;:{}]*$',m[a:a+d.start()]): continue
            j=a+d.end()
            while m[j].isspace(): j+=1
            if m[j]=='{': e=close(m,j)
            else:
                k=j; dep=0
                while k<b:
                    if m[k] in '({[': dep+=1
                    elif m[k] in ')}]':
                        if dep==0: break
                        dep-=1
                    elif m[k] in ',;' and dep==0: break
                    k+=1
                e=k
            out.append((n,a+d.start(),e))
    # a method declared inside an anonymous class hides the outer one of that name within that class
    for d in re.finditer(r'\bnew\s+[\w.<>, ]+\([^;{}]*?\)\s*\{',m[a:b]):
        o=a+d.end()-1; e=close(m,o)
        for q in re.finditer(r'(?:public|protected|private|void|%s)\s+(%s)\s*\([^()]*\)\s*(?:throws [\w., ]+)?\{'%(PRIM,ID),m[o:e]):
            out.append((q.group(1)+'(',o,e))
    return out

def cut(root,sp):
    path=os.path.join(root,sp['file']); s=read(path)
    core=os.path.basename(path)[:-5]; back=sp['back']
    there=[p for p in sp['pieces'] if os.path.lexists(os.path.join(os.path.dirname(path),p+'.java'))]
    if there==sp['pieces'] and all(re.search(r'\bnew %s\(this\)'%p,s) for p in there if p not in sp['static']):
        print(core,'is split already: nothing to do'); return None
    if '\r' in s: sys.exit(core+' has Windows line ends here: run this in a checkout with plain ones')
    if there: sys.exit('already there, nothing of '+core+' written: '+' '.join(there))
    pkg=re.search(r'package ([\w.]+);',s).group(1)
    m,mem,tail=members(s)
    # a // comment on the member's own last line belongs to it
    for i,x in enumerate(mem):
        r=re.match(r'[ \t]*//[^\n]*',s[x['end']:])
        if r and i+1<len(mem):
            x['end']+=r.end(); y=mem[i+1]; g=s[x['end']:y['end']]; y['start']=x['end']+len(g)-len(g.lstrip())
    kind={}; stat={}; home={}
    for x in mem:
        hs={sp['home'].get(n) for n in x['names']}-{None}
        assert len(hs)<=1,f"{x['names']} are declared together but have different homes {hs}"
        h=hs.pop() if hs else None
        x['home']=h
        for n in x['names']:
            assert not(h and n in sp['keep']),n
            key=(n,x['kind'])
            assert home.get(key,h)==h,f'{key} overloads in different homes'
            home[key]=h; stat.setdefault(key,[]).append(x['static'] or x['kind']=='type')
    for k,v in stat.items():
        if home[k] in sp['static']: assert all(v),f'{k} is not static, {home[k]} is'
    names={n for n,_ in home}
    missing=[n for n in sp['home'] if n not in names]
    crossed=set(); extra={}  # members named across files; static imports per file
    inh=sp['inherit']
    def rewrite(x):
        a,b,h=x['start'],x['end'],x['home']; loc=locals_of(m,a,b,names|set(inh)); edits=[]
        if x['kind']=='type':  # what the nested type declares itself hides the outer class's names inside it
            o=m.index('{',a); inner=m[o:b]
            hdr=re.search(r'\(([^{]*)\)[^{(]*$',m[a:o])
            loc+=[(n+'(',a,b) for n in re.findall(r'(?:[\w>\]]|\b(?:%s))\s+(%s)\s*\('%(PRIM,ID),inner) if not re.search(r'\b(?:return|new|else)\s+%s\s*\('%n,inner)]
            loc+=[(n,a,b) for n in re.findall(r'(?:^|[;{}])\s*(?:(?:private|final|static) )*[\w.<>]+\s+(%s)\s*[;=]'%ID,inner)]
            if hdr: loc+=[(n+z,a,b) for z in('','(') for n in re.findall(r'(%s)\s*(?:,|$)'%ID,hdr.group(1))]
        lookup=[]
        for t in re.finditer(r'(?<![\w$])(?:(this|%s)(\s*\.\s*|::))?(%s)'%(core,ID),m[a:b]):
            i=a+t.start(); q,dot,n=t.group(1),t.group(2) or '',t.group(3); at=a+t.start(3)
            pre=m[a:i].rstrip()
            if not q and (pre.endswith('.') and not pre.endswith('...') or pre.endswith('::')): continue
            if q and (pre.endswith('.')): continue
            aft=m[at+len(n):b].lstrip()
            k='method' if (aft.startswith('(') or dot=='::') else None
            if not q and any(n+('(' if k=='method' else '')==ln and f<=i<e for ln,f,e in loc) : continue
            if q!=core and n in inh and h and (n,'field') not in home and (n,'method') not in home:
                edits.append((i,at+len(n),(back+'.'+inh[n]) if dot!='::' else back+'::'+inh[n].rstrip('()'))); continue
            if k is None: k='field' if (n,'field') in home else 'type'
            if k=='method' and (n,k) not in home and (n,'type') in home: k='type'   # new Name(...)
            key=(n,k)
            if key not in home: continue
            if x['kind']!='type' and at<a+len(m[a:b]) and k==x['kind']=='method' and n==x['names'][0] and declares(m,x,at): continue
            if k==x['kind']=='field' and n in x['names'] and declares(m,x,at): continue
            if k=='field' and re.search(r'\bcase\s+(?:\w+\s*,\s*)*$',m[a:i]) and not stat[key][0]: continue
            T=home[key]; st=stat[key]
            if q==core and T is None: 
                if h is not None: crossed.add(key)
                continue
            if T==h:
                if q==core: edits.append((i,a+t.end(1),T or core))
                continue
            crossed.add(key)
            tn=T or core
            isstat=all(st)
            if not isstat and any(st) : # overloads, some static: told apart by whether this member could call an instance one
                isstat=x['static']
            if q==core: edits.append((i,a+t.end(1),tn)); continue
            if isstat or k=='type':
                clash=k=='method' and any(hh==h and nn==n for (nn,kk),hh in home.items() if kk=='method') or k=='field' and home.get((n,'field'),0)==h
                if clash or q: edits.append((i,at,tn+(dot or '.')))
                else: extra.setdefault(h,set()).add((k,tn,n))
            else:
                assert not x['static'] or k=='x',f"static {x['names']} uses instance {n}"
                way=sp['var'][T] if h is None else back if T is None else back+'.'+sp['var'][T]
                edits.append((i,at,way+(dot if dot=='::' else '.')))
        if h and h not in sp['static'] and x['kind']!='type':  # the bare object, handed to something else
            for t in re.finditer(r'(?<![\w.])this\b(?!\s*(?:\.|::|\())',m[a:b]): edits.append((a+t.start(),a+t.end(),back))
        # links in the comments
        out=[];p=a
        for i,j,r in sorted(edits):
            assert i>=p,(x['names'],s[i:j]); out.append(link(s[p:i],h)); out.append(r); p=j
        out.append(link(s[p:b],h)); return ''.join(out)
    def link(t,h):
        def f(g):
            n=g.group(2)
            for k in('field','method','type'):
                if (n,k) in home and home[(n,k)]!=h: return g.group(1)+(home[(n,k)] or core)+'#'+n
            return g.group(0)
        return re.sub(r'(\{@link(?:plain)?\s+)#(\w+)',f,t)
    def declares(m,x,at):
        """true when the name at `at` is the declared name of the member itself"""
        pre=m[x['start']:at]
        if x['kind']=='method': return '(' not in re.sub(r'@\w+\s*\([^)]*\)','',pre) and '{' not in pre
        d=0
        for ch in pre:
            if ch in '({[': d+=1
            elif ch in ')}]': d-=1
        return d==0 and (re.search(r'(^|[\w>\]]\s+|,\s*)$',pre) is not None) and '=' not in pre.split(',')[-1]
    text=[(x,rewrite(x)) for x in mem]
    def open_up(x,t):
        if x['kind']=='type' and sp['pieces'] or any((n,x['kind']) in crossed for n in x['names']) or x['home'] and (x['kind']=='type' or any(re.search(r'\b%s\.%s\b'%(core,n),ext) for n in x['names'])):
            j=len(t)-len(re.sub(r'^(?:\s*(?:/\*.*?\*/|//[^\n]*\n))*\s*(?:@\w+(?:\([^)]*\))?\s*)*','',t,flags=re.S))
            return t[:j]+re.sub(r'^((?:static |final )*)private ',r'\1',t[j:],count=1)
        return t
    ext=''.join(read(f) for f in java_files(root) if f!=path and core in read(f))
    text=[(x,open_up(x,t)) for x,t in text]
    # the core, with the holes closed
    body=[];p=0
    for x,t in text:
        ls=s.rfind('\n',0,x['start'])+1
        if x['home'] is None: body.append(s[p:x['start']]); body.append(t); p=x['end']
        else: body.append(s[p:x['start']].rstrip()); p=x['end']
    body.append(s[p:]); new=''.join(body)
    inst=[pp for pp in sp['pieces'] if pp not in sp['static'] and any(x['home']==pp for x in mem)]
    ctor=next(x for x in mem if x['kind']=='method' and x['names'][0]==core)
    if inst:
        decl='\n'.join(f'\t/** {sp["docs"][pp]} */\n\tfinal {pp} {sp["var"][pp]} = new {pp}(this);' for pp in inst)
        t=dict((id(x),t) for x,t in text)[id(ctor)]
        i=new.index(t); i=new.rfind('\n',0,i)+1
        new=new[:i]+decl+'\n\n'+(''.join('\t'+z+'\n' for z in sp.get('add',[]))+'\n' if sp.get('add') else '')+new[i:]
    imports=re.findall(r'^import (?:static )?[\w.*]+;\n',s,re.M)
    def used(src,imp):
        n=imp.rstrip(';\n').split('.')[-1]
        return n=='*' or re.search(r'(?<![\w.$])%s\b'%re.escape(n),re.sub(r'^import .*\n','',src,flags=re.M))
    def statics(h,src):
        return [f"import {'' if k=='type' else 'static '}{pkg}.{tn}.{n};\n" for k,tn,n in sorted(extra.get(h,()),key=lambda e:(e[0]=='type',e[1],e[2]))]
    files={}
    for pp in sp['pieces']:
        ms=[(x,t) for x,t in text if x['home']==pp]
        if not ms: continue
        parts=[];prev=None
        for x,t in ms:
            if prev is not None:
                parts.append('\n' if prev['kind']==x['kind']=='field' and not t.lstrip().startswith('/*zz') else '\n\n')
            parts.append('\t'+t); prev=x
        cls=''.join(parts)
        head='' if pp in sp['static'] else f'\tprivate final {core} {back};\n\n\t{pp}({core} {back}) {{\n\t\tthis.{back} = {back};\n\t}}\n\n'
        if pp in sp['static']: head=f'\tprivate {pp}() {{}}\n\n'
        si=statics(pp,cls); imp=[i for i in imports+sp['imports'] if used(cls,i)]
        files[pp]=f'package {pkg};\n\n'+''.join(sorted(set(i for i in si if 'static' in i)))+('\n' if any('static' in i for i in si) else '')+''.join(sorted(set(imp+[i for i in si if 'static' not in i])))+f'\n/** {sp["docs"][pp]} */\nfinal class {pp} {{\n{head}{cls}\n}}\n'
    for i in imports:
        if used(s,i) and not used(new,i): new=new.replace(i,'',1)
    si=statics(None,new)
    if si:
        first=new.index('import '); 
        new=new[:first]+''.join(i for i in si if 'static' in i)+('\n' if any('static' in i for i in si) else '')+''.join(i for i in si if 'static' not in i)+new[first:]
    new=re.sub(r'\n{3,}','\n\n',new)
    files={pp:re.sub(r'\n{3,}','\n\n',t) for pp,t in files.items()}
    lost,odd=unplaced(sp,core,s,new,files)
    if lost or odd: sys.exit('\n'.join([f'{core}: these lines did not come through as they were, nothing written:']+['  gone: '+l for l in lost]+['  new:  '+l for l in odd]))
    write(path,new)
    for pp,t in files.items(): write(os.path.join(os.path.dirname(path),pp+'.java'),t)
    outside(root,sp,core,home,path,pkg,files,new,s)
    print(core,s.count('\n'),'->',new.count('\n'),{p:t.count('\n') for p,t in files.items()}, 'not here:' if missing else '',' '.join(missing))

def unplaced(sp,core,old,new,files):
    """(lines of the old file that no new file has, lines nobody asked for), addresses, imports and `private` aside"""
    word='|'.join([sp['back'],*sp['var'].values()]); cls='|'.join([core,*sp['pieces']])
    def bare(line):
        line=re.sub(r'(?<![\w.$])(?:(?:%s)(?:\.|(?=::)))+'%word,'',line)
        line=re.sub(r'(?<![\w.$])(?:%s)(?:\.|#|(?=::))'%cls,'',line)
        line=re.sub(r'(?<![\w.$])this(?:\.|(?=::))','',line)
        for name,call in sp['inherit'].items():   # what the screen inherits from the game, asked for through a method
            if call!=name: line=line.replace(call,name)
        line=re.sub(r'(?<![\w.])(?:this|%s)(?!\w)'%sp['back'],'this',re.sub(r'\bprivate ','',line))
        return re.sub(r'(@link(?:plain)? )#','\\1',re.sub(r'(?<!\w)::','::',line)).strip()
    count=lambda t:collections.Counter(b for l in t.split('\n') if not re.match(r'import |package ',l) for b in [bare(l)] if b)
    was=count(old); now=count(new)
    for t in files.values(): now+=count(t)
    back=sp['back']; frame=[*sp.get('add',[])]
    for pp in files:
        frame+=[f'/** {sp["docs"][pp]} */',f'final class {pp} {{','}']
        frame+=[f'private {pp}() {{}}'] if pp in sp['static'] else [f'/** {sp["docs"][pp]} */',f'final {pp} {sp["var"][pp]} = new {pp}(this);',
            f'private final {core} {back};',f'{pp}({core} {back}) {{',f'this.{back} = {back};','}']
    now.subtract(collections.Counter(b for l in frame for b in [bare(l)] if b))
    return sorted((was-now).elements()),sorted((now-was).elements())

def unlisted(root,sp):
    path=os.path.join(root,sp['file']); core=os.path.basename(path)[:-5]
    _,mem,_=members(read(path))
    return sorted({f'{core} {n}' for x in mem for n in x['names'] if n!=core and n not in sp['keep'] and n not in sp['home']})

def java_files(root):
    yield from [p for p in written if p.endswith('.java') and not os.path.exists(p)]
    for base in('src',):
        for d,_,fs in os.walk(os.path.join(root,base)):
            for f in fs:
                if f.endswith('.java'): yield os.path.join(d,f)
def outside(root,sp,core,home,path,pkg,files,new,old):
    moved={}
    for (n,k),h in home.items():
        if h: moved[n]=h
    d=os.path.dirname(sp['file'])
    for f in java_files(root):
        t=read(f)
        if core not in t or f==path or os.path.basename(f)[:-5] in files: continue
        def r(g):
            return g.group(1)+moved[g.group(4)]+g.group(3)+g.group(4) if g.group(4) in moved else g.group(0)
        u=re.sub(r'((?<![\w.$])|(?<=import )%s\.|(?<=import static )%s\.)(%s)(\.|::|#)(\w+)'%(re.escape(pkg),re.escape(pkg),core),r,t)
        if u!=t: write(f,u)
    # lists that name the Java file: the switch table, the layer rules, the public-tree exemptions
    rel=lambda pp:f'{d}/{pp}.java'
    texts={rel(pp):t for pp,t in files.items()}; texts[sp['file']]=new
    folder='coordinator/src/switches'; there=os.path.join(root,folder)
    one=[f'{folder}/{n}' for n in sorted(os.listdir(there)) if n.endswith('.txt')] if os.path.isdir(there) else []
    for f in(*one,'coordinator/src/switches.mjs','coordinator/test/switches.test.mjs','coordinator/test/layer-rules.test.mjs','coordinator/src/failure-codes.mjs','coordinator/src/find-search.mjs','scripts/quality/search-danger-replay.mjs'):
        fp=os.path.join(root,f)
        if not os.path.exists(fp): continue
        t=read(fp); u=re.sub(r'\b%s\.java([ #])(\w+)'%core,lambda g:(moved.get(g.group(2)) or core)+'.java'+g.group(1)+g.group(2),t)
        u=re.sub(r'\b%s\.(\w+)'%core,lambda g:(moved.get(g.group(1)) or core)+'.'+g.group(1) if g.group(1)!='java' else g.group(0),u)
        def row(g):
            needle=g.group(3).replace("\\'","'")
            if needle in new: return g.group(0)
            hit=[p for p,x in texts.items() if needle in x]
            return g.group(1)+(hit[0] if hit else sp['file'])+g.group(2)+g.group(3)+"'"
        u=re.sub(r"(')%s(',\s*')((?:[^'\\]|\\.)*)'"%re.escape(sp['file']),row,u)
        if u!=t: write(fp,u)
    # checks that the failure list quotes word for word: the quote with its new address goes beside the old one
    fp=os.path.join(root,'coordinator/src/failure-codes.mjs')
    if os.path.exists(fp):
        t=read(fp); hop='(?:(?:%s)\\.)*'%'|'.join([sp['back']]+list(sp['var'].values())); add={}
        for w in set(re.findall(r"'((?:[^'\\\n]|\\.)+)'",t)):
            j=w.replace("\\'","'")
            if re.fullmatch(r'\w+',j) or j not in old: continue
            rx=re.compile(re.sub(r'(?<![\w.])([a-z]\w*)',lambda g:hop+g.group(1),re.escape(j)))
            new_=sorted({q for x in texts.values() for q in rx.findall(x)}-{j})
            if new_: add[w]=new_
        u=re.sub(r"'((?:[^'\\\n]|\\.)+)'(?=[,\]])",lambda g:', '.join([g.group(0)]+["'"+n.replace("'","\\'")+"'" for n in add.get(g.group(1),[]) if "'"+n.replace("'","\\'")+"'" not in t]),t)
        if u!=t: write(fp,u)
    fp=os.path.join(root,'scripts/public-tree-exemptions.json')
    if os.path.exists(fp) and sp['file'] in read(fp):
        t=read(fp)
        sha={hashlib.sha256(l.encode()).hexdigest():p for p,x in texts.items() for l in x.split('\n')}
        def ex(g):
            q=re.search(r'"([0-9a-f]{64})"',g.group(0))
            p=sha.get(q.group(1)) if q else None
            if q and p is None:   # the line itself was given a new address: find it by what it says without addresses
                hops='|'.join([sp['back']]+list(sp['var'].values())); bare=lambda l:re.sub(r'\b(?:%s)\.'%hops,'',l).strip()
                was=[l for l in old.split('\n') if hashlib.sha256(l.encode()).hexdigest()==q.group(1)]
                now=[(p2,l) for p2,x in texts.items() for l in x.split('\n') if was and bare(l)==bare(was[0])]
                if now: return g.group(0).replace(sp['file'],now[0][0]).replace(q.group(1),hashlib.sha256(now[0][1].encode()).hexdigest())
            if p is None: print('  exemption not found again:',g.group(0)[:200])
            return g.group(0).replace(sp['file'],p or sp['file'])
        u=re.sub(r'\{[^{}]*%s[^{}]*\}'%re.escape(sp['file']),ex,t)
        if u!=t: write(fp,u)
if __name__=='__main__':
    args=sys.argv[1:]; only=args[:1]==['--unlisted']; args=args[only:]
    here=os.path.dirname(os.path.abspath(__file__)); root=args[0] if args else '.'
    for sp in map(spec,args[1:] or [os.path.join(here,n+'.cut') for n in('travel','dig','screen')]):
        if only: print(*unlisted(root,sp),sep='\n')
        else: cut(root,sp)
    finish()
