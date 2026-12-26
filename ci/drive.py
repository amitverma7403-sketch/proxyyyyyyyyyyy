import asyncio,struct,json,hashlib,os,re,subprocess,sys,time,threading,base64
H=struct.Struct(">BIH"); FAILS=[]
def sh(*a,t=60):
    try: return subprocess.run(["adb",*a],capture_output=True,text=True,timeout=t,errors="replace").stdout
    except subprocess.TimeoutExpired: return ""
def s(c,t=60): return sh("shell",c,t=t)
def ok(n,c,x=""):
    print(("PASS " if c else "FAIL ")+n,x,flush=True)
    if not c: FAILS.append(n)
VER={"latest":0}
class Phone:
    gone=False; cur=None; n=0; reports=[]; upd=[]; loads={}; pend={}; got={}; ends={}; sid=0
P=Phone
async def client(r,w):
    try:
        head=(await r.readuntil(b"\r\n\r\n")).decode("latin-1"); m,u=head.split(" ")[:2]
        cl=int((re.search(r"content-length: (\d+)",head,re.I) or [0,0])[1]); body=await r.readexactly(cl) if cl else b""
        if u.startswith("/agent/link"):
            if "tok1" not in head or P.gone: w.write(b"HTTP/1.1 401 x\r\nX-NodeMax-Link: 1\r\n\r\n"); w.close(); return
            w.write(b"HTTP/1.1 101 Switching\r\nX-NodeMax-Link: 1\r\n\r\n"); P.cur=(r,w); P.n+=1; me=P.cur
            try:
                while True:
                    ty,sid,ln=H.unpack(await r.readexactly(7)); b=await r.readexactly(ln)
                    if ty==2:
                        P.got.setdefault(sid,bytearray()).extend(b); w.write(H.pack(4,sid,4)+struct.pack(">I",ln))
                    elif ty==7:
                        f=P.pend.pop(sid,None)
                        if f and not f.done(): f.set_result(b[0])
                    elif ty==3:
                        e=P.ends.get(sid); e and e.set()
                    elif ty==6 and b'"upd"' in b: P.upd.append(json.loads(b)["upd"]); print("phone says:",P.upd[-1],flush=True)
                    elif ty==6:
                        P.reports.append(json.loads(b)); j=json.dumps({"managed":True,"notices":[],"commands":[],"wake":"auto","hb_secs":45,"carried_today":12345678,"ip":"203.0.113.7"}).encode(); w.write(H.pack(6,0,len(j))+j)
            finally:
                if P.cur is me: P.cur=None
            return
        if u.startswith("/v"): P.loads[u]=P.loads.get(u,0)+1; b=open(u[1:].split("?")[0],"rb").read(); ct="application/octet-stream"
        else:
            ct="application/json"
            j={"/app/api/config":{"rate_paise":1500,"signup":True},"/app/api/join":{"token":"m"},"/app/api/me":{"name":"Test","phone":"9999999999","notices":[]},"/app/api/connect":{"panel":"","token":"tok1"}}.get(u.split("?")[0],{})
            if u.startswith("/app/api/version"): j=VER
            b=json.dumps(j).encode()
        w.write(f"HTTP/1.1 200 OK\r\nContent-Type: {ct}\r\nContent-Length: {len(b)}\r\nConnection: close\r\n\r\n".encode()+b); await w.drain()
    except Exception: pass
    w.close()
