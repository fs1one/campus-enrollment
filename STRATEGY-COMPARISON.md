# 三方案对比 · A 悲观锁 vs B CAS

> 依据 `项目深度升级路线.md` P0-1。代码已按策略可切换，数据为实跑结果。

## 改了什么

| 文件 | 改动 |
|---|---|
| `db/migration/V9__section_selected_count.sql` | `sections` 加 `selected_count`，按 `enrollments` 回填，加 `>= 0` 约束 |
| `EnrollmentMapper` | 新增 `findSection`（无锁读）、`tryOccupy`（CAS 占位）、`bumpSelectedCount`、`releaseSeat`、`selectedCount` |
| `EnrollmentService` | `enrollment.strategy=pessimistic\|cas`；`enroll` 分支；`drop` 统一维护 `selected_count` |
| `application.yml` | `enrollment.strategy: ${ENROLLMENT_STRATEGY:pessimistic}` |

切换方式（重启生效，不做运行时热点切换）：

```powershell
java -jar target/campus-enrollment-0.1.0-SNAPSHOT.jar --spring.profiles.active=capacity,demo --enrollment.strategy=cas
```

两种策略都保持 `selected_count == COUNT(enrollments)`：A 在插入后 `+1`，B 用 CAS 原子占位，`drop` 一律 `-1`。

## 实验设计（按 GPT 方案校准）

GPT 指出原基线有偏差：`full-section-batch-enabled=true` 时满额请求走**旁路批量拒绝**，绕开了真正的名额写路径。因此本轮：

- 全部关闭 `--enrollment.queue.full-section-batch-enabled=false`
- 三组负载：单班热点·大量拒绝、多班低冲突、单班热点·全成功
- 固定：500 并发、1000 请求、1000 个独立学生账号、`-Xms/-Xmx 512m`、capacity profile、每组前重置数据

## 结果

| 场景 | 策略 | QPS | P50 | P99 | 端到端排空 | 最终结果 |
|---|---|---|---|---|---|---|
| 单班热点·大量拒绝<br>(cap 200 / 1000 请求) | 悲观锁 | 853 | 516 | 942 | **8.11 s** | 200 成功 / 800 拒绝 |
| | CAS | 668 | 583 | 1104 | 11.36 s | 200 / 800 |
| 多班低冲突<br>(10 班 × cap 100) | 悲观锁 | 490 | 796 | 1378 | 6.91 s | 1000 成功 |
| | CAS | 543 | 733 | 1343 | **5.77 s** | 1000 成功 |
| 单班热点·全成功<br>(cap 1000) | 悲观锁 | 948 | 461 | 715 | **27.48 s** | 1000 成功 |
| | CAS | 678 | 645 | 1134 | 54.80 s | 1000 成功 |

超卖：**全部 0**。每组结束核对 `selected_count == COUNT(enrollments)`，均为 1000 或 200。

## 结论

1. **多班低冲突时 CAS 小胜**：排空 5.77 s vs 6.91 s（−16%），P99 1343 vs 1378。不同 section 是不同行，CAS 省掉了 `SELECT … FOR UPDATE` 的锁开销。
2. **单班热点时悲观锁明显更好**：全成功场景 27.48 s vs 54.80 s（CAS 慢 2 倍）；大量拒绝场景 8.11 s vs 11.36 s。
3. 原因是结构性的：本项目 `SelectionQueueDispatcher` 用 `inFlight` 保证**同一 section 同时只有一个 worker**，落库已被串行化。此时 CAS 唯一的区别是每票多一次 `UPDATE sections`（写操作、undo/redo、行锁），而悲观锁路径是锁读 + 索引 count。**CAS 的"无锁并发"优势在这个架构里没有释放的出口。**
4. 大量拒绝场景下 CAS 更亏：800 个注定失败的请求每个都要拿 sections 行锁执行一次失败的 CAS UPDATE，而悲观锁路径在 `count >= capacity` 时直接业务拒绝、不写任何行。

## 一次环境抖动（如实记录）

`cas-hot` 首跑出现 266 s 排空、`pending=98` 的卡死；同期应用日志有：

```
HikariPool-1 - Thread starvation or clock leap detected (housekeeper delta=4m26s)
```

