# TraceLoom

A Java log search engine for tracing requests across services.

**Find a timeout, follow the request across five services, and check the index against a full scan.** The local console shows the matching events on a per-service timeline and lets you drill into any time window.

TraceLoom 是一个单机 Java 日志检索引擎，支持多词检索、跨服务事件追踪和可复现的索引性能对照测试。

English | [中文](README_ZH.md) · [Quick start](#quick-start) · [Benchmark](#benchmark) · [Sample logs](examples/demo.tsv) · [Mobile view](docs/screens/mobile.png)

![TraceLoom displaying nine events from one request in the 500,000-event dataset](docs/screens/trace.png)

## Quick start

Install JDK 17 or newer. From the project root, run **one** of the following build commands. Both compile the source, run four test suites and create `dist/TraceLoom.jar` using standard JDK tools.

| Platform | Build and test |
| --- | --- |
| Windows PowerShell | `./build.ps1` |
| Linux or macOS | `sh build.sh` |

On Windows, double-click **start.cmd** after building. On any platform, run the JAR directly with Java 17 or newer.

```sh
java -Xmx2g -jar dist/TraceLoom.jar --count 500000 --seed 20260608 --open
```

The console is in Chinese. If the browser does not open, use the address printed in the terminal. Press Ctrl+C to stop. The JAR contains the web interface and needs no database, online API or frontend toolchain.

Omit `--open` to start only the server. The default dataset has 100,000 events. The generator accepts 1 to 500,000. The server listens on 127.0.0.1 and picks a free port unless you set one with `--port 8180`. Generated traffic starts on June 8, 2026 at 00:00 UTC. Relative time filters use the latest event in the snapshot.

## Try the search engine

1. With the 500,000-event setup above, enable **对照全量扫描** and click `timeout`. The query matches 4,261 events. Click a nonempty histogram bar to narrow the time range. Reset and try `connection timeout` to intersect two terms.
2. Click a result to see its details and follow its trace. Alternatively, search for `trace:47553a7d8ebd488d` to see nine events across five services. The timeline places each event relative to the first returned timestamp. This offset measures time between logged events, not the duration of a service call.
3. Load the smaller bilingual fixture with the first command below. Search for `支付 超时`, choose `payments` and `ERROR`, and expect two results. To narrow one request to its retry, clear the filters and enter `trace:a420cafe01 支付 超时 retry`. Only event 19 remains on the timeline. The second command exports a separate generated dataset to a new file. It refuses to overwrite existing files.

```sh
java -jar dist/TraceLoom.jar --file examples/demo.tsv --open
java -jar dist/TraceLoom.jar --count 1000 --export my-events.tsv
```

![The search console with time buckets grouped by severity](docs/screens/console.png)

## Data and query semantics

Supply a headerless UTF-8 TSV with six tab-separated fields in this order: `id`, `timestamp`, `service`, `level`, `traceId`, `message`. On import, records are sorted by timestamp and then ID. IDs must be unique integers from 0 to 9,007,199,254,740,991. Timestamps are Unix milliseconds between the start of 1970 and the end of 2099.

- Service names start with a Unicode letter or decimal digit. They can also contain dots, underscores and hyphens, up to 64 characters. Valid levels are INFO, WARN, ERROR and DEBUG.
- Trace IDs begin with an ASCII letter or digit and can include dots, underscores, colons and hyphens, up to 128 characters. Messages cannot be blank or contain control characters.
- Imports are limited to 256 MiB, one million rows and 16,384 Unicode code points per row. High cardinality or long messages may require more than 2 GiB of heap even below these limits.
- Normal searches match terms in the message and trace ID. The tokenizer lowercases Unicode letters, keeps digits and separates individual Han characters. All terms must match, in any order. Use `trace:<ID>` at the start of a query for an exact, case-sensitive ID match. Add space-separated terms after the ID to keep only events that match every term. Service, level and time filters still apply.
- Queries read an immutable startup snapshot. Restart the process to load a different file. The service has no sign-in and is intended for trusted local use. Keep it on loopback and redact sensitive logs before using them.

## HTTP API

Start the server with `--port 8180` for these examples. The browser uses the same API.

```sh
curl "http://127.0.0.1:8180/health"
curl "http://127.0.0.1:8180/api/stats"
curl "http://127.0.0.1:8180/api/search?q=connection%20timeout&service=payments&level=ERROR&limit=20&compare=true"
curl "http://127.0.0.1:8180/api/search?q=trace%3A47553a7d8ebd488d&histogram=false"
```

| Parameter | Behavior |
| --- | --- |
| q | Up to 512 characters. Empty selects all events. A leading `trace:<ID>` can be followed by keywords |
| service, level | Optional case-sensitive exact filters |
| from, to | Milliseconds, inclusive start and exclusive end. Defaults cover the entire snapshot |
| limit | 1–200 rows, default 50, newest timestamp and largest ID first |
| compare | Defaults to false. Enable to also run a pre-tokenized scan and compare counts and ordered results |
| topServices | Optional, 1–20. Rank services by matching event count across all hits, then by name. Each row includes the matching ERROR count |
| histogram | Defaults to true. Group all matches by level into up to 48 time buckets, one per millisecond for shorter windows |

The response gives the exact `total` and the number of candidate rows `examined`, excluding boundary comparisons, skip searches and the separate histogram pass. `elapsedMicros` measures the indexed lookup. `histogramMicros` measures aggregation. `hits` contains the selected rows. Invalid arguments return HTTP 400. The API has no file upload or arbitrary file read endpoint.

## Design and tests

- [LogIndex](src/main/java/loom/LogIndex.java) deduplicates terms within each row and packs postings into a contiguous integer array with prefix offsets. It separates service, severity and text keys. After binary time-range pruning, the shortest posting list drives the intersection. Exponential and binary searches skip impossible ranges.
- For unfiltered and single-list queries, interval lengths give exact totals. Multi-list queries require the complete intersection. Histogram generation visits all matching events and can be disabled when unneeded.
- [SearchApi](src/main/java/loom/SearchApi.java) times search, scan and aggregation separately. [LocalServer](src/main/java/loom/LocalServer.java) uses a bounded queue and up to eight workers. Each request owns its cursors, hit list and time buckets.
- The full-scan baseline retains a pre-tokenized forward representation at an additional memory cost. This version uses one read-only, in-memory snapshot. It has no incremental writes, persistent index, cluster replication or relevance scoring.

The Java tests cover fixed examples, 4,000 randomized comparisons, 3,000 comparisons across six concurrent readers, time boundaries, short histogram windows, TSV validation and HTTP routes. For optional end-to-end checks, make Playwright available to Node.js, install Chrome and run `node tools/browser.cjs`. The first argument can specify the Java executable. The script starts and stops its own JVM for both the generated dataset and the UTF-8 fixture.

## Benchmark

[Three-run report and raw measurements](reports/RESULTS.md) · [In-process benchmark](src/main/java/loom/Benchmark.java) · [HTTP client](tools/http_bench.py) · [Index tests](src/test/java/loom/IndexTest.java)

The following results come from a Windows 11 workstation with an Intel Core i7-12700H, JDK 20.0.2 and a 2 GiB maximum heap. Each run used 500,000 synthetic events with seed 20260608. The two workloads differ. These local measurements do not estimate production capacity.

| Metric | Median across three runs |
| --- | ---: |
| Pre-tokenized full scan, single-thread p95 | 23.93 ms |
| Indexed query, single-thread p95 | 2.29 ms |
| In-process index, 4 readers | 14,793 queries/s |
| Loopback HTTP, 4 clients | 724 requests/s, p95 17.07 ms |

On Windows, run `./benchmark.ps1` after building. It requires Python 3.9 or newer and creates a new report directory. Optional arguments are `-JavaExe`, `-PythonExe` and `-Output`.

For a manual run, repeat each of the first two commands with output suffixes 1, 2 and 3. Each in-process report uses 16 queries. Each HTTP report uses six request templates. The summary tool checks parameters and correctness before generating the report.

```sh
java -Xmx2g -cp dist/TraceLoom.jar loom.Benchmark 500000 20260608 .work/local/benchmark-500k-1.json
python -B tools/http_bench.py --count 500000 --seed 20260608 --report .work/local/http-500k-1.json
# After all six runs
python -X utf8 -B tools/summarize.py .work/local
```

## Find the busiest matching services

With all services selected, the console shows the top five services for a normal search. Click a service to narrow the same search. With `examples/demo.tsv`, the unfiltered view shows six gateway events including one error. Try `/api/search?topServices=5&limit=1` to return one event while ranking all matches. Service counts and the histogram share one traversal, so `aggregationMicros` and `histogramMicros` refer to the same combined work when both are enabled. Use `histogram=false` for just the ranking.