async def fetch(n=3000000,t=25):
    """download n bytes through the phone from this machine"""
    if not P.cur: return "no link"
    w=P.cur[1]; P.sid+=1; sid=P.sid; f=asyncio.get_running_loop().create_future(); P.pend[sid]=f; P.ends[sid]=asyncio.Event(); P.got[sid]=bytearray()
    d=struct.pack(">H",9000)+b"10.0.2.2"; t0=time.time(); w.write(H.pack(1,sid,len(d))+d)
    try:
        c=await asyncio.wait_for(f,t)
        if c: return f"open code {c}"
        q=str(n).encode()+b"\n"; w.write(H.pack(2,sid,len(q))+q)
        await asyncio.wait_for(P.ends[sid].wait(),t)
    except Exception as e: return "no answer "+repr(e)
    return "ok %.2fs"%(time.time()-t0) if bytes(P.got[sid])==(b"abcdefghij"*(n//10+1))[:n] else f"wrong data {len(P.got[sid])}"
async def target(r,w):
    n=int(await r.readline()); w.write((b"abcdefghij"*(n//10+1))[:n]); await w.drain(); w.close()
async def th(f,*a): return await asyncio.to_thread(f,*a)
def dump():
    s("uiautomator dump /sdcard/u.xml"); return s("cat /sdcard/u.xml")
def tap(*texts,tries=10):
    for _ in range(tries):
        x=dump()
        if "isn't responding" in x or "isn&apos;t responding" in x:  # the emulator's own launcher, not this app
            m=re.search(r'text="Close app"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x)
            print("launcher popup closed"); m and s(f"input tap {(int(m[1])+int(m[3]))//2} {(int(m[2])+int(m[4]))//2}"); time.sleep(4); s(f"am start -n {PK}/.MainActivity"); time.sleep(3); continue
        for tx in texts:
            m=re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%re.escape(tx),x,re.I)
            if m:
                a,b,c,d=map(int,m.groups()); s(f"input tap {(a+c)//2} {(b+d)//2}"); return tx
        time.sleep(1.5)
    print("not found",texts,re.findall(r'text="([^"]+)"',x)[:30],flush=True); return None
def shot(n):
    s(f"screencap -p /sdcard/{n}.png"); sh("pull",f"/sdcard/{n}.png",f"shots/{n}.png")
    subprocess.run(["convert",f"shots/{n}.png","-resize","400x","-quality","60",f"shots/{n}.jpg"])
    if not os.path.exists(f"shots/{n}.jpg"): return
    print("SHOT",n,base64.b64encode(open(f"shots/{n}.jpg","rb").read()).decode(),flush=True)
def recent(): return [l.strip() for l in s("dumpsys activity recents").splitlines() if re.search(r"\* Recent #\d+: .*nodemax",l)]
def field(i,v):
    x=dump(); m=list(re.finditer(r'class="android.widget.EditText"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x))
    a,b,c,d=map(int,m[i].groups()); s(f"input tap {(a+c)//2} {(b+d)//2}"); time.sleep(1); s(f"input text {v}"); time.sleep(.5)
async def until(f,t):
    e=time.time()+t
    while time.time()<e:
        if f(): return True
        await asyncio.sleep(.5)
    return False
PK="com.nodemax.app"
def code(): return int((re.search(r"versionCode=(\d+)",s(f"dumpsys package {PK}")) or [0,0])[1])
async def main():
    os.makedirs("shots",exist_ok=True)
    await asyncio.start_server(client,"0.0.0.0",8080); await asyncio.start_server(target,"0.0.0.0",9000)
    await th(sh,"root"); await asyncio.sleep(3); await th(sh,"wait-for-device")
    print(await th(sh,"install","-g","v1.apk")); await th(s,"svc power stayon true")
    await asyncio.sleep(25); await th(s,f"am start -n {PK}/.MainActivity"); await asyncio.sleep(6); await th(shot,"1-intro")
    await th(tap,"I agree, continue"); await asyncio.sleep(1); await th(tap,"Allow and continue"); await asyncio.sleep(2)
    await asyncio.sleep(5); await th(shot,"1b-sim"); x=await th(dump); hint="Choose a phone number" in x
    if hint: await th(tap,"(555) 123-4567"); await asyncio.sleep(3)
    elif "Who uses" not in x: await th(s,"input keyevent 4"); await asyncio.sleep(2)
    x=await th(dump); ok("SIM number filled in by one tap",not hint or "5551234567" in x,hint)
    await th(field,0,"Amit"); await th(s,"input keyevent 111")
    b=list(re.finditer(r'class="android.widget.EditText"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',await th(dump)))[1]; a1,b1,c1,d1=map(int,b.groups())
    await th(s,f"input tap {c1-30} {(b1+d1)//2}"); await th(s,"input keyevent KEYCODE_MOVE_END"); await th(s,"input keyevent "+" ".join(["67"]*11)); await th(s,"input text 9999999999"); await th(s,"input keyevent 111"); await asyncio.sleep(1)
    await th(tap,"Continue"); await asyncio.sleep(2)
    if hint: await th(shot,"1c-differs"); ok("asks when number is not the SIM's",bool(await th(tap,"Keep 9999999999")))
    await asyncio.sleep(3); await th(shot,"2-home"); await asyncio.sleep(2)
    await th(shot,"3-battery"); ok("battery question shown",bool(await th(tap,"Allow","ALLOW")))
    ok("link up",await until(lambda:P.cur,20)); await asyncio.sleep(3); print("report",json.dumps(P.reports[-1:]))
    ok("traffic",(r:=await fetch()).startswith("ok"),r); await asyncio.sleep(2); await th(shot,"4-connected")
    n=P.n
    await th(s,"input keyevent KEYCODE_HOME"); await asyncio.sleep(1); await th(s,"input keyevent KEYCODE_APP_SWITCH"); await asyncio.sleep(3)
    await th(shot,"5-recents"); print("before swipe",await th(recent))
    for y0,y1,ms in ((1300,100,250),(1500,200,150),(1000,50,120),(1700,300,400),(1200,20,80)):
        await th(s,f"input swipe 540 {y0} 540 {y1} {ms}"); await asyncio.sleep(3)
        if not await th(recent): break
    left=await th(recent); await th(shot,"5b"); ok("swiped out of recents",not left,left); await th(s,"input keyevent KEYCODE_HOME")
    await asyncio.sleep(6); ok("still works after swipe",(r:=await fetch()).startswith("ok"),r+f" links {P.n-n}")
    for i in range(2):
        pid=(await th(s,f"pidof {PK}")).strip(); await th(s,f"kill -9 {pid}"); t=time.time()
        up=await until(lambda:P.cur is None,5) and await until(lambda:P.cur,90); ok(f"killed process {i+1} comes back",up,"%.0fs"%(time.time()-t))
        await asyncio.sleep(3)
    ok("traffic after kill",(r:=await fetch()).startswith("ok"),r)
    await th(s,"svc power stayon false"); await th(s,"dumpsys battery unplug; dumpsys battery set status 3"); await th(s,"input keyevent 223"); await asyncio.sleep(2)
    j=json.dumps({"q":"info"}).encode(); P.cur and P.cur[1].write(H.pack(6,0,len(j))+j); await asyncio.sleep(20)
    wl=await th(s,"dumpsys power"); held=[l.strip() for l in wl.split("Wake Locks:")[-1].splitlines() if "nodemax" in l and "PARTIAL" in l]; ok("no wake lock while idle",not held,held)
    print("deep sleep:",(await th(s,"dumpsys deviceidle force-idle")).strip()); await asyncio.sleep(30)
    r=[await fetch() for _ in range(3)]; ok("works in deep sleep",all(x.startswith("ok") for x in r),r)
    await th(s,"dumpsys deviceidle unforce"); await th(s,"dumpsys battery reset")
    n=P.n; await th(s,"cmd connectivity airplane-mode enable"); gone=await until(lambda:P.cur is None,40); await asyncio.sleep(5)
    await th(s,"cmd connectivity airplane-mode disable"); t=time.time(); up=await until(lambda:P.n>n and P.cur,90); ok("flight mode off: back by itself",up,f"noticed offline: {gone}, back in %.0fs"%(time.time()-t))
    await asyncio.sleep(20); await until(lambda:P.cur,30); ok("traffic after flight mode",(r:=await fetch()).startswith("ok"),r); await asyncio.sleep(10); await until(lambda:P.cur,30)
    # 20 at a time for two minutes, with site names that never resolve in between
    good=bad=0; e=time.time()+120; slow=0
    async def one():
        nonlocal good,bad,slow
        while time.time()<e:
            t=time.time(); x=await fetch(20000); slow=max(slow,time.time()-t)
            if x.startswith("ok"): good+=1
            else: bad+=1; print("load:",x)
            await asyncio.sleep(.3)
    n0=P.n; await asyncio.gather(*[one() for _ in range(20)]); ok("20 at once for 2 minutes",bad==0 and good>300 and P.n==n0,(good,bad,"slowest %.1fs"%slow,"reconnects",P.n-n0)); print("diag",P.reports[-1].get("diag"))
    # auto connect rules
    await th(s,"input keyevent 224"); await th(s,"wm dismiss-keyguard"); await th(s,f"am start -n {PK}/.MainActivity"); await asyncio.sleep(3); await th(tap,"Disconnect"); ok("Disconnect works",await until(lambda:P.cur is None,10))
    await th(s,"input keyevent KEYCODE_HOME"); await asyncio.sleep(16); await th(s,f"am start -n {PK}/.MainActivity"); await asyncio.sleep(6); ok("stays off after Disconnect",P.cur is None)
    await th(tap,"Connect"); ok("Connect works",await until(lambda:P.cur,20)); await asyncio.sleep(2)
    Phone.gone=True; P.cur[1].close(); await asyncio.sleep(8); Phone.gone=False; await th(s,"input keyevent KEYCODE_HOME"); await asyncio.sleep(16); await th(s,f"am start -n {PK}/.MainActivity"); ok("deleted in the panel: opening the app connects again",await until(lambda:P.cur,20)); await asyncio.sleep(3)
    if hint: ok("report carries the SIM number",P.reports[-1].get("sim_number")=="5551234567",P.reports[-1].get("sim_number"))
    ok("report carries the build",P.reports[-1].get("app_code")==1001)
    # update from the app with ONE tap, starting without the "install apps" permission
    def offer(v): b=open(v,"rb").read(); c=int(re.sub(r"\D","",v))+1000; VER.clear(); VER.update(latest=c,name=v,url=f"http://10.0.2.2:8080/{v}",sha256=hashlib.sha256(b).hexdigest(),size=len(b))
    offer("v2.apk"); await th(s,"input keyevent 224"); await th(s,"wm dismiss-keyguard"); await th(s,f"am force-stop com.android.settings"); await th(s,f"am start -n {PK}/.MainActivity"); await asyncio.sleep(3)
    for _ in range(3):
        if "Check for updates" in await th(dump): break
        await th(s,"input swipe 540 1700 540 600 300"); await asyncio.sleep(1)
    await th(tap,"Check for updates"); await asyncio.sleep(3)
    for _ in range(3): await th(s,"input swipe 540 700 540 1900 200")
    await asyncio.sleep(1); await th(shot,"6-update"); n=P.n; ok("Update now tapped once",bool(await th(tap,"Update now"))); await asyncio.sleep(3)
    print("on screen:",re.findall(r'text="([^"]+)"',await th(dump))[:8])
    await th(s,f"appops set {PK} REQUEST_INSTALL_PACKAGES allow"); await th(s,"input keyevent 4"); await asyncio.sleep(9); await th(shot,"6b-install")
    if code()!=1002: print("Android asks:",await th(tap,"Update","Install"))
    ok("installed after one tap in the app",await until(lambda:code()==1002,60),code()); ok("downloaded only once",P.loads.get("/v2.apk")==1,P.loads)
    ok("reconnects after update",await until(lambda:P.n>n and P.cur,60)); await asyncio.sleep(4); j=json.dumps({"update":True}).encode()
    await asyncio.sleep(40)  # Android allows one silent update per 30 seconds
    offer("v3.apk"); await th(s,"input keyevent KEYCODE_HOME"); await asyncio.sleep(2); n=P.n
    P.cur and P.cur[1].write(H.pack(6,0,len(j))+j)
    sdk=int((await th(s,"getprop ro.build.version.sdk")).strip()); done=await until(lambda:code()==1003,40)
    if sdk>=31: ok("update 2 fully silent",done,code()); ok("reconnects after silent update",await until(lambda:P.n>n and P.cur,60))
    else:
        ok("older Android reports it needs a tap",any("needs a tap" in x for x in P.upd),P.upd)
        await th(s,f"am start -n {PK}/.MainActivity"); await asyncio.sleep(4); await th(shot,"6c"); print("install window opens by itself:",await th(tap,"Update","Install")); ok("installed",await until(lambda:code()==1003,60),code()); ok("still one download",P.loads.get("/v3.apk")==1,P.loads); await until(lambda:P.n>n and P.cur,60)
    ok("traffic at the end",(r:=await fetch()).startswith("ok"),r)
    await th(s,f"am start -n {PK}/.MainActivity"); await asyncio.sleep(3); await th(shot,"7-end")
    cr=await th(s,"logcat -d -b crash"); ok("no crash","nodemax" not in cr,cr[:1500])
    n=P.n; await th(sh,"reboot"); await until(lambda:P.cur is None,30); t0=time.time(); await th(lambda:sh("wait-for-device",t=300))
    ok("comes back after a phone restart",await until(lambda:P.n>n and P.cur,240),"%.0fs"%(time.time()-t0)); await th(sh,"root"); await asyncio.sleep(3)
    print("log:",(await th(s,f"cat /data/data/{PK}/files/app.log"))[-1500:])
    print("RESULT",("FAILED "+str(FAILS)) if FAILS else "ALL PASSED",flush=True); os._exit(1 if FAILS else 0)
asyncio.run(asyncio.wait_for(main(),1900))
