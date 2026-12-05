"""Counts the system calls and the context switches per request of the petstore (Linux only; needs strace).
usage: syscalls.py <exe> <cwd> [requests per endpoint]
One keep-alive connection, one request at a time, as in load.py. For every endpoint: strace -f -c on the server during
the measured requests (calls per request, by system call) and the context switches of all its threads (/proc/<pid>/task)."""
import http.client, os, signal, subprocess, sys, time

exe, cwd = sys.argv[1], sys.argv[2]
n = int(sys.argv[3]) if len(sys.argv) > 3 else 2000
log = open(os.path.join(cwd, 'run-sys.log'), 'wb')
p = subprocess.Popen([exe], cwd=cwd, stdout=log, stderr=subprocess.STDOUT)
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


def run(path, count):
    for _ in range(count):
        c.request('GET', path); r = c.getresponse(); r.read()
        assert r.status == 200, (path, r.status)


def switches():
    v = nv = 0
    for t in os.listdir(f'/proc/{p.pid}/task'):
        try:
            for l in open(f'/proc/{p.pid}/task/{t}/status'):
                if l.startswith('voluntary_ctxt_switches'):
                    v += int(l.split()[1])
                elif l.startswith('nonvoluntary_ctxt_switches'):
                    nv += int(l.split()[1])
        except OSError:
            pass
    return v, nv


try:
    paths = ('/pet/2', '/pet/findByStatus?status=available', '/store/inventory')
    for path in paths:
        run(path, 300)
    for path in paths:
        v0, nv0 = switches()
        s0 = time.perf_counter()
        run(path, n)
        el = time.perf_counter() - s0
        v1, nv1 = switches()
        print(f'{path}: {n / el:.0f} req/s, per request {(v1 - v0) / n:.1f} voluntary and {(nv1 - nv0) / n:.2f} involuntary '
              f'context switches, {len(os.listdir(f"/proc/{p.pid}/task"))} threads')
        out = os.path.join(cwd, 'strace.txt')
        st = subprocess.Popen(['strace', '-f', '-c', '-o', out, '-p', str(p.pid)], stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL)
        time.sleep(2)
        run(path, n)
        st.send_signal(signal.SIGINT); st.wait()
        print(f'system calls per request of {path} (under strace, so the speed above is not this run):')
        for l in open(out):
            f = l.split()
            if len(f) >= 5 and f[0].replace('.', '').isdigit() and f[3].isdigit():
                calls = int(f[3])
                if calls / n >= 0.2:
                    print(f'  {f[-1]:16} {calls / n:7.2f} per request, {f[0]}% of the time in them, {f[2]} s/call')
    # idle: the calls per second of a server that gets no request (a thread that polls on a clock shows up here)
    out = os.path.join(cwd, 'strace-idle.txt')
    st = subprocess.Popen(['strace', '-f', '-c', '-o', out, '-p', str(p.pid)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(10)
    st.send_signal(signal.SIGINT); st.wait()
    print('idle, calls per second (10 s, no requests):')
    for l in open(out):
        f = l.split()
        if len(f) >= 5 and f[0].replace('.', '').isdigit() and f[3].isdigit() and int(f[3]) / 10 >= 1:
            print(f'  {f[-1]:16} {int(f[3]) / 10:8.1f} per second')
    # the sequence of three requests, per thread, with times
    out = os.path.join(cwd, 'strace-seq.txt')
    st = subprocess.Popen(['strace', '-f', '-tt', '-e', 'trace=recvfrom,sendto,epoll_wait,epoll_ctl,futex,write,read', '-o', out, '-p', str(p.pid)],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(2)
    run('/pet/2', 3)
    time.sleep(1)
    st.send_signal(signal.SIGINT); st.wait()
    print('sequence of three requests of /pet/2 (pid, time, call):')
    for l in list(open(out))[:160]:
        print('  ' + l.rstrip()[:150])
finally:
    p.terminate()
    try:
        p.wait(10)
    except subprocess.TimeoutExpired:
        p.kill()
