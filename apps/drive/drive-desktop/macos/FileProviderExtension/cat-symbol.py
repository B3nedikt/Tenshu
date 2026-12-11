# Regenerates Assets.xcassets/tenshu.cat.symbolset/tenshu.cat.svg, the Finder sidebar glyph: the
# Control tray's cat (dome, ears, three whiskers a side, no face) drawn as an OUTLINE, to sit with
# Finder's other sidebar symbols. An SF Symbol is filled paths only, so every stroke is built here as
# a filled ring or capsule. Source: the gitignored docs/design/tenshu-icons/.../themed/control.svg.
#
#   python3 cat-symbol.py <control.svg> <out symbol.svg> <out preview.svg> [stroke cut height filled]
#
# ⚠ Compare variants in SEPARATE processes: AppKit caches a symbol by name, so drawing two
# `tenshu.cat`s from two bundles in one process shows the first twice.
import math, re, sys
SW=float(sys.argv[4]) if len(sys.argv)>4 else 2.8   # stroke width, source units (~SF Regular)
CUT=float(sys.argv[5]) if len(sys.argv)>5 else 8.0   # whiskers end here (left side; mirrored right)
H=float(sys.argv[6]) if len(sys.argv)>6 else 118.0   # glyph height, template units (~19 pt, the house symbol's)
FILLED_EARS=len(sys.argv)>7 and sys.argv[7]=='filled'  # the tray's solid ears; outline by default
CX,CY,RX,RY=32.609,49.965,18.0,22.0
def cubic(p0,p1,p2,p3,N=24):
    return [((1-t)**3*p0[0]+3*(1-t)**2*t*p1[0]+3*(1-t)*t*t*p2[0]+t**3*p3[0],
             (1-t)**3*p0[1]+3*(1-t)**2*t*p1[1]+3*(1-t)*t*t*p2[1]+t**3*p3[1]) for t in [i/N for i in range(1,N+1)]]
def quad(p0,p1,p2,n=64):
    return [((1-t)**2*p0[0]+2*(1-t)*t*p1[0]+t*t*p2[0],(1-t)**2*p0[1]+2*(1-t)*t*p1[1]+t*t*p2[1]) for t in [i/n for i in range(0,n+1)]]
def area(p): return sum(p[i][0]*p[(i+1)%len(p)][1]-p[(i+1)%len(p)][0]*p[i][1] for i in range(len(p)))/2
def orient(p,cw): return p if (area(p)>0)==cw else p[::-1]
def dedupe(p):
    out=[]
    for q in p:
        if not out or math.dist(out[-1],q)>1e-4: out.append(q)
    if math.dist(out[0],out[-1])<1e-4: out.pop()
    return out
def offset_closed(p,d):
    # p clockwise (y-down, positive area); d>0 grows outward
    p=dedupe(p); n=len(p); out=[]
    for i in range(n):
        a,b,c=p[i-1],p[i],p[(i+1)%n]
        def nrm(u,v):
            dx,dy=v[0]-u[0],v[1]-u[1]; l=math.hypot(dx,dy); return (-dy/l, dx/l)  # left normal in y-down = outward for cw
        n1=nrm(a,b); n2=nrm(b,c)
        bis=(n1[0]+n2[0],n1[1]+n2[1]); bl=math.hypot(*bis)
        if bl<1e-6: out.append((b[0]+n1[0]*d,b[1]+n1[1]*d)); continue
        bis=(bis[0]/bl,bis[1]/bl); cosh=bis[0]*n1[0]+bis[1]*n1[1]
        m=d/max(cosh,1e-6)
        if d>0 and abs(m)>2.2*abs(d):   # bevel instead of a long miter
            out.append((b[0]+n1[0]*d,b[1]+n1[1]*d)); out.append((b[0]+n2[0]*d,b[1]+n2[1]*d))
        else: out.append((b[0]+bis[0]*m,b[1]+bis[1]*m))
    return out
def ring(p,w):
    p=orient(p,True)
    o=offset_closed(p,w/2); i=offset_closed(p,-w/2)
    # which offset is outward? the larger area one
    if abs(area(o))<abs(area(i)): o,i=i,o
    return [orient(o,True),orient(i,False)]
def stroke_open(pts,w):
    r=w/2; L=[];R=[]
    for k,(x,y) in enumerate(pts):
        a=pts[max(k-1,0)]; b=pts[min(k+1,len(pts)-1)]
        dx,dy=b[0]-a[0],b[1]-a[1]; l=math.hypot(dx,dy); nx,ny=-dy/l*r,dx/l*r
        L.append((x+nx,y+ny)); R.append((x-nx,y-ny))
    def cap(c,nxt):
        tx,ty=c[0]-nxt[0],c[1]-nxt[1]; l=math.hypot(tx,ty); tx,ty=tx/l,ty/l
        pts_=[]
        # semicircle from left normal through tangent to right normal
        nx,ny=-ty,tx
        for j in range(1,12):
            th=math.pi*j/12
            pts_.append((c[0]+r*(nx*math.cos(th)+tx*math.sin(th)), c[1]+r*(ny*math.cos(th)+ty*math.sin(th))))
        return pts_
    e=cap(pts[-1],pts[-2]); s=cap(pts[0],pts[1])
    # orient caps so they continue L->R at the end, R->L at the start
    if math.dist(e[0],L[-1])>math.dist(e[-1],L[-1]): e=e[::-1]
    if math.dist(s[0],R[0])>math.dist(s[-1],R[0]): s=s[::-1]
    return orient(L+e+R[::-1]+s,True)
