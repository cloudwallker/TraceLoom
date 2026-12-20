# TraceLoom · 日志检索与跨服务追踪

输入 `timeout` 找到支付异常，点开一条日志，就能沿着同一个 Trace ID 查看网关、认证、订单、库存和支付服务记录的事件。控制台能在相同条件下对比索引检索和全表扫描，并检查返回结果是否一致。

TraceLoom is a single-node Java log search engine with an in-memory inverted index, a service-by-service event timeline, a pre-tokenized scan baseline and reproducible local benchmarks.

[English](README.md) | 中文 · [实测报告](reports/RESULTS.md) · [中文示例数据](examples/demo.tsv) · [移动端](docs/screens/mobile.png)

![50 万条合成日志上的精确 Trace ID 时间线](docs/screens/trace.png)

## 启动

安装 JDK 17 或更高版本，在项目根目录用 PowerShell 运行 `./build.ps1`（Linux 或 macOS 使用 `sh build.sh`）。构建成功后，Windows 用户双击 **start.cmd**，浏览器会自动打开本机控制台并载入 50 万条合成日志。关闭服务可在命令窗口按 Ctrl+C。没有自动打开时，复制窗口打印的本机地址。

也可直接运行构建生成的 JAR。只要这一个 JAR 和 Java 运行环境即可，无需数据库、包管理器、外部 API 或前端构建工具。

```sh
java -Xmx2g -jar dist/TraceLoom.jar --count 500000 --seed 20260608 --open
```

去掉 `--open` 只启动服务。省略 `--count` 默认生成 10 万条，支持 1 至 50 万。默认自动分配空闲端口，传 `--port 8180` 可固定端口。仅绑定 127.0.0.1。合成日志以 2026-06-08 00:00 UTC 为起点，时间筛选相对于当前数据的最后一条记录。

## 三个可验证的操作

1. 在 50 万条默认演示数据中打开「对照全量扫描」，点 `timeout`，命中 4,261 条。点击直方图的任意非空时间桶可以缩小区间。重置后点 `connection timeout`，这是两个词项同时出现的交集。
2. 打开一条结果并查看同一 Trace。也可直接搜索 `trace:47553a7d8ebd488d`，看到 5 个服务的 9 个日志事件。时间线按事件时间排序，点位标注相对最早返回事件的时间差，不代表调用持续时间。
3. 执行下方第一条命令载入中文样本，搜索 `支付 超时`，选择 payments 和 ERROR，应返回 2 条日志。清空筛选，输入 `trace:a420cafe01 支付 超时 retry`，时间线上只留下这次请求中编号为 19 的重试事件。第二条命令可另行生成本地 TSV，目标文件已存在时拒绝覆盖。

```sh
java -jar dist/TraceLoom.jar --file examples/demo.tsv --open
java -jar dist/TraceLoom.jar --count 1000 --export my-events.tsv
```

![控制台真实检索截图](docs/screens/console.png)

## 数据与查询

UTF-8 TSV 无表头，字段按顺序为 `id`、`timestamp`、`service`、`level`、`traceId`、`message`，使用实际的制表符分隔。允许乱序输入，加载时按时间戳和 ID 升序排序。ID 为全局唯一非负整数，最大 9,007,199,254,740,991。时间是 1970 年至 2099 年的 Unix 毫秒时间戳。

- 服务名以 Unicode 字母或十进制数字开头，最多 64 字符，可包含点、下划线和短横。级别支持 INFO、WARN、ERROR、DEBUG。
- Trace ID 以 ASCII 字母或数字开头，最多 128 字符，允许点、下划线、冒号和短横。消息不能为空，不能有控制字符。
- 导入上限为 256 MiB、100 万行、每行 16,384 个 Unicode 码点。高基数或超长文本会增加内存用量，文件上限不保证对应数据可装入 2 GiB 堆。请根据实际可用内存控制文件规模。
- 普通词项在消息和 Trace ID 里检索。按 Unicode 字母与数字分词，忽略大小写，汉字按单字切分，多词取交集，不要求顺序。把 `trace:<ID>` 放在查询开头可精确匹配大小写和分隔符。在 ID 后用空格追加关键词，只保留该调用链中命中全部词项的事件。服务、级别和时间筛选仍然生效。
- 所有查询读取启动时的不可变快照。加载其他文件需重启进程。服务没有用户认证，供可信本机使用，不宜转发到公网。导入个人日志前请先脱敏。

## HTTP 接口

以下示例假设启动时指定了 `--port 8180`。界面使用相同的接口。

```sh
curl "http://127.0.0.1:8180/health"
curl "http://127.0.0.1:8180/api/stats"
curl "http://127.0.0.1:8180/api/search?q=connection%20timeout&service=payments&level=ERROR&limit=20&compare=true"
curl "http://127.0.0.1:8180/api/search?q=trace%3A47553a7d8ebd488d&histogram=false"
```

