"""Starts the petstore executable, waits for it, warms up and measures keep-alive requests per second per endpoint.
usage: load.py <exe> <cwd> [requests per endpoint] [--perf <perf.data path>]
With --perf, `perf record` runs on the process during the three measured phases (needs perf on the PATH)."""
import http.client, os, signal, subprocess, sys, time

exe, cwd = sys.argv[1], sys.argv[2]
n = int(sys.argv[3]) if len(sys.argv) > 3 and not sys.argv[3].startswith('--') else 5000
perf_out = sys.argv[sys.argv.index('--perf') + 1] if '--perf' in sys.argv else None

log = open(os.path.join(cwd, 'run.log'), 'wb')
p = subprocess.Popen([exe], cwd=cwd, stdout=log, stderr=subprocess.STDOUT)
t0 = time.time()
c = None
while time.time() - t0 < 180:
    try:
        c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=5)
        c.request('GET', '/pet/2'); r = c.getresponse(); r.read()
        if r.status == 200:
            break
    except Exception:
        time.sleep(0.2)
else:
    code = p.poll()
    p.kill()
    log.flush()
    print(open(os.path.join(cwd, 'run.log'), errors='replace').read()[-6000:])
    sys.exit(f'petstore did not start (exit code {code})')
print(f'start {time.time() - t0:.1f} s')


def run(path, count):
    lat = []
    for _ in range(count):
        s = time.perf_counter()
        c.request('GET', path); r = c.getresponse(); r.read()
        lat.append(time.perf_counter() - s)
        assert r.status == 200, (path, r.status)
    return lat


try:
    paths = ('/pet/2', '/pet/findByStatus?status=available', '/store/inventory')
    for path in paths:
        run(path, 300)  # warm-up of every endpoint
    perf = None
    if perf_out:
        perf = subprocess.Popen(['perf', 'record', '-F', '999', '-g', '-o', perf_out, '-p', str(p.pid)],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(1)
    for path in paths:
        s = time.perf_counter(); lat = run(path, n); el = time.perf_counter() - s
        lat.sort()
        print(f'{path}: {n / el:.0f} req/s, p50 {lat[len(lat) // 2] * 1000:.2f} ms, p99 {lat[int(len(lat) * 0.99)] * 1000:.2f} ms')
    if os.path.exists(f'/proc/{p.pid}/status'):  # Linux only
        rss = [l for l in open(f'/proc/{p.pid}/status') if l.startswith('VmRSS')][0].split()[1]
        print(f'rss {int(rss) / 1024:.0f} MB')
    if perf:
        perf.send_signal(signal.SIGINT); perf.wait()
finally:
    # also after a failed request: a petstore left running blocks the next build of the executable on Windows
    p.terminate()
    try:
        p.wait(10)
    except subprocess.TimeoutExpired:
        p.kill()
