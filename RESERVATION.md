# 预占 → 确认 → 释放（P1-1）

> 把"抢到就算数"升级成库存模型：**PENDING = 已占座、待确认**，超时自动释放。
> 开关：`enrollment.admission.two-phase=true`（默认关闭，行为与之前完全一致）。

## 模型

```
提交 → PENDING（预占名额，selected_count +1，expires_at = now + 15min）
         ├── worker 处理（未过期）→ SUCCEEDED（写 enrollments，名额保持占用）
         └── sweeper 扫到过期      → EXPIRED（名额 -1，回到可抢）
```

两个终态由**同一个 CAS 条件**（`state='PENDING' AND expires_at <= now()`）判定，所以"确认"和"超时"同时发生时只有一个能赢，名额只会被释放一次。

## 实现

| 文件 | 改动 |
|---|---|
| `V10__selection_reservation_expiry.sql` | `selection_requests.expires_at` + 索引 `(state, expires_at)` |
| `BatchAdmissionService` | 两阶段模式下受理时 `tryOccupy` 预占，失败直接 `SECTION_FULL`；插入带 `expires_at` |
| `EnrollmentService.enrollReserved` | 确认路径**不再占名额**（已预占），只做业务校验 + 写 enrollment |
| `SelectionQueueService.expireReservation` | CAS 置 EXPIRED → `releaseSeat` → 推进 head |
| `SelectionQueueService.completeOne` | worker 处理前先检查过期，过期走释放分支 |
| `SelectionExpirySweeper` | 每 3 秒扫一批到期票，逐张 CAS |
| `SchedulingConfiguration` | 独立的 `@EnableScheduling`（见下方踩坑 1） |

## 验证

### 1. 预占
提交 5 张票（`two-phase=true`，worker 关闭）：

```
selection_requests: PENDING 5
sections.selected_count: 5      ← 名额在受理时就占住
expires_at: 2026-12-02 13:52:52.900000
```

### 2. 超时释放
等 75 秒（`reservation-minutes=1`）：

```
state: EXPIRED 5
selected_count: 0
sweeper: Released 5 expired reservations
```

### 3. 幂等（不会重复释放）
继续等 5 轮 sweeper：`selected_count` 仍是 0，`EXPIRED` 仍是 10——第二轮的 10 张来自另一批，重复扫描没有产生负数。

### 4. 确认路径不双计
提交 5 张未过期票，worker 正常确认：

```
state: SUCCEEDED 5
selected_count: 5      ← 不是 10
enrollments: 5
```

### 5. 确认 vs 超时竞态
10 张票先预占，然后手动把 `expires_at` 全部改成过去，重启应用让 **worker 和 sweeper 同时抢**：

```
state: EXPIRED 10
selected_count: 0      ← 从 10 精确释放，没有重复释放
enrollments: 0         ← 没有误写入
```

## 踩到并修掉的两个坑

**坑 1：sweeper 根本不跑**
`@EnableScheduling` 原本挂在 `SelectionQueueDispatcher` 上，而 dispatcher 带 `@ConditionalOnProperty(worker-enabled)`。灌票测试时把 worker 关掉，调度总开关跟着消失，sweeper 的 `@Scheduled` 一次都没触发——表现为"过期票永远不释放"。
修复：把 `@EnableScheduling` 提到独立的 `SchedulingConfiguration`。

**坑 2：确认时重复占名额**
第一版只改了受理端，worker 确认仍然走 `enrollByCas` 的 `tryOccupy` → `selected_count` 从 5 变 10（票只有 5 张）。
修复：新增 `enrollReserved`，两阶段模式下的确认只校验 + 写入，不碰名额；并用 `selected_count > capacity` 做漂移兜底。

## 配置

```yaml
enrollment:
  admission:
    two-phase: ${ENROLLMENT_TWO_PHASE:false}   # 开关，默认关
    reservation-minutes: 15                     # 预占有效期
    expiry-sweep-ms: 5000                       # sweeper 间隔
    expiry-batch: 100                           # 每轮最多释放多少张
```

默认关闭，所以现有 78 个测试、默认行为、压测结论全部不受影响。

## 与压测结论的关系（已实测）

两阶段在**受理阶段就写 `sections` 行**（`tryOccupy`），所以受理吞吐直接受行锁影响。同一压测（2000 请求 / 10 班 / 500 并发 / 2g / CAS 窗口 4）：

| 模式 | 受理成功 | 503 | QPS | P99 | 端到端排空 |
|---|---|---|---|---|---|
| 单阶段（名额在落库时占） | 2000 / 2000 | **0** | 1115 | 723 ms | 6.07 s |
| 两阶段（默认 wait 2s） | 1265 / 2000 | **735** | 550 | 1655 ms | **1.79 s** |
| 两阶段（wait 5s） | 1351 / 2000 | 649 | 491 | 1679 ms | 1.81 s |

三件值得记的事：

1. **两阶段的排空反而更快**（1.79 s vs 6.07 s）——因为名额在受理时就占住了，worker 只剩"写 enrollment"这一件事，落库路径极短。
2. **但受理失败率 32–37%**：`tryOccupy` 在受理事务里抢 `sections` 行，500 并发抢 10 行，超过 `innodb_lock_wait_timeout=3s` 后整批回滚，`AdmissionBuffer` 把它包装成 503。把 `max-wait-ms` 从 2 s 提到 5 s 只把失败从 735 降到 649，说明瓶颈是**行锁等待**，不是 buffer 排队。
3. 结论：**两阶段适合"名额紧张但并发不高"的场景**（例如抢课高峰前的小流量预占），不适合当高并发受理的主路径。真要高并发，得把每班的库存拆成多片计数器，或改成"异步预占 + 受理只排队"。

这个取舍没有对错，但必须有数据——这就是上面这张表的价值。

## 测试

`mvn -o test` → **Tests run: 78, Failures: 0, Errors: 0, Skipped: 3**

## 与压测结论的关系

两阶段模式在**受理阶段就写 `sections` 行**（`tryOccupy`），这意味着受理吞吐会受行锁影响——这与"串行 FIFO 下悲观锁更优"的结论方向一致，但会改变受理层的延迟曲线。本轮只验证了正确性，**未在压测下对比两阶段的吞吐代价**，这是下一步该补的数据。
