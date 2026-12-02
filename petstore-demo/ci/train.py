"""Training run for profile-guided optimization: starts the instrumented petstore, sends a mixed workload and leaves the profile.
usage: train.py [<exe> <cwd> <out.profraw> [rounds]]
Without arguments it is a command for `nabu-native-image --pgo-train`: the program is $NABU_PGO_EXE, it runs in the directory
of that executable and the profile goes to $LLVM_PROFILE_FILE (the rounds: $TRAIN_ROUNDS, default 40).
The server is killed, so there is no atexit: the profile runtime writes it every NABU_PROFILE_WRITE_EVERY seconds."""
import http.client, json, os, signal, subprocess, sys, time

if len(sys.argv) > 3:
    exe, cwd, raw = sys.argv[1], sys.argv[2], sys.argv[3]
else:
    exe, raw = os.environ['NABU_PGO_EXE'], os.environ['LLVM_PROFILE_FILE']
    cwd = os.path.dirname(exe)
rounds = int(sys.argv[4]) if len(sys.argv) > 4 else int(os.environ.get('TRAIN_ROUNDS', '40'))
env = dict(os.environ, LLVM_PROFILE_FILE=raw, NABU_PROFILE_WRITE_EVERY='5', NABU_PROFILE_VERBOSE='1')
tlog = open(os.path.join(cwd, 'train.log'), 'wb')
p = subprocess.Popen([exe], cwd=cwd, env=env, stdout=tlog, stderr=subprocess.STDOUT)
c = None
t0 = time.time()
while time.time() - t0 < 300:
    try:
        c = http.client.HTTPConnection('127.0.0.1', 8080, timeout=10)
        c.request('GET', '/pet/2'); r = c.getresponse(); r.read()
        if r.status == 200:
            break
    except Exception:
        time.sleep(0.2)
else:
    p.kill()
    sys.exit('the instrumented petstore did not start')


def call(m, path, body=None, ctype='application/json'):
    h = {'Content-Type': ctype} if body is not None else {}
    c.request(m, path, body=body, headers=h); r = c.getresponse(); r.read(); return r.status


gets = ['/pet/2', '/pet/2', '/pet/2', '/pet/findByStatus?status=available', '/pet/findByStatus?status=available',
        '/store/inventory', '/store/inventory', '/pet/1', '/pet/findByTags?tags=friendly', '/store/order/1',
        '/user/user1', '/pet/999']
for rnd in range(rounds):
    for _ in range(100):
        for g in gets:
            call('GET', g)
    pid = 900 + rnd
    body = json.dumps({"id": pid, "name": "T%d" % rnd, "status": "available", "photoUrls": ["u"],
                       "category": {"id": 81, "name": "c"}, "tags": [{"id": 81, "name": "tt"}]})
    call('POST', '/pet', body); call('PUT', '/pet', body); call('GET', '/pet/%d' % pid)
    call('POST', '/pet/%d?name=x&status=pending' % pid, None); call('DELETE', '/pet/%d' % pid)
    for g in ('/v3/api-docs', '/swagger-ui/index.html'):
        call('GET', g)
time.sleep(12)  # at least one periodic write after the last request
p.send_signal(signal.SIGKILL)
p.wait()
print('trained', rounds, 'rounds; profraw bytes', os.path.getsize(raw) if os.path.exists(raw) else None)
