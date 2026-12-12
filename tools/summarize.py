"""Render a Chinese report from three *matching*, validated benchmark runs."""
import argparse
import json
from pathlib import Path
from statistics import median


def require(condition, message):
    if not condition:
        raise ValueError(message)


def render(root):
    def load(prefix):
        return [json.loads((root / f"{prefix}-500k-{n}.json").read_text(encoding="utf-8"))
                for n in (1, 2, 3)]

    engines, http = load("benchmark"), load("http")
    first = engines[0]
    p, env = first["parameters"], first["environment"]
    hp = http[0]["parameters"]
    for report in engines:
        for key in ("environment", "queries", "parameters", "indexBytes"):
            require(report[key] == first[key], "Incompatible engine reports: " + key)
        require(report["accuracy"]["mismatches"] == 0, "Engine comparison failed")
        for key in ("index", "scan"):
            require(report["latency"][key]["samples"] == p["measurementRounds"] * p["queryCount"]
                    == report["accuracy"]["measuredPairsChecked"], "Incomplete engine run")
    for item in http:
        require(item["ok"] and item["parameters"] == hp and item["reference"] == http[0]["reference"],
                "HTTP reports differ or failed")
        require(item["summary"]["verified"] == hp["measurementRounds"] * hp["clients"] * hp["queryCount"],
                "Incomplete HTTP run")
    require((p["count"], p["seed"]) == (hp["count"], hp["seed"]), "Snapshot parameters differ")

    def med(fn):
        return median(fn(r) for r in engines)

    def p95(r, engine):
        return r["latency"][engine]["p95Us"] / 1000

    def qps(r, engine):
        return r["throughput"][engine]["qps"]

    scan, index = [med(lambda r: p95(r, k)) for k in ("scan", "index")]
    iq, sq = [med(lambda r: qps(r, k)) for k in ("index", "scan")]
    lines = [
        "# TraceLoom 实测报告", "",
        f"同一组 {p['count']:,} 条合成日志上，索引查询的单线程 P95 为 **{index:.3f} ms**，"
        f"预分词全表扫描为 **{scan:.3f} ms**。按各自三轮中位数计算，P95 降低 **{(1-index/scan)*100:.1f}%**。",
        "",
        f"使用 {env['os']} {env['arch']}、{env['vm']} {env['javaVersion']}，进程可见 "
        f"{env['processors']} 个逻辑处理器，JVM 最大堆 {env['maxHeapBytes']/2**30:g} GiB。数据种子为 {p['seed']}。"
        "每轮重新启动 JVM。所有中位数都是逐轮统计后的中位数，不把三个样本集合并后取分位数。",
        "",
        "## 进程内检索", "",
        f"每轮 {p['queryCount']} 个固定请求，预热 {p['warmupRounds']} 轮，乱序测量 {p['measurementRounds']} 轮，"
        "索引和扫描交替先执行。延迟从查询调用到取回总数和最新结果，校验在计时后执行。"
        "两条路径都在同一内存快照上运行。扫描路径使用预先分好的词项 ID，逐行判断，不重复解析日志。",
        "",
        "| 原始报告 | 建索引 ms | 索引 P50 ms | 索引 P95 ms | 索引 P99 ms | 扫描 P95 ms | 索引 QPS | 扫描 QPS | 不一致 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for i, r in enumerate(engines, 1):
        ix = r["latency"]["index"]
        lines.append(f"| [第 {i} 轮](benchmark-500k-{i}.json) | {r['buildMs']:.1f} | "
                     f"{ix['p50Us']/1000:.4f} | {p95(r,'index'):.4f} | {ix['p99Us']/1000:.4f} | "
                     f"{p95(r,'scan'):.4f} | {qps(r,'index'):,.1f} | {qps(r,'scan'):,.1f} | "
                     f"{r['accuracy']['mismatches']} |")
    lines += [
        "",
        f"三轮共 {sum(x['accuracy']['measuredPairsChecked'] for x in engines):,} 对计时查询，"
        "逐次比较总数及有序返回 ID。延迟测试与吞吐测试分开进行。并发测试使用 "
        f"{p['threads']} 个读线程，按索引、扫描、扫描、索引的顺序各运行约 {p['windowMs']/1000:g} 秒，"
        f"按实际时间计入校验成本。吞吐中位数为 {iq:,.0f} 与 {sq:,.0f} QPS，约 {iq/sq:.1f} 倍。",
        "",
        f"索引构建耗时中位数 {med(lambda r:r['buildMs'])/1000:.3f} 秒。时间列、偏移数组和倒排行号数组共 "
        f"{first['indexBytes']:,} 字节（{first['indexBytes']/2**20:.2f} MiB）。"
        "这项统计不含词典、对象头、事件字符串、扫描辅助结构等，不能当作总内存。",
        "", "### 按查询类型拆分", "",
        "| 类型 | 索引 P95 ms | 扫描 P95 ms | 索引平均检查行数 |",
        "| --- | ---: | ---: | ---: |",
    ]
    labels = dict(rare="低频词", frequent="高频词", noMatch="无匹配", all="全范围",
                  window="时间窗", structured="结构化过滤", **{"and":"多词交集"}, trace="精确 Trace")
    for kind, title in labels.items():
        def metric(engine, key):
            return med(lambda r: r["byType"][kind][engine][key])
        lines.append(f"| {title} | {metric('index','p95Us')/1000:.4f} | "
                     f"{metric('scan','p95Us')/1000:.4f} | {metric('index','avgExamined'):,.1f} |")
    lines += [
        "",
        "单词或全范围查询可以直接计算区间长度，只读取返回行。多条件查询需要求交。"
        "检查行数只统计驱动候选，不含定位边界和跳跃查找的比较。各类型等权的固定负载并不代表真实用户流量。",
        "", "## 本机 HTTP 端到端", "",
        f"独立 Python {hp['python']} 客户端使用 {hp['clients']} 条并发长连接，混合 {hp['queryCount']} 种请求，"
        f"每次最多返回 {hp['limit']} 行。先开启扫描对照建立参照，再关闭扫描，逐轮预热 "
        f"{hp['warmupRounds']*hp['queryCount']*hp['clients']} 次。计时包含查询、全量命中分桶、"
        "序列化、回环传输和 JSON 解析，不含浏览器绘制。吞吐计入客户端一致性校验。",
        "",
        "| 原始报告 | 请求数 | P50 ms | P95 ms | P99 ms | QPS | 失败 | 差异 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for i, r in enumerate(http, 1):
        s = r["summary"]
        lines.append(f"| [第 {i} 轮](http-500k-{i}.json) | {s['attempts']:,} | {s['p50Ms']:.3f} | "
                     f"{s['p95Ms']:.3f} | {s['p99Ms']:.3f} | {s['qps']:.1f} | {s['failures']} | {s['mismatches']} |")
    lines += [
        "",
        f"共验证 {sum(x['summary']['verified'] for x in http):,} 个完整响应。P95 中位数 "
        f"**{median(r['summary']['p95Ms'] for r in http):.2f} ms**，吞吐中位数 "
        f"**{median(r['summary']['qps'] for r in http):.0f} QPS**。与进程内基准的查询组合不同，"
        "两者的延迟不能相减用来估算网络开销。测试在共享工作站运行，受系统负载、JIT 和 GC 影响，"
        "不代表生产环境容量或服务承诺。",
        "", "[复现命令](../README.md#benchmark)", ""
    ]
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", nargs="?", type=Path, default=Path("reports"))
    directory = parser.parse_args().directory
    result = render(directory)
    (directory / "RESULTS.md").write_text(result, encoding="utf-8")
    print(result)
