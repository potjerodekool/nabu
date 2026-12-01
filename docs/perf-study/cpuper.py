"""CPU time per request (user+kernel of the whole process, all threads): cpuper.py <exe> <cwd> [N]"""
import ctypes, ctypes.wintypes as w, http.client, subprocess, sys, time
exe, cwd = sys.argv[1], sys.argv[2]
N = int(sys.argv[3]) if len(sys.argv) > 3 else 4000
p = subprocess.Popen([exe], cwd=cwd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
k32 = ctypes.windll.kernel32
k32.OpenProcess.restype = w.HANDLE
k32.OpenProcess.argtypes = [w.DWORD, w.BOOL, w.DWORD]
h = k32.OpenProcess(0x1000, False, p.pid)
k32.GetProcessTimes.argtypes = [w.HANDLE] + [ctypes.POINTER(w.FILETIME)] * 4
assert h  # PROCESS_QUERY_LIMITED_INFORMATION
k32.QueryProcessCycleTime.argtypes = [w.HANDLE, ctypes.POINTER(ctypes.c_ulonglong)]
def cpu():
    v = ctypes.c_ulonglong()
    k32.QueryProcessCycleTime(h, ctypes.byref(v))
    return v.value / 1e6, 0.0  # Mcycles
c = None
t0 = time.time()
while time.time() - t0 < 120:
    try:
        c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=5)
        c.request('GET', '/pet/2'); r = c.getresponse(); r.read()
        if r.status == 200: break
    except Exception:
        time.sleep(0.5)
paths = ['/pet/2', '/pet/findByStatus?status=available', '/store/inventory']
def hit(n, path):
    for _ in range(n):
        c.request('GET', path); r = c.getresponse(); r.read()
for path in paths:
    hit(3000, path)
    u0, k0 = cpu(); t = time.time()
    hit(N, path)
    el = time.time() - t; u1, k1 = cpu()
    print(f'{path[:30]:30} {N/el:6.0f} req/s  {(u1-u0)/N:.3f} Mcycles/request')
p.kill()