def inside_dome(p,pad):
    return ((p[0]-CX)/(RX+pad))**2+((p[1]-CY)/(RY+pad))**2<1 and p[1]<CY+pad
src=open(sys.argv[1]).read()
shapes=[]
# dome: half ellipse + base line
dome=[(CX-RX*math.cos(math.pi*j/96), CY-RY*math.sin(math.pi*j/96)) for j in range(97)]
shapes+=ring(dome,SW)
# ears: the tray's ears as triangles (tip, inner base, outer base), inset exactly toward the incenter
def tri_ring(A,B,C,w):
    a=math.dist(B,C); b=math.dist(A,C); c=math.dist(A,B); s_=(a+b+c)/2
    I=((a*A[0]+b*B[0]+c*C[0])/(2*s_),(a*A[1]+b*B[1]+c*C[1])/(2*s_))
    r=abs(area([A,B,C]))/s_; k=(r-w)/r
    inner=[(I[0]+(P[0]-I[0])*k,I[1]+(P[1]-I[1])*k) for P in (A,B,C)]
    return [orient([A,B,C],True)] if FILLED_EARS else [orient([A,B,C],True),orient(inner,False)]
shapes+=tri_ring((18.609,14.082),(29.367,24.200),(15.726,31.715),SW)
shapes+=tri_ring((46.445,13.730),(35.687,23.847),(49.327,31.362),SW)
# whiskers: start outside the dome outline, end at CUT
for m in re.finditer(r'd="M ([\d.]+) ([\d.]+) Q ([\d.]+) ([\d.]+) ([\d.]+) ([\d.]+)"',src):
    v=list(map(float,m.groups()))
    pts=quad((v[0],v[1]),(v[2],v[3]),(v[4],v[5]),200)
    left=v[4]<CX
    pts=[p for p in pts if not inside_dome(p,SW+0.9) and (p[0]>=CUT if left else p[0]<=2*CX-CUT)]
    shapes.append(stroke_open(pts[::4]+([pts[-1]] if (len(pts)-1)%4 else []),SW))
xs=[x for s in shapes for x,_ in s]; ys=[y for s in shapes for _,y in s]
minx,maxx,miny,maxy=min(xs),max(xs),min(ys),max(ys)
sc=H/(maxy-miny); bear=3.0; W=(maxx-minx)*sc
top=-35.23-H/2
def tx(p): return ((p[0]-minx)*sc+bear,(p[1]-miny)*sc+top)
D=' '.join('M'+' L'.join('%.2f %.2f'%tx(p) for p in s)+' Z' for s in shapes)
lm=1391.3; rm=lm+W+2*bear
svg=f'''<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
<!-- The Tenshu cat (the Control tray glyph) as an outline SF Symbol for the Finder sidebar.
     Generated by cat-symbol.py; see the README. -->
<svg version="1.1" xmlns="http://www.w3.org/2000/svg" width="3300" height="2200">
 <g id="Notes">
  <text id="template-version" x="133.0" y="1940.0" style="font-family:'LucidaGrande';font-size:13">Template v.3.0</text>
 </g>
 <g id="Guides">
  <line id="Baseline-S" style="fill:none;stroke:#27AAE1;stroke-width:0.5" x1="263" x2="3036" y1="696" y2="696"/>
  <line id="Capline-S" style="fill:none;stroke:#27AAE1;stroke-width:0.5" x1="263" x2="3036" y1="625.541" y2="625.541"/>
  <line id="Baseline-M" style="fill:none;stroke:#27AAE1;stroke-width:0.5" x1="263" x2="3036" y1="1126" y2="1126"/>
  <line id="Capline-M" style="fill:none;stroke:#27AAE1;stroke-width:0.5" x1="263" x2="3036" y1="1055.54" y2="1055.54"/>
  <line id="Baseline-L" style="fill:none;stroke:#27AAE1;stroke-width:0.5" x1="263" x2="3036" y1="1556" y2="1556"/>
  <line id="Capline-L" style="fill:none;stroke:#27AAE1;stroke-width:0.5" x1="263" x2="3036" y1="1485.54" y2="1485.54"/>
  <line id="left-margin-Regular-M" style="fill:none;stroke:#00AEEF;stroke-width:0.5" x1="{lm:.2f}" x2="{lm:.2f}" y1="1030" y2="1150"/>
  <line id="right-margin-Regular-M" style="fill:none;stroke:#00AEEF;stroke-width:0.5" x1="{rm:.2f}" x2="{rm:.2f}" y1="1030" y2="1150"/>
 </g>
 <g id="Symbols">
  <g id="Regular-M" transform="matrix(1 0 0 1 {lm:.2f} 1126)">
   <path d="{D}"/>
  </g>
 </g>
</svg>
'''
open(sys.argv[2],'w').write(svg)
pv=f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 {top-4:.1f} {W+2*bear:.1f} {H+8:.1f}" width="{(W+2*bear)*4:.0f}" height="{(H+8)*4:.0f}"><rect x="0" y="{top-4}" width="999" height="999" fill="#fff"/><path fill="#000" d="{D}"/></svg>'
open(sys.argv[3],'w').write(pv)
print('W %.1f H %.1f aspect %.2f stroke %.1f units'%(W,H,W/H,SW*sc))