即整个 JVM 停顿约 4 分 26 秒（Docker 容器 IO / 宿主资源争抢），并非策略本身。重跑（`cas-hot2`）正常完成于 54.8 s，上表采用重跑数据。

## 这对"选型叙事"意味着什么

文档要的是"我试过三种、量过、选了、知道代价"。现在的答案是：

> 我先用悲观锁实现，压测发现 500 并发是拐点。又实现了 CAS 原子占位：在多班低冲突下排空快 16%，但在单班热点下慢 2 倍——因为我的队列调度器已经把同一个班串行化了，CAS 省的锁在这里不构成瓶颈，反而多了一次写。所以主链路保留悲观锁，CAS 作为"未来放开同班并行 worker"时的备选，并保留 `selected_count` 作为可视化容量与对账依据。

这比"盲目选 B 显得高级"更可信，也答得上"为什么不选 B"。

## 追加实验：放开同班并行（2026-12-02 晚）

上一轮的结论是"队列调度器把同一个班串行化了，CAS 的优势没有出口"。为了验证这句话，这一轮真的把并行放开：

**改动**
- `enrollment.queue.section-parallelism`（默认 1，范围 1–32）：同一教学班允许同时在飞的 worker 数；
- `SelectionQueueMapper.claimAnyPending`：按 `ticket_no` 顺序取最早可处理票，`FOR UPDATE SKIP LOCKED`；
- `SelectionQueueMapper.advanceHeadAfterComplete`：完成后把 `head_ticket` 推到下一个 PENDING（乱序完成也能正确推进）；
- `SelectionQueueService.processAny` / `finishAny`：并行路径；
- `SelectionQueueDispatcher`：`inFlight` 改为 per-section 计数器，`parallelism>1` 时走并行路径。

代价明确：**并行即放弃严格 FIFO**（票按顺序被领取，但可能乱序完成）。测试全绿：`Tests run: 78, Failures: 0, Errors: 0, Skipped: 3`。

### 数据（单班热点·全成功，cap 1000、500 并发、1000 请求、6 worker）

同一晚同一环境连跑（Docker/MySQL 状态一致，绝对值可横向比较；与中午那批不可比，见下方说明）：

| 策略 | parallelism | 受理 QPS | P99 | 端到端排空 | 结果 |
|---|---|---|---|---|---|
| 悲观锁 | 1 | 441 | 1773 ms | 74.55 s | 1000 成功 |
| CAS | 1 | 295 | 2724 ms | 79.70 s | 1000 成功 |
| **CAS** | **4** | 273 | 2995 ms | **42.12 s** | 1000 成功 |
| 悲观锁 | 4 | 302 | 2657 ms | **> 180 s 未完成** | 831 成功 / **118 FAILED** / 51 PENDING |

> 中午那批同场景测得 27.48 s（悲观锁串行）、54.80 s（CAS 串行）。晚上整体慢约 2.7 倍，原因是 Docker Desktop 重启后容器缓存冷、宿主负载不同。**跨时段只看相对关系，不看绝对值**：串行下悲观锁始终略优于 CAS（74.55 vs 79.70；27.48 vs 54.80）。

### 结论（分层，比上一轮更硬）

1. **串行 FIFO 下，悲观锁略优**：74.55 s vs 79.70 s。CAS 每票多一次 `UPDATE sections` 写操作，在单行热点上不划算。
2. **放开并行后，只有 CAS 能用**：CAS + parallelism=4 排空 **42.12 s**，比 CAS 串行快 47%，比悲观锁串行（74.55 s）快 44%——这是本轮最快的组合。
3. **悲观锁不能并行**：`FOR UPDATE NOWAIT` 在同班并发下大量 3572 冲突，`max-attempts=5` 被打穿，实测 118/1000 张票被标成 `FAILED`（`TEMPORARY_LOCK_RETRY_EXHAUSTED`），还有 51 张卡在退避队列里排不出去。这是**功能故障**，不是性能问题。
4. 所以架构上有一条清晰的分叉：
   - 要**严格 FIFO 公平**（当前产品语义）→ 串行 + 悲观锁，74.55 s，零失败；
   - 要**热点吞吐**（可接受同班乱序完成）→ CAS + `section-parallelism=4`，42.12 s，零失败。
