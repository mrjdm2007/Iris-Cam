import numpy as np, skimage.data as d, cv2
from scipy.ndimage import shift as ndshift, gaussian_filter
rng=np.random.default_rng(3)
W,H=1600,1200
def rs(a): return cv2.resize(a,(W,H),interpolation=cv2.INTER_CUBIC).astype(np.float32)/255
def lin(v): return np.where(v<=0.04045,v/12.92,((v+0.055)/1.055)**2.4)
def enc(l): l=np.clip(l,0,1); return np.where(l<=0.0031308,l*12.92,1.055*l**(1/2.4)-0.055)
room=lin(rs(d.coffee())); sky=lin(rs(d.rocket()))
# window mask: bright rectangle with fairly crisp edge + frame
m=np.zeros((H,W),np.float32); m[220:780,300:1250]=1
m=gaussian_filter(m,2.0)
rad=room*0.045*(1-m[...,None]) + sky*7.0*m[...,None]   # room ~ -4.5EV, window up to +2.8EV above 0EV white
def cam(radiance,e,seed):
    r=np.random.default_rng(seed)
    x=radiance*e
    x=x+r.normal(0,1,x.shape)*(0.004+0.02*np.sqrt(np.clip(x,0,1)))*0.6   # read + shot noise (linear)
    v=enc(np.clip(x,0,1))
    v=v+0.10*(v-0.5)*(1-np.abs(2*v-1))*0  # keep plain
    return (np.clip(v,0,1)*255+0.5).astype(np.uint8)
exps=[2**-0.8,1,2**0.8]
shifts=[(2.6,-1.7),(0,0),(-3.3,2.4)]   # (dx,dy) hand shake, subpixel
for k,(e,s) in enumerate(zip(exps,shifts)):
    r=np.stack([ndshift(rad[...,c],(s[1],s[0]),order=3,mode='nearest') for c in range(3)],-1)
    if k in (0,2):   # moving object (bright ball) at a different place per frame
        cx,cy=[1000,0,700][k],[650,0,980][k]
        yy,xx=np.mgrid[:H,:W]; ball=((xx-cx)**2+(yy-cy)**2<60**2).astype(np.float32)
        ball=gaussian_filter(ball,1.5)[...,None]
        r=r*(1-ball)+np.array([0.5,0.2,0.1])[None,None,:]*ball
    img=cam(r,e,10+k)
    cv2.imwrite(f'data/f{k}.png',cv2.cvtColor(img,cv2.COLOR_RGB2BGR))
print('ok')
