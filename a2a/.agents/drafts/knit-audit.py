import sys,re,glob,os
root='/Users/eugene/Documents/JetBrains/projects/koog/docs/docs/a2a/'
files=[root+f for f in ['getting-started.md','errors.md','a2a-koog-integration.md','migration-from-v0_3.md']]+sorted(glob.glob(root+'server/*.md'))+sorted(glob.glob(root+'client/*.md'))+sorted(glob.glob(root+'v0_3/*.md'))
def audit(path):
    L=open(path).read().split('\n')
    blocks=[]  # (start,end,lang)
    i=0
    while i<len(L):
        m=re.match(r'^(\s*)```(\w*)',L[i])
        if m and m.group(2):
            j=i+1
            while not re.match(r'^\s*```\s*$',L[j]): j+=1
            blocks.append((i,j,m.group(2),'\n'.join(L[i+1:j])))
            i=j+1
        elif m:
            i+=1  # unlabeled opener
            while not re.match(r'^\s*```\s*$',L[i]): i+=1
            i+=1
        else: i+=1
    res=[]
    kb=[b for b in blocks if b[2]=='kotlin']
    for n,b in enumerate(kb):
        gradle=bool(re.search(r'^\s*(dependencies\s*\{|implementation\(|api\()',b[3],re.M))
        # next directive after block end
        k=b[1]+1; nxt=None
        while k<len(L):
            s=L[k].strip()
            if s.startswith('<!--- KNIT'): nxt='KNIT';break
            if s.startswith('<!--- CLEAR'): nxt='CLEAR';break
            if s.startswith('<!--- INCLUDE'): nxt='INCLUDE';break
            if s.startswith('```kotlin'): nxt='KOTLIN';break
            if s.startswith('```') and s!='```': 
                nxt='OTHER:'+s;break
            k+=1
        res.append((b[0]+1,gradle,nxt,k+1))
    return res
if __name__=='__main__':
    tot={}
    for f in files:
        r=audit(f); name=os.path.relpath(f,root)
        print('##',name,len(r))
        for ln,g,nxt,k in r:
            if g: cat='a gradle (->%s)'%nxt
            elif nxt=='KNIT': cat='b own'
            elif nxt in('INCLUDE','KOTLIN'): cat='c/d accumulates (next %s)'%nxt
            elif nxt=='CLEAR': cat='d dropped by CLEAR'
            else: cat='d never compiled (%s)'%nxt
            tot[cat[0]]=tot.get(cat[0],0)+1
            if '--all' in sys.argv or cat[0]!='b': print('  L%d %s'%(ln,cat))
    print(tot)
