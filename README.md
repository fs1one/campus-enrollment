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

| 文档 | 内容 |
|---|---|
| [BENCHMARK.md](BENCHMARK.md) | 压测基线：环境、造数、四档并发、端到端 |
| [STRATEGY-COMPARISON.md](STRATEGY-COMPARISON.md) | 三方案对比（悲观锁 / CAS / Redis 预扣）、同班并行、FIFO 补偿 |
| [JVM-TUNING.md](JVM-TUNING.md) | GC 日志分析、堆 512m→2g 对比、4.7× 叠加效果 |
| [STEADY-STATE.md](STEADY-STATE.md) | 稳态曲线、拐点定位、**head 推进竞态缺陷与修复** |
| [FAULT-INJECTION.md](FAULT-INJECTION.md) | kill -9 恢复、MySQL 停机、行锁延迟 + 幂等 |
| [RESERVATION.md](RESERVATION.md) | 预占-确认-释放（两阶段）实现、验证、吞吐代价 |
| [OBSERVABILITY.md](OBSERVABILITY.md) | Prometheus 指标、业务埋点、实测输出 |

## 核心结论（全部实测）

| 问题 | 答案 | 数据 |
|---|---|---|
| 串行 FIFO 下用悲观锁还是 CAS？ | 悲观锁略优 | 74.55 s vs 79.70 s（单班 1000 票） |
| 放开同班并行谁更快？ | 只有 CAS 能用 | CAS+并行 42.12 s；悲观锁并行 118/1000 票被判失败 |
| 能不能同时要吞吐和顺序？ | 能，窗口分段 | 41.51 s，比串行快 44%，段间有序 |
| 最优配置能到多快？ | 4.7× | 74.55 s → **15.95 s**（堆 + 策略叠加） |
| 拐点在哪？ | 500–1000 并发 | QPS 1115→1007，P99 723→1226 ms |
| 10 班 10000 请求能撑住吗？ | 能 | 1353 QPS / P99 660 ms / 排空 28.05 s |
| 崩溃会丢票吗？ | 不会 | kill -9 后 2000 票完整恢复，13.9 s，零重复 |

## 两个真实缺陷（规模化压测才暴露）

1. **队列 head 推进竞态**：并发提交时 head 被跳到 `next_ticket`，越过在途票，约 1% 的票永久卡在 PENDING。修复前后：排空 382 s 超时 → 28.05 s。（[STEADY-STATE.md](STEADY-STATE.md)）
2. **调度饥饿**：线程池拒绝时 `break` 整个 section 循环，排序靠后的 section 永久饿死。改为 `continue` + 提升 worker 线程数。

## 两种配置档

| 目标 | 配置 |
|---|---|
| 严格 FIFO、零风险、默认 | `enrollment.strategy=pessimistic`、`section-parallelism=1` |
| 热点吞吐 + 段间有序 | `enrollment.strategy=cas`、`section-parallelism=4` |
| 预占-确认-释放（低并发场景） | `enrollment.admission.two-phase=true` |

三种模式都保持 `selected_count == COUNT(enrollments)`，零超卖。

## 已知限制

- 两阶段模式受理阶段抢 `sections` 行锁，500 并发下 32–37% 请求 503（[RESERVATION.md](RESERVATION.md)），适合低并发预占，不适合当主路径。
- 并行模式放弃严格 FIFO（段间有序、段内乱序）。
- `/actuator/prometheus` 匿名可读，对外部署需加保护。
- Redis 预扣（方案 C）未实现，只做了设计与代价分析。

## 测试

```powershell
mvn -o test     # 78 tests, 0 failures, 3 skipped
```
