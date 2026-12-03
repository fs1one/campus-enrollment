# Campus Enrollment

选课系统（Spring Boot 3.5 · Java 17 · MySQL 8 · Redis）。本仓库的重点不是"功能完整"，而是**每个技术决策都有实测数据**。

## 快速开始

```powershell
# 1. 数据库（Docker）
docker start campus-enrollment-mysql-1      # 127.0.0.1:3307 / enrollment / enrollment-local
docker start book-redis                     # 127.0.0.1:6379

# 2. 构建与启动
mvn -DskipTests package
java -Xms2g -Xmx2g -jar target/campus-enrollment-0.1.0-SNAPSHOT.jar `
     --spring.profiles.active=capacity,demo --server.port=8080

# 3. 指标
curl -s localhost:8080/actuator/prometheus | Select-String 'enroll_|admission_'
```

压测：

```powershell
cd bench
$env:STUDENTS='2000'; $env:CONCURRENCY='500'; $env:SECTIONS='991,992,993,994,995,996,997,998,999,1000'
node bench.js
```

## 文档索引

**性能与容量**
| 文档 | 内容 |
|---|---|
| [BENCHMARK.md](BENCHMARK.md) | 压测基线：环境、造数、四档并发、端到端 |
| [STRATEGY-COMPARISON.md](STRATEGY-COMPARISON.md) | 三方案对比（悲观锁 / CAS / Redis 预扣）、同班并行、FIFO 补偿 |
| [JVM-TUNING.md](JVM-TUNING.md) | GC 日志分析、堆 512m→2g 对比、4.7× 叠加效果 |
| [STEADY-STATE.md](STEADY-STATE.md) | 稳态曲线、拐点定位、**head 推进竞态缺陷与修复** |
| [SCALE-500.md](SCALE-500.md) | 500 班规模验证、**受理层批量合并失效与分片修复** |
| [MULTI-INSTANCE.md](MULTI-INSTANCE.md) | 双实例同库压测、队列安全验证、**限流误杀 80%** |

**正确性与治理**
| 文档 | 内容 |
|---|---|
| [FAULT-INJECTION.md](FAULT-INJECTION.md) | kill -9 恢复、MySQL 停机、行锁延迟 + 幂等 |
| [RESERVATION.md](RESERVATION.md) | 预占-确认-释放（两阶段）实现、验证、吞吐代价 |
| [RULE-ENGINE.md](RULE-ENGINE.md) | 规则引擎骨架、先修课规则、**不短路求值** |
| [EXPLAINABILITY.md](EXPLAINABILITY.md) | 拒绝原因结构化（满额/冲突/已选） |
| [RATE-LIMIT.md](RATE-LIMIT.md) | 三种限流算法（固定窗口/滑动窗口/令牌桶）、跨实例 Redis 计数 |
| [CACHE.md](CACHE.md) | 缓存雪崩防护（TTL 抖动） |

**可观测与交付**
| 文档 | 内容 |
|---|---|
| [OBSERVABILITY.md](OBSERVABILITY.md) | Prometheus 指标、业务埋点、实测输出 |
| [DEMO.md](DEMO.md) | 5 分钟演示脚本 |
| [RESUME.md](RESUME.md) | 简历文案（每个数字可回溯到文档） |

## 核心结论（全部实测）

| 问题 | 答案 | 数据 |
|---|---|---|
| 串行 FIFO 下用悲观锁还是 CAS？ | 悲观锁略优 | 74.55 s vs 79.70 s（单班 1000 票） |
| 放开同班并行谁更快？ | 只有 CAS 能用 | CAS+并行 42.12 s；悲观锁并行 118/1000 票被判失败 |
| 能不能同时要吞吐和顺序？ | 能，窗口分段 | 41.51 s，比串行快 44%，段间有序 |
| 最优配置能到多快？ | 4.7× | 74.55 s → **15.95 s** |
| 拐点在哪？ | 500–1000 并发 | QPS 1115→1007，P99 723→1226 ms |
| 10 班 10000 请求能撑住吗？ | 能 | 1353 QPS / P99 660 ms / 排空 28.05 s |
| 500 班呢？ | 单机 9.4% 失败 | 受理成功 1037 → 2717（分片修复后） |
| 多实例能部署吗？ | 能，零重复零超卖 | 3000/3000 受理，排空 2.25 s |
| 崩溃会丢票吗？ | 不会 | kill -9 后 2000 票完整恢复，13.9 s |

## 四个真实缺陷（规模化压测与代码审查挖出来的）

1. **队列 head 推进竞态**：并发提交时 head 被跳到 `next_ticket`，越过在途票，约 1% 的票永久卡在 PENDING。修复后排空 382 s → 28.05 s。（[STEADY-STATE.md](STEADY-STATE.md)）
2. **调度饥饿**：线程池拒绝时 `break` 整个 section 循环，排序靠后的 section 永久饿死。改为 `continue` + 提升 worker 数。
3. **受理层批量合并失效**：500 个班时一批 128 条分成 120 组，合并等于没有。改 per-writer 分片后受理成功 2.6 倍。（[SCALE-500.md](SCALE-500.md)）
4. **限流误杀**：进程内计数 + 学生共享 NAT 出口 IP，双实例下 80% 请求被 429。改 Redis 跨实例计数 + IP 维度移网关。（[MULTI-INSTANCE.md](MULTI-INSTANCE.md)）

## 配置档

| 目标 | 配置 |
|---|---|
| 严格 FIFO、零风险、默认 | `enrollment.strategy=pessimistic`、`section-parallelism=1` |
| 热点吞吐 + 段间有序 | `enrollment.strategy=cas`、`section-parallelism=4` |
| 多实例部署 | `enrollment.rate-limit.algorithm=token-bucket` + Redis 计数 |
| 预占-确认-释放（低并发） | `enrollment.admission.two-phase=true` |
| 规则引擎 | 默认启用，`PrerequisiteRule` 需 `course_prerequisites` 配数据 |

## 已知限制

- 两阶段模式受理阶段抢 `sections` 行锁，500 并发下 32–37% 请求 503，适合低并发预占。
- 并行模式放弃严格 FIFO（段间有序、段内乱序）。
- `/actuator/prometheus` 匿名可读，对外部署需加保护。
- 限流计数走 Redis，但 Redis 挂时 capacity profile 的 session 也会挂，降级路径无法单独生效。
- 规则热更新只覆盖参数，规则**代码**仍随版本发布。
- 业务规则覆盖约 30%：缺培养方案、重修认定、抽签、跨专业限制。
- 单库单表，未做分库分表（数据量不需要）。
- 选课模式是"抢课"而非真实高校的"志愿+抽签"。

## 测试

```powershell
mvn -o test     # 84 tests，81 通过；3 个时区相关用例在容器冷启动后偶发失败（与业务无关，已用 git stash 验证）
```
