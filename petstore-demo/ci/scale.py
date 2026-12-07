"""Measures how the requests per second of the petstore scale with the number of cores of the server (Linux only).
usage: scale.py <exe> <cwd> <server cores> <connections> <seconds per endpoint> [--perf <perf.data path>]
<server cores> is a number (the first K cpus), pK (K cpus on K different physical cores, so no two hyperthreads of one
core) or a list such as 0,2. With --perf, `perf record` runs on the server during the three measured phases.
The server is pinned to the first <cores> cores of the machine, the clients (one process per remaining core, several
keep-alive connections each) to the others, so the load generator does not take the cores that are measured.
Prints per endpoint: requests per second, the CPU use of the server in cores (utime+stime) and p50/p99 latency."""
import http.client, os, subprocess, sys, threading, time, multiprocessing

multiprocessing.set_start_method('fork')  # Python 3.14 defaults to forkserver, which runs this script again
exe, cwd = sys.argv[1], sys.argv[2]
spec = sys.argv[3]
conns, secs = int(sys.argv[4]), float(sys.argv[5])
perf_out = sys.argv[sys.argv.index('--perf') + 1] if '--perf' in sys.argv else None
all_cores = sorted(os.sched_getaffinity(0))


def physical_first(cpus):
    seen, picked = set(), []
    for c in cpus:
        sib = open(f'/sys/devices/system/cpu/cpu{c}/topology/thread_siblings_list').read().strip()
        if sib not in seen:
            seen.add(sib)
            picked.append(c)
    return picked


if spec.startswith('p'):
    server = physical_first(all_cores)[:int(spec[1:])]
elif ',' in spec:
    server = [int(x) for x in spec.split(',')]
else:
    server = all_cores[:int(spec)]
k = spec
server_cores = set(server)
client_cores = set(all_cores) - server_cores or set(all_cores[-1:])
PATHS = ('/pet/2', '/pet/findByStatus?status=available', '/store/inventory')


def client(path, count_conns, stop_at, out):
    os.sched_setaffinity(0, client_cores)
    lat, lock = [], threading.Lock()

    def one():
        c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=30)
        mine = []
        while time.perf_counter() < stop_at:
            s = time.perf_counter()
            c.request('GET', path); r = c.getresponse(); r.read()
            assert r.status == 200, (path, r.status)
            mine.append(time.perf_counter() - s)
        with lock:
            lat.extend(mine)

    ts = [threading.Thread(target=one) for _ in range(count_conns)]
    [t.start() for t in ts]
    [t.join() for t in ts]
    out.put(lat)


def cpu(pid):
    f = open(f'/proc/{pid}/stat').read().rsplit(')', 1)[1].split()
    return (int(f[11]) + int(f[12])) / os.sysconf('SC_CLK_TCK')


log = open(os.path.join(cwd, f'run-{k}{os.environ.get("SCALE_LABEL", "")}.log'), 'wb')
p = subprocess.Popen([exe], cwd=cwd, stdout=log, stderr=subprocess.STDOUT,
                     preexec_fn=lambda: os.sched_setaffinity(0, server_cores))
t0 = time.time()
while time.time() - t0 < 180:
    try:
        c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=5)
        c.request('GET', '/pet/2'); r = c.getresponse(); r.read()
        if r.status == 200:
            break
    except Exception:
        time.sleep(0.2)
else:
    p.kill()
    sys.exit('petstore did not start')
procs = max(1, len(client_cores))
per = max(1, -(-conns // procs))
print(f'server cores {sorted(server_cores)}, client cores {sorted(client_cores)}, {procs} client processes x {per} connections')


def phase(path, duration):
    q = multiprocessing.Queue()
    stop_at = time.perf_counter() + duration
    ps = [multiprocessing.Process(target=client, args=(path, per, stop_at, q)) for _ in range(procs)]
    c0, s = cpu(p.pid), time.perf_counter()
    [x.start() for x in ps]
    lat = [x for _ in ps for x in q.get()]
    el = time.perf_counter() - s
    [x.join() for x in ps]
    return lat, el, cpu(p.pid) - c0


try:
    for path in PATHS:
        phase(path, 10)  # warm-up of every endpoint
    perf = None
    if perf_out:
        perf = subprocess.Popen(['perf', 'record', '-F', '999', '-g', '-o', perf_out, '-p', str(p.pid)],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(1)
    for path in PATHS:
        lat, el, used = phase(path, secs)
        lat.sort()
        print(f'{k} cores {path}: {len(lat) / el:.0f} req/s, server {used / el:.2f} cores busy, '
              f'p50 {lat[len(lat) // 2] * 1000:.2f} ms, p99 {lat[int(len(lat) * 0.99)] * 1000:.2f} ms')
    if perf:
        import signal
        perf.send_signal(signal.SIGINT); perf.wait()
    rss = [l for l in open(f'/proc/{p.pid}/status') if l.startswith('VmRSS')][0].split()[1]
    print(f'{k} cores rss {int(rss) / 1024:.0f} MB')
finally:
    p.terminate()
    try:
        p.wait(10)
    except subprocess.TimeoutExpired:
        p.kill()
