# JVM 调优实测（P0-3）

> 目标：验证"P99 抖动是不是 GC 造成的"，并给出可复现的堆配置。
> 方法：`-Xlog:gc*` 采集 + 自研解析脚本 + 同一压测下的堆大小对比。

## 1. GC 日志分析

采集 8 份日志（`bench/gc-*.log`），解析脚本 `bench/parse-gc.js`：

| 日志 | 堆 | GC 次数 | Young | **Full** | STW 合计 | 平均 | P95 | 最大 |
|---|---|---|---|---|---|---|---|---|
| gc-cas.log | 512m | 17 | 11 | 0 | 140 ms | 8.3 ms | 21.8 ms | 21.8 ms |
| gc-pessimistic.log | 512m | 17 | 11 | 0 | 142 ms | 8.4 ms | 35.6 ms | 35.6 ms |
| gc-cas-multi.log | 512m | 17 | 11 | 0 | 114 ms | 6.7 ms | 16.5 ms | 16.5 ms |
| gc-pess-multi.log | 512m | 21 | 15 | 0 | 169 ms | 8.0 ms | 17.8 ms | 21.4 ms |
| gc-cas-hot.log | 512m | 21 | 15 | 0 | 275 ms | 13.1 ms | 29.7 ms | **64.0 ms** |
| gc-cas-window-512m-b.log | 512m | 17 | 11 | 0 | 179 ms | 10.5 ms | 30.7 ms | 30.7 ms |
| gc-cas-window-2g.log | 2g | 13 | 7 | 0 | 95 ms | 7.3 ms | 24.1 ms | 24.1 ms |
| gc-pess-2g.log | 2g | 13 | 7 | 0 | 92 ms | 7.1 ms | 22.2 ms | 22.2 ms |

**结论一：没有 Full GC。** 全部 136 次停顿里 0 次 Full，老年代没有被打穿。
**结论二：STW 暂停不足以解释 P99。** 单次最大停顿 64 ms，而压测 P99 是 900–3600 ms；把 64 ms 全加上也解释不了。

## 2. 堆大小对比实验

同一压测（单班热点·cap 1000、500 并发、1000 请求、CAS+窗口4 与 悲观锁串行），只改 `-Xms/-Xmx`：

| 配置 | 512m 排空 | 2g 排空 | 提升 |
|---|---|---|---|
| 悲观锁 · 串行 | 74.55 s | **32.04 s** | 2.3× |
| CAS · 窗口分段(4) | 41.51 s | **15.95 s** | 2.6× |

受理层同样受益：CAS+窗口 的 QPS 从 237 → 829，P99 从 3252 ms → 923 ms。

**结论三：堆是首要瓶颈，比策略选择影响更大。** 512m 下两次 GC 间隔里应用只能分配 ~300 MB，对象晋升快、老年代逼近上限，G1 的并发标记与混合回收线程持续和应用线程抢 CPU——这些开销不体现在 STW 统计里，但直接吃掉吞吐。扩到 2g 后 GC 次数 17→13、STW 179→95 ms、峰值堆占用 364→1229 MB（有余量），应用线程拿回 CPU。

## 3. 两个维度叠加

| 组合 | 端到端排空 |
|---|---|
| 512m + 悲观锁串行（最早基线） | 74.55 s |
| 512m + CAS 窗口(4) | 41.51 s |
| 2g + 悲观锁串行 | 32.04 s |
| **2g + CAS 窗口(4)** | **15.95 s** |

从最初基线到最优配置：**74.55 s → 15.95 s，4.7×**，其中堆贡献约 2.3×、策略+并行贡献约 2×。

## 4. 建议配置

```text
-Xms2g -Xmx2g                       # 32 GB 宿主；容器部署按 limit 的 50% 给
-Xlog:gc*:file=gc.log:time,uptime,level,tags
-XX:+HeapDumpOnOutOfMemoryError
enrollment.strategy=cas
enrollment.queue.section-parallelism=4
```

默认 `application.yml` 未改动（`pessimistic` + 串行）；上面是"热点吞吐档"的推荐值。

## 5. 尚未验证

- **G1 参数微调**（`MaxGCPauseMillis`、`G1NewSizePercent`）：当前 0 Full GC，收益预计有限，先不做；
- **对象分配热点**：`jmap -histo:live` / async-profiler 未采集，CSV 全量导入这类真实分配热点在本压测里没有覆盖；
- **稳态曲线**：本轮仍是"单批洪峰"，30 s 持续负载的 RPS 拐点未测（P0-2 剩余部分）。
