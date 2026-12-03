#!/usr/bin/env python3
# 第六版：就一个 225 Hz 纯音，不叠任何东西，只让振幅变
import numpy as np, wave
SR=48000; BLOCK=240; TWO_PI=2*np.pi
F=225.0
def render(segs, total):
    nb=int(total*SR/BLOCK); buf=np.zeros(nb*BLOCK)
    ph=0.0; env=0.0; inc=TWO_PI*F/SR
    for bi in range(nb):
        t=bi*BLOCK/SR
        s=0.0
        for (t0,t1,v) in segs:
            if t0<=t<t1: s=v/255.0
        env += (0.36 if s>env else 0.09)*(s-env)
        for i in range(BLOCK):
            ph+=inc
            if ph>TWO_PI: ph-=TWO_PI
            buf[bi*BLOCK+i]=np.sin(ph)
    # 逐块套包络
    envs=np.zeros_like(buf)
    e=0.0
    for bi in range(nb):
        t=bi*BLOCK/SR
        s=0.0
        for (t0,t1,v) in segs:
            if t0<=t<t1: s=v/255.0
        e += (0.36 if s>e else 0.09)*(s-e)
        envs[bi*BLOCK:(bi+1)*BLOCK]=e
    return buf*envs

segs=[(0.0,2.2,255),(2.6,4.8,150),(5.2,6.4,40),(6.6,7.4,120),(7.6,8.6,220),(8.8,9.4,255)]
TOTAL=9.6
x=render(segs,TOTAL)
x=np.tanh(x*2.4)/0.98367
x=x/max(1e-9,np.max(np.abs(x)))*0.98
pcm=np.clip(x*32767,-32768,32767).astype('<i2')
with wave.open('/tmp/rumble6.wav','wb') as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR); w.writeframes(pcm.tobytes())
seg=x[int(0.4*SR):int(2.0*SR)]
spec=np.abs(np.fft.rfft(seg*np.hanning(len(seg)))); fr=np.fft.rfftfreq(len(seg),1/SR)
tot=np.sum(spec**2)
top=np.argsort(spec)[-4:][::-1]
print('峰值：', ', '.join('%.1fHz'%fr[i] for i in top))
print('225Hz 占比 %.1f%%'%(100*np.sum(spec[(fr>200)&(fr<250)]**2)/tot))
for f0 in (225,450,675,900,1125):
    m=(fr>f0-12)&(fr<f0+12); print('  %4dHz : %5.1f%%'%(f0,100*np.sum(spec[m]**2)/tot))