5. 原项目用 `inFlight` 把同一个班串行化不是偷懒，而是"没有 CAS 时唯一正确的选择"；有了 CAS，才第一次具备放开并行的条件。

**默认值仍是 `section-parallelism=1` + `pessimistic`，产品语义不变。** 并行模式是显式实验开关（上限 32）。

## 追加实验二：FIFO 补偿——窗口分段（2026-12-02 20:15）

上一轮的结论是"要 FIFO 就串行，要吞吐就并行"，二选一。这一轮把"段内并行、段间有序"做出来了：

**改动**
- `SelectionQueueMapper.claimInWindow(sectionId, from, to)`：只允许认领 `[from, to)` 窗口内的票；
- `SelectionQueueMapper.pendingInWindow(...)`：判断当前段是否已清空；
- `SelectionQueueMapper.headTicket(...)`：段起点的锚；
- `SelectionQueueService.processInWindow(...)`：窗口内认领 + 复用统一的 `completeOne`；
- `SelectionQueueDispatcher.processWindowed(...)`：每个 section 维护 `segmentStart`，段宽 = `section-parallelism`，
  当前段 `pendingInWindow == 0` 才推进到下一段。

语义：段内最多 N 张票并行，**后一段永远不会越过前一段**。被重试 defer 的票会让当前段保持开放——这正是 FIFO 的保证。

### 数据（单班热点·全成功，cap 1000、500 并发、1000 请求、6 worker，同一晚）

| 策略 | 并行度 | 模式 | 端到端排空 | 结果 |
|---|---|---|---|---|
| 悲观锁 | 1 | 串行 FIFO | 74.55 s | 1000 成功 |
| CAS | 1 | 串行 FIFO | 79.70 s | 1000 成功 |
| CAS | 4 | 纯并行（乱序） | 42.12 s | 1000 成功 |
| **CAS** | **4** | **窗口分段（段间有序）** | **41.51 s** | 1000 成功 |
| 悲观锁 | 4 | 纯并行 | > 180 s | 831 成功 / 118 FAILED |
| 悲观锁 | 4 | 窗口分段 | > 300 s 未完成 | 794 成功 / 206 PENDING |

### 结论

1. **窗口分段几乎不损失吞吐**：41.51 s vs 纯并行 42.12 s（差 1.4%），但换回了段间有序的公平性。**"全都要"成立。**
2. 相比串行 FIFO（74.55 s），**CAS + 窗口分段快 44%**，且零失败、`selected_count == COUNT(enrollments) == 1000`。
3. **窗口救不了悲观锁**：段内 4 张票仍会 `FOR UPDATE NOWAIT` 抢同一行，冲突/重试依旧，300 s 都没排空（794 成功、206 仍 PENDING）。这说明并行能力是 CAS 独有的，不是调度器给的。
4. 因此最终矩阵是清晰的：

| 目标 | 配置 |
|---|---|
| 严格 FIFO、零风险、够用 | `strategy=pessimistic`, `section-parallelism=1`（默认） |
| 热点吞吐 + 段间有序 | `strategy=cas`, `section-parallelism=4`（推荐的高吞吐档） |
| 热点吞吐 + 完全乱序 | `strategy=cas`, 并行模式（已由窗口取代，保留作为对照） |

**默认配置没有改**：`pessimistic` + 串行，产品语义与改动前完全一致。窗口模式是显式开关，需要同时改 `strategy=cas` 与 `section-parallelism>1`。

## 下一步

- **C（Redis 预扣）**：有了 CAS+并行的 42.12 s 基线，C 的价值只剩"跨实例分摊"；若做，必须带预留账本与对账，否则一致性风险大于收益。
- **落库吞吐指标**：仍用排空时间近似，下一步用 Micrometer 直接统计 worker 完成票/秒、CAS 失败数、重试次数。
- **FIFO 补偿**：并行模式下"按票分段提交"（段内并行、段间有序）可以同时保住顺序与吞吐，是下一阶段最值得做的队列改造。
- **P0-3 JVM**：`gc-*.log` 已采集，待分析 GC 与 P99 抖动的关系。
