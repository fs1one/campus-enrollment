# 压测基线（2026-12-02）

> 依据 `项目深度升级路线.md` 的 P0-1 / P0-2 落地第一步：**先把"能跑"变成"能测"**。
> 本轮只做测量，不改业务逻辑。

## 环境（可复现）

| 组件 | 状态 | 说明 |
|---|---|---|
| MySQL 8.4 | Docker `campus-enrollment-mysql-1`，`127.0.0.1:3307` | 复用项目原有容器与数据卷 |
| Redis 7 | Docker `book-redis`，`127.0.0.1:6379` | capacity profile 用 |
| 应用 | `campus-enrollment-0.1.0-SNAPSHOT.jar`，profile `capacity,demo`，端口 8080 | JDK 26 运行，字节码 Java 17 |
| 压测机 | 同机 Node 24（未用 k6：本机无法访问 GitHub 下载二进制） | 自研 `bench/bench.js`，指标口径对齐 k6 |

启动命令：

```powershell
docker start campus-enrollment-mysql-1
java -jar target/campus-enrollment-0.1.0-SNAPSHOT.jar --spring.profiles.active=capacity,demo --server.port=8080
```

## 造数

`bench/seed.sql`：新增 1000 个学生（id 10001–11000）与同名账号 `bench0001…bench1000`（密码 `demo123`，BCrypt 哈希由 `spring-security-crypto` 现场生成），新建 `section 999`（容量 200，课程 CS999）。

每轮压测前用 `bench/reset.sql` 清空 999 班的 `enrollments` / `selection_requests`，并重置 `selection_sequences`。

## 压测口径

- 每个虚拟用户独立登录，拿到自己的 session + CSRF token（登录后 session 轮换，必须重新取 token）。
- 洪峰提交：`PUT /api/students/{id}/enrollments/999`，带唯一 `Idempotency-Key`。
- 指标：受理状态码、QPS、P50/P95/P99、端到端排空时间（`selection_sequences.pending_count → 0`）、最终 `SUCCEEDED/REJECTED` 与是否超卖。

## 结果

### 受理层（1000 个请求一批）

| 并发 | QPS | P50 | P95 | P99 | 202 受理 | 最终成功/拒绝 |
|---|---|---|---|---|---|---|
| 20 | 293 | 65 ms | 81 ms | 84 ms | 100 | 100 / 0 |
| 100 | 1420 | 68 ms | 88 ms | 99 ms | 1000 | 200 / 800 |
| 500 | 1656 | 302 ms | 466 ms | 483 ms | 1000 | 200 / 800 |
| 1000 | 859 | 909 ms | 1082 ms | 1085 ms | 1000 | 200 / 800 |

### 端到端

- 500 并发、1000 请求：**队列排空 7.18 s**，200 成功、800 拒绝，`enrollments` 恰好 200 行、200 个不同学生。
- 四组并发下 **超卖 0、重复录取 0**：容量 200 的班始终只进来 200 人。

## 结论

1. **拐点在 500 并发**：QPS 从 1656（500）掉到 859（1000），P99 从 483 ms 抬到 1085 ms。
2. 异步受理 + FIFO 队列把"抢名额"从同步锁竞争变成了排队，所以**在受理层看不到超卖**；真正的写竞争发生在队列 worker 内。
3. 当前压测打的是受理吞吐，不等于写路径吞吐——下一步必须分别测"受理"与"落库"两段，否则三方案对比会失真。
4. 1000 并发时 P99 已接近 1.1 s，距离"可用"还有余量，但**拐点已经出现**，需要定位是 Tomcat 线程、Hikari 连接还是 worker 批处理。

## 复现

```powershell
cd bench
$env:CONCURRENCY='500'; $env:STUDENTS='1000'; $env:TAG='c500'; node bench.js
```

## 下一步（按路线图）

- [x] **P0-1 三方案对比（A/B 已完成，C 待评估）**：结果见 [`STRATEGY-COMPARISON.md`](STRATEGY-COMPARISON.md)。同环境实测：串行下悲观锁 74.55 s 略优于 CAS 79.70 s；放开 `section-parallelism=4` 后 CAS 降到 **42.12 s**（最快，零失败），而悲观锁并行会因 NOWAIT 重试耗尽产生 118/1000 张 `FAILED` 票。
- [x] **同班并行实验**：新增 `enrollment.queue.section-parallelism`（默认 1）与乱序完成支持；结论是"要 FIFO 就串行悲观锁，要热点吞吐就 CAS + 并行"，两种组合都零超卖。
- [x] **P0-2 稳态压测**：结果见 [`STEADY-STATE.md`](STEADY-STATE.md)。10 班 × 200 容量、2000 请求下拐点在 500–1000 并发（QPS 1115→1007，P99 723→1226 ms）；10000 请求规模下 500 并发跑出 **1353 QPS / P99 660 ms / 排空 28.05 s**。**过程中挖出并修复了 head 推进竞态**：并发提交时 head 会被跳到 `next_ticket`，越过在途票，导致约 1% 的票永久卡在 PENDING（修复前排空永远超时）。
- [x] **P0-3 JVM 调优**：结果见 [`JVM-TUNING.md`](JVM-TUNING.md)。0 次 Full GC，STW 最大 64 ms；但堆 512m→2g 使排空从 74.55 s 降到 32.04 s（2.3×）——**堆是首要瓶颈，比策略选择影响更大**。叠加 CAS+窗口分段后总提升 **4.7×**（74.55 s → 15.95 s）。
- [ ] **P1-1 预占-确认-释放**：现有 `selection_requests` 已有 PENDING/SUCCEEDED/REJECTED，补 EXPIRED 与延迟队列。
- [ ] **P1-2 可观测性**：`/actuator/metrics` 可用但未暴露 prometheus（缺 registry 依赖）；先补 exposure 配置。
