"""Starts the executable a number of times and reports the time to the first answer and Spring's own start time."""
import re
import socket
import statistics
import subprocess
import sys
import time
import urllib.request

executable = sys.argv[1]
runs = int(sys.argv[2]) if len(sys.argv) > 2 else 20

with socket.socket() as probe:
    if probe.connect_ex(('127.0.0.1', 8080)) == 0:
        sys.exit('port 8080 is in use')

answers, started, first = [], [], None
for run in range(runs + 1):
    with open('run.log', 'w') as log:
        begin = time.perf_counter()
        process = subprocess.Popen([executable], stdout=log, stderr=subprocess.STDOUT)
    while True:
        try:
            # a short time limit: Windows otherwise tries a refused connection again only after half a second
            socket.create_connection(('127.0.0.1', 8080), timeout=0.05).close()
            body = urllib.request.urlopen('http://127.0.0.1:8080/', timeout=5).read()
            break
        except OSError:
            if process.poll() is not None or time.perf_counter() - begin > 30:
                process.kill()
                sys.exit('no answer:\n' + open('run.log', errors='replace').read()[-4000:])
            time.sleep(0.002)
    milliseconds = (time.perf_counter() - begin) * 1000
    process.terminate()
    process.wait()
    time.sleep(0.3)
    match = re.search(r'Started \S+ in ([0-9.]+) seconds', open('run.log', errors='replace').read())
    if body != b'Hello, world' or not match:
        sys.exit(f'unexpected answer {body!r}, start line {match}')
    if run == 0:  # the first start reads the executable from disk
        first = (milliseconds, float(match.group(1)))
    else:
        answers.append(milliseconds)
        started.append(float(match.group(1)))

print(f'first start: first answer after {first[0]:.0f} ms, Started {first[1]:.3f} s')
print(f'{runs} starts: first answer median {statistics.median(answers):.0f} ms '
      f'(min {min(answers):.0f}, max {max(answers):.0f}), Started median {statistics.median(started):.3f} s')