| 参数 | 含义 |
| --- | --- |
| q | 最多 512 个字符。空值表示全部日志。开头的 `trace:<ID>` 后可追加关键词 |
| service、level | 区分大小写的精确过滤，省略时不限制 |
| from、to | 毫秒时间戳，包含起点、不含终点。默认覆盖整个快照 |
| limit | 1 至 200，默认 50，按时间和 ID 倒序返回 |
| compare | 默认 false。开启后额外执行预分词全表扫描，返回扫描用时、检查行数和一致性 |
| topServices | 可选，取 1–20。按所有命中日志的服务计数降序排列，数量相同按名称升序，另列命中中的 ERROR 条数 |
| histogram | 默认 true。生成最多 48 个时间桶，分级统计所有命中。短于 48 毫秒时每毫秒一桶 |

响应中的 `total` 为精确总数，`examined` 是检索过程检查的候选行数。它不含二分、跳跃比较及单独的直方图遍历。`elapsedMicros` 仅计索引查询，`histogramMicros` 另计聚合，`hits` 为返回事件。无效参数返回 HTTP 400。服务不提供任意文件读取或上传接口。

## 实现与工程取舍

- [LogIndex](src/main/java/loom/LogIndex.java) 对每行去重，按词项频次计算前缀偏移，再把递增行号写入连续 int 数组。服务、级别和正文分开编码。先按时间二分，裁剪每个倒排区间，再以最短表驱动求交，用指数跳跃和二分跨过不可能命中的区间。
- 全范围和单条件查询可直接以区间长度求总数。多个条件必须完整求交。图表需要访问每一条命中，API 为不需要图表的客户端提供关闭选项。
- [SearchApi](src/main/java/loom/SearchApi.java) 分开记录检索、扫描与聚合成本。[LocalServer](src/main/java/loom/LocalServer.java) 使用有界队列和最多 8 个工作线程，游标、结果和时间桶均属单次请求。
- 为了直接对照，保留预分词的正排数据供扫描使用。这会额外占用内存。当前版本是单机只读快照，未实现增量写入、索引落盘、分布式容错或全文相关性排序。

## 构建与验证

使用 JDK 17 以上。Windows PowerShell 运行 `./build.ps1`，Linux 或 macOS 使用 `sh build.sh`。脚本用 `javac --release 17` 严格编译，测试通过后生成 `dist/TraceLoom.jar`。编译和四组 Java 测试均无第三方依赖。

测试覆盖手写预期结果、4,000 次随机扫描对照、6 个读者的 3,000 次并发对照、时间边界、短窗口分桶、TSV 校验及实际 HTTP 路由。可选的浏览器联测需要 Node、Playwright 和 Chrome，运行 `node tools/browser.cjs`。可将 Java 可执行文件路径作为第一个参数。该脚本会启动和终止自己的 JVM，检查合成数据及中文样本。

## Benchmark

随附[三轮原始数据与汇总](reports/RESULTS.md)。本机使用 Intel Core i7-12700H、Windows 11、JDK 20.0.2 和 2 GiB 最大堆。每轮固定同一组 50 万条合成日志，分别报告进程内查询和本机回环接口，不能外推到生产环境。

| 指标 | 三轮中位数 |
| --- | ---: |
| 预分词扫描单线程 P95 | 23.93 ms |
| 索引单线程 P95 | 2.29 ms |
| 索引内核，4 读线程 | 14,793 QPS |
| 本机 HTTP，4 客户端 | 724 QPS，P95 17.07 ms |

Windows 下在项目根目录运行 `./benchmark.ps1`，需要 Python 3.9 以上。脚本创建新输出目录，保留已有的报告。按需传入 `-JavaExe`、`-PythonExe` 与 `-Output`。

也可依次执行以下命令，将每组的末尾序号依次设为 1、2、3。每个进程内报告包含 16 个固定请求，每个 HTTP 报告包含另外 6 个请求模板。汇总程序会验证各轮参数与正确性。

```sh
java -Xmx2g -cp dist/TraceLoom.jar loom.Benchmark 500000 20260608 .work/local/benchmark-500k-1.json
python -B tools/http_bench.py --count 500000 --seed 20260608 --report .work/local/http-500k-1.json
# 两组各完成三轮后再执行
python -X utf8 -B tools/summarize.py .work/local
```

[索引测试](src/test/java/loom/IndexTest.java) · [基准实现](src/main/java/loom/Benchmark.java) · [HTTP 验证](tools/http_bench.py)

## 定位命中最多的服务

普通检索选择全部服务时，控制台展示命中量前五的服务。点击其中一项即可在当前条件下筛选该服务。加载 `examples/demo.tsv` 后，默认可看到 gateway 的 6 条记录中有 1 条错误。调用 `/api/search?topServices=5&limit=1` 仅返回一条日志，排行仍统计所有命中。服务统计和直方图共用一次遍历，同时开启时 `aggregationMicros` 与 `histogramMicros` 表示同一段聚合耗时。只看排行可加 `histogram=false`。
