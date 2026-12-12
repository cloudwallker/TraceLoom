"""Launch a private TraceLoom process and time its loopback search API."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from dataclasses import dataclass
import http.client
import json
from pathlib import Path
import platform
import queue
import re
import subprocess
import sys
import threading
import time
from urllib.parse import urlencode


CLIENTS, WARMUP, ROUNDS, LIMIT = 4, 10, 250, 50
QUERIES = {
    "all": ("", "", ""),
    "timeout": ("timeout", "", ""),
    "cacheHit": ("cache hit", "", ""),
    "paymentErrors": ("", "payments", "ERROR"),
    "connectionTimeout": ("connection timeout", "", ""),
    "noMatch": ("missingterm", "", ""),
}


class BenchError(Exception):
    """Only fixed diagnostics, never command lines, response text or paths."""


def error_code(exc):
    return str(exc) if isinstance(exc, BenchError) else type(exc).__name__


@contextmanager
def server(args):
    command = [args.java, "-Xmx2g", "-jar", str(args.jar), "--port", "0",
               "--count", str(args.count), "--seed", str(args.seed)]
    proc = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL)
    ports = queue.Queue()

    def listen():
        # Keep draining stdout after startup so a full pipe cannot block the JVM.
        found = False
        for line in proc.stdout:
            match = re.search(rb"http://127\.0\.0\.1:([0-9]{1,5})/", line)
            if not found and match and 0 < int(match[1]) <= 65535:
                ports.put(int(match[1]))
                found = True
        if not found:
            ports.put(None)

    reader = threading.Thread(target=listen, daemon=True)
    try:
        reader.start()
        try:
            port = ports.get(timeout=120)
        except queue.Empty:
            raise BenchError("startupTimeout") from None
        if port is None or proc.poll() is not None:
            raise BenchError("startupFailed")
        yield proc, port
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        if reader.ident is not None:
            reader.join(timeout=2)
        proc.stdout.close()


@dataclass(frozen=True)
class Sample:
    name: str
    ns: int = 0
    size: int = 0
    error: str = ""
    mismatch: bool = False


def request(conn, proc, name, compare):
    if proc.poll() is not None:
        raise BenchError("serverExited")
    text, service, level = QUERIES[name]
    url = "/api/search?" + urlencode(dict(q=text, service=service, level=level,
                                        limit=LIMIT, compare="true" if compare else "false"))
    start = time.perf_counter_ns()
    conn.request("GET", url, headers={"Connection": "keep-alive", "Accept": "application/json"})
    with conn.getresponse() as response:
        raw = response.read()
        if response.status != 200:
            raise BenchError("http%d" % response.status)
    body = json.loads(raw)
    return body, time.perf_counter_ns() - start, len(raw)


def snapshot(body):
    def count(number):
        if type(number) is not int or number < 0:
            raise BenchError("invalidCount")
        return number

    total = count(body["total"])
    ids = tuple(count(hit["id"]) for hit in body["hits"])
    buckets = tuple((row["start"], *(count(row[k]) for k in ("INFO", "WARN", "ERROR", "DEBUG")))
                    for row in body["histogram"])
    return total, ids, buckets


def references(proc, port, report):
    expected = {}
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    try:
        for name in QUERIES:
            body, _, _ = request(conn, proc, name, True)
            total, ids, buckets = snapshot(body)
            scan = body["scan"]
            equal = (scan["equal"] is True and scan["total"] == total
                     and len(ids) == len(set(ids)) == min(total, LIMIT)
                     and sum(sum(row[1:]) for row in buckets) == total)
            report[name] = dict(total=total, returned=len(ids), equal=equal)
            if not equal:
                raise BenchError("referenceMismatch")
            expected[name] = total, ids, buckets
    finally:
        conn.close()
    return expected


def summarize(samples):
    times = sorted(s.ns for s in samples if not s.error)

    def percentile(p):
        if not times:
            return None
        return times[(len(times) * p + 99) // 100 - 1] / 1e6

    mismatches = sum(s.mismatch for s in samples)
    return dict(attempts=len(samples), samples=len(times), verified=len(times) - mismatches,
                mismatches=mismatches, failures=len(samples) - len(times),
                errors=dict(Counter(s.error for s in samples if s.error)),
                p50Ms=percentile(50), p95Ms=percentile(95), p99Ms=percentile(99),
                avgBytes=sum(s.size for s in samples) / len(times) if times else None)


def measure(proc, port, expected, report):
    names = list(QUERIES)
    start = []
    barrier = threading.Barrier(CLIENTS, action=lambda: start.append(time.perf_counter_ns()), timeout=120)

    def worker(offset):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)

        def cycle(rounds):
            samples = []
            for i in range(rounds * len(names)):
                name = names[(i + offset) % len(names)]
                try:
                    body, ns, size = request(conn, proc, name, False)
                    # Comparing the entire bucket series also verifies its sum.
                    samples.append(Sample(name, ns, size, mismatch=snapshot(body) != expected[name]))
                except (http.client.HTTPException, OSError, ValueError, TypeError, KeyError, BenchError) as exc:
                    conn.close()
                    samples.append(Sample(name, error=error_code(exc)))
            return samples

        try:
            warm = cycle(WARMUP)
            barrier.wait()
            measured = cycle(ROUNDS)
            return warm, measured, time.perf_counter_ns()
        except BaseException:
            barrier.abort()
            raise
        finally:
            conn.close()

    with ThreadPoolExecutor(max_workers=CLIENTS) as pool:
        runs = list(pool.map(worker, range(CLIENTS)))
    elapsed = (max(end for _, _, end in runs) - start[0]) / 1e9
    warm = [sample for group, _, _ in runs for sample in group]
    samples = [sample for _, group, _ in runs for sample in group]
    report["warmup"] = summarize(warm)
    summary = report["summary"] = summarize(samples)
    summary.update(elapsedMs=elapsed * 1000, qps=summary["verified"] / elapsed)
    report["queries"] = {}
    for name, (text, service, level) in QUERIES.items():
        stats = summarize([s for s in samples if s.name == name])
        report["queries"][name] = dict(q=text, service=service, level=level, **stats)
    report["ok"] = (report["warmup"]["verified"] == CLIENTS * WARMUP * len(names)
                    and summary["verified"] == CLIENTS * ROUNDS * len(names)
                    and proc.poll() is None)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=Path("dist/TraceLoom.jar"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--report", type=Path, default=Path("reports/http.json"))
    parser.add_argument("--count", type=int, default=500000)
    parser.add_argument("--seed", type=int, default=20260608)
    args = parser.parse_args()
    if args.jar.resolve() == args.report.resolve():
        parser.error("report must differ from jar")
    report = dict(ok=False, reference={}, parameters=dict(
        count=args.count, seed=args.seed, clients=CLIENTS, limit=LIMIT, queryCount=len(QUERIES),
        warmupRounds=WARMUP, measurementRounds=ROUNDS, python=platform.python_version(),
        heap="2g", latency="request to decoded JSON, nearest rank",
        throughput="verified responses per wall second including validation"))
    try:
        with server(args) as (proc, port):
            expected = references(proc, port, report["reference"])
            measure(proc, port, expected, report)
    except Exception as exc:
        report.update(ok=False, error=error_code(exc))
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    print(json.dumps(dict(ok=report["ok"], error=report.get("error"), summary=report.get("summary"))))
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
