# 稳态压测与队列缺陷（P0-2）

> 目标：把"单批 1000 请求"的粒度放大到真实规模，画 QPS / P99 / 排空三条曲线，找拐点。
> 结果：**顺手挖出一个只在规模化并发下出现的队列缺陷**，修完后排空从"永远不结束"变成 28 秒。

## 1. 场景

| 项 | 值 |
|---|---|
| 学生池 | 20000 个账号（`bench1001…bench10000`，密码 `demo123`） |
| 教学班 | 10 个（991–1000），曲线场景容量 200，规模场景容量 1000 |
| 应用 | `-Xms2g -Xmx2g`，`strategy=cas`，`section-parallelism=4`，`worker-threads=16`，`batch-budget-ms=200` |
| 压测 | 每档 2000 请求（规模档 10000） |

## 2. 曲线（2000 请求 / 10 班 × 200 容量）

| 并发 | 受理 QPS | P99 | 端到端排空 | 落库 |
|---|---|---|---|---|
| 100 | 357 | 519 ms | 1.84 s | 2000 / 2000 |
| 500 | 1115 | 723 ms | 6.07 s | 2000 / 2000 |
| 1000 | 1007 | 1226 ms | 5.60 s | 2000 / 2000 |

- **拐点在 500–1000 之间**：QPS 从 1115 回落到 1007（−10%），P99 从 723 ms 抬到 1226 ms（+70%）。
- 三档全部零残留、`selected_count == COUNT(enrollments)`。

## 3. 规模档（10000 请求 / 10 班 × 1000 容量 / 500 并发）

| 指标 | 值 |
|---|---|
| 受理 QPS | 1353 |
| P99 | 660 ms |
| 端到端排空 | **28.05 s** |
| 落库 | 9999 / 9999 成功，`selected_count` 合计 9999 |

10 个班 × 4 窗口并行，稳定吞吐约 **357 票/秒**。

## 4. 挖到的缺陷：head 推进竞态

### 症状
在 10000 请求规模下，队列**永远排不干净**：每轮都剩 7–46 张票 PENDING，排空计时 120 s / 240 s / 382 s 全部超时，`enrollments` 停在 99% 左右。

### 证据
```sql
-- head 已经跳到 next_ticket，但仍有 PENDING 票
section_id  next_ticket  head_ticket  pending_count
991         201          201          2
994         201          201          2
-- 而票 13、15、67 …仍是 PENDING，attempts=0，available_at 早已过期
```

### 根因
并行模式的 head 推进 SQL 原来是：

```sql
SET head_ticket = COALESCE(
      (SELECT MIN(ticket_no) FROM selection_requests
        WHERE section_id = ? AND state='PENDING' AND ticket_no > head_ticket),
      next_ticket)
```

`ticket_no > head_ticket` 把范围限制在"队头之后"，而 `COALESCE` 在**当前快照看不到任何 PENDING 票**时直接把 head 设成 `next_ticket`。并发提交下，批量的插入事务与完成事务交错，就会出现"这一瞬间看不到 PENDING → head 直接飞到底"——被越过的票从此既不是队头、也不在窗口里，**永远没人认领**。

这解释了为什么单批 1000 请求时从没出现过：规模小、批次数少，窗口来不及跨批。

### 修复
```sql
SET head_ticket = COALESCE(
      (SELECT MIN(ticket_no) FROM selection_requests
        WHERE section_id = ? AND state='PENDING'),   -- 不再限制 > head_ticket
      next_ticket),
    pending_count = pending_count - 1
```

head 始终指向**真正最小的 PENDING 票**；没有 PENDING 时才落到 `next_ticket`。head 允许回退，安全性由 `claim` 的 `state='PENDING'` 条件保证（已完成的票不会被重复处理）。

历史脏数据用同一逻辑一次性修回（991 的 head 从 201 拉回 15，992 拉回 67…）。

修复前后对比：

| 场景 | 修复前 | 修复后 |
|---|---|---|
| 2000 请求 · 100 并发 | 120 s 超时，1973/2000 | **1.84 s，2000/2000** |
| 2000 请求 · 500 并发 | 120 s 超时，1993/2000 | **6.07 s，2000/2000** |
| 10000 请求 · 500 并发 | 382 s 超时，9953/10000 | **28.05 s，9999/9999** |

## 5. 同时修掉的饥饿问题

`dispatch()` 在提交任务到线程池被拒绝时原来是 `break`，直接退出整个 section 循环——固定排序靠后的 section 会被永久饿死。改成 `continue`（跳过本 section，继续尝试其余），并把 `worker-threads` 从 6 提到 16、`batch-budget-ms` 从 50 提到 200。

## 6. 结论

1. **规模化压测的价值就在这里**：小规模（1000 请求）跑了十几轮都没暴露 head 竞态，一放大到 10000 就现形。
2. 修复前那不是"慢"，是**功能性卡死**——约 1% 的票永远不完成，用户看到的是"一直在排队"。
3. 修复后 10 个班可以稳定跑出 357 票/秒、P99 660 ms，拐点在 500–1000 并发之间。
4. 现有默认配置（`pessimistic` + 串行）不受影响——串行路径用的是 `advanceHead(ticket)`，要求 head 恰好等于刚完成的票，没有这个竞态。

## 7. 复现

```powershell
# 造池子（20000 学生）
mysql ... enrollment -e "source bench/seed-bulk.sql"
# 曲线：10 班 × 200 容量
mysql ... enrollment -e "source bench/reset-2k.sql"
cd bench; $env:STUDENTS='2000'; $env:CONCURRENCY='500'; $env:SECTIONS='991,...,1000'; node bench.js
```
