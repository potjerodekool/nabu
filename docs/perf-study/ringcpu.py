"""ringcpu.py <exe> <cwd> <ring MB, 0 = none> <W requests per endpoint after the trigger>: Mcycles per request"""
import ctypes, ctypes.wintypes as w, http.client, subprocess, sys, time, os
exe, cwd, mb, W = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
trig = 'C:/Users/evert/AppData/Local/Temp/ring.trig'
if os.path.exists(trig): os.remove(trig)
env = dict(os.environ)
if mb: env.update(NABU_RING_MB=str(mb), NABU_RING_TRIGGER=trig)
p = subprocess.Popen([exe], cwd=cwd, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
k32 = ctypes.windll.kernel32
k32.OpenProcess.restype = w.HANDLE; k32.OpenProcess.argtypes = [w.DWORD, w.BOOL, w.DWORD]
h = k32.OpenProcess(0x1000, False, p.pid)
k32.QueryProcessCycleTime.argtypes = [w.HANDLE, ctypes.POINTER(ctypes.c_ulonglong)]
def cycles():
    v = ctypes.c_ulonglong(); k32.QueryProcessCycleTime(h, ctypes.byref(v)); return v.value / 1e6
def get(path):
    c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=5)
    c.request('GET', path); r = c.getresponse(); r.read(); c.close(); return r.status
t0 = time.time()
while time.time() - t0 < 90:
    try:
        if get('/pet/2') == 200: break
    except Exception: time.sleep(0.5)
paths = ['/pet/2', '/pet/findByStatus?status=available', '/store/inventory']
c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=5)
for pth in paths:
    for _ in range(3000):
        c.request('GET', pth); r = c.getresponse(); r.read()
c.close()
if mb: open(trig, 'w').close()
time.sleep(1)
res = []
try:
    for pth in paths:
        for _ in range(20): get(pth)
        c0 = cycles()
        for _ in range(W): get(pth)
        res.append((cycles() - c0) / W)
    print(f'ring {mb:3} MB W={W}: ' + '  '.join(f'{x:.3f}' for x in res) + ' Mcycles/request')
except Exception as e:
    print(f'ring {mb} MB W={W}: failed', repr(e)[:60])
p.kill()
if os.path.exists(trig): os.remove(trig)
