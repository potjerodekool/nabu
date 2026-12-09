"""Runs programs of the kept ThreadsE2eIT executable many times in parallel and finds the runs that stall or hang.
usage: hanghunt.py <exe> <rounds> <stall seconds> <budget minutes> <program>...
A run that takes longer than <stall seconds> is a stall: the first ones of a program are sampled (all threads, macOS tool
sample) while they still run, and their output is shown. The runs get NABU_TRACE_PARK=1. One that is still running after 30 s is a hang and is killed. Some programs print
a line that starts with HANG from a watchdog of their own; those runs are counted too, also when they end well.
HANGHUNT_LOAD=<n> in the environment keeps n processes busy during the hunt, as other work on the machine would."""
import atexit, os, subprocess, sys, tempfile, time

PARALLEL, KILL_AFTER = 8, 30.0
exe, rounds, stall, budget = sys.argv[1], int(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4]) * 60
programs = sys.argv[5:]
env = dict(os.environ, NABU_CONTINUATIONS='1', NABU_TRACE_PARK='1')
SHOWN = 3


def sample(pid):
    """Starts a sample of all threads; it runs beside the hunt, so the other runs are still timed right."""
    out = tempfile.TemporaryFile()
    try:
        return subprocess.Popen(['sample', str(pid), '1', '-mayDie'], stdout=out, stderr=subprocess.STDOUT), out
    except OSError as e:
        out.write(str(e).encode())
        return None, out


def show(title, text):
    print(f'--- {title}:\n{text}', flush=True)


busy = [subprocess.Popen([sys.executable, '-c', 'while True: pass']) for _ in range(int(os.environ.get('HANGHUNT_LOAD') or 0))]
atexit.register(lambda: [p.kill() for p in busy])
print(f'{len(busy)} busy processes, {os.cpu_count()} processors', flush=True)

for prog in programs:
    runs = stalls = hangs = watchdogs = 0
    longest, shown, samples, times, slow = 0.0, 0, [], [], []
    started = time.monotonic()
    for round_no in range(1, rounds + 1):
        if time.monotonic() - started > budget / len(programs):
            break
        running = []
        for i in range(PARALLEL):
            out = tempfile.TemporaryFile()
            running.append([subprocess.Popen([exe, prog], stdout=out, stderr=subprocess.STDOUT, env=env), out,
                            time.monotonic(), False])
        runs += PARALLEL
        while running:
            time.sleep(0.01)
            for run in list(running):
                process, out, begin, stalled = run
                done = process.poll() is not None
                took = time.monotonic() - begin
                if not done and took > stall and not stalled:
                    run[3] = stalled = True
                    stalls += 1
                    if len(samples) < SHOWN:
                        samples.append((round_no, process.pid, sample(process.pid)))
                if not done and took > KILL_AFTER:
                    hangs += 1
                    process.kill()
                    process.wait()
                    done = True
                if done:
                    running.remove(run)
                    longest = max(longest, took)
                    times.append(took)
                    out.seek(0)
                    text = out.read().decode(errors='replace')
                    out.close()
                    watchdog = any(line.startswith('HANG') and not line.startswith('HANG park') for line in text.splitlines())
                    watchdogs += watchdog
                    if stalled:
                        slow.append(took)
                    if (stalled or watchdog) and shown < SHOWN:
                        shown += 1
                        show(f'output of pid {process.pid}, {took:.1f} s, exit {process.returncode}', text[:4000])
    for round_no, pid, (sampler, out) in samples:
        if sampler is not None:
            sampler.wait(timeout=120)
        out.seek(0)
        show(f'sample of pid {pid} (round {round_no})', out.read().decode(errors='replace')[:20000])
        out.close()
    show('seconds of the stalled runs', ' '.join(f'{t:.2f}' for t in sorted(slow)))
    print(f'RESULT {prog}: {runs} runs, {stalls} longer than {stall} s, {hangs} still running after {KILL_AFTER:.0f} s, '
          f'{watchdogs} with output of the watchdog, median {sorted(times)[len(times) // 2]:.2f} s, longest {longest:.1f} s',
          flush=True)
