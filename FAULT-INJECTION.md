# 故障注入实测（P1-3）

> 三个实验：应用 kill -9、MySQL 不可用、行锁延迟。全部在本机 Docker + 真实数据上跑。

## 实验 A：应用 kill -9 → 队列能否恢复

**方法**：以 `enrollment.queue.worker-enabled=false` 启动，灌 2000 张票（全部 `PENDING`，队列有真实积压），`Stop-Process -Force` 杀掉 JVM，再以正常配置重启。

| 阶段 | 结果 |
|---|---|
| 灌入后 | `selection_requests` 2000 条 PENDING，`pending_count` 合计 2000 |
| kill -9 后 | 2000 条 PENDING 留在 MySQL（内存态全部丢失，队列无损） |
| 重启后 | **13.9 秒排空**（含 JVM 启动约 4 秒），2000 条全部 `SUCCEEDED` |
| 数据一致性 | `enrollments` 2000 条、`selected_count` 合计 2000、重复行 **0** |

**结论**：队列状态完全落在 MySQL，进程崩溃不丢票、不重复；恢复靠轮询自愈，不需要人工干预。

## 实验 B：MySQL 不可用 → 降级行为

**方法**：`docker stop campus-enrollment-mysql-1`，然后在应用侧发请求。

| 操作 | 结果 |
|---|---|
| `GET /api/auth/csrf` | 200（session 在内存，不查库） |
| `POST /api/auth/login` | **401**（`UserDetailsService` 查库失败被 Spring Security 归为认证失败） |
| `docker start` + 15 秒 | 应用自愈：登录 200，恢复接单 |
| 恢复后发 100 票 | 全部受理，队列正常排空，无脏数据 |

**发现的可改进点**：数据库不可用时登录返回 **401 而不是 503**。用户体验上是"密码错了"，实际是"数据库挂了"，应区分 503 `SERVICE_UNAVAILABLE`。项目里 `ApiErrors` 已有一套错误码，加一条映射即可，本轮未改。

## 实验 C：行锁延迟 5 秒 → 幂等与容量

**方法**：另开会话 `SELECT ... FOR UPDATE` 锁住 `sections.id=991` 并 `SLEEP(5)`，同时向该班提交请求。

**受理层不受影响**：`BatchAdmissionService` 只写 `selection_requests`，不碰 `sections` 行，所以请求立刻拿到 202；延迟只发生在 worker 落库阶段（`tryOccupy` 等行锁）。这正是"受理与落库解耦"的实证。

**幂等验证**（同学生、同 `Idempotency-Key`，连发 3 次）：

| 次 | 受理结果 |
|---|---|
| 1 | 202，新票 `ticket_no=1` |
| 2 | 200，重放已有票 |
| 3 | 200，重放已有票 |

最终数据库：

```
selection_requests: 1 条（ticket_no=1, SUCCEEDED）
enrollments:        1 条
sections.selected_count: 1
```

**三次请求 = 一次扣减**，幂等键确实挡住了重复扣名额。

## 汇总

| 故障 | 期望 | 实测 |
|---|---|---|
| 应用 kill -9 | 未完成任务被重新消费 | ✅ 2000/2000 恢复，13.9 s，零丢失零重复 |
| MySQL 停机 | 明确失败、不产生脏数据 | ⚠️ 未产生脏数据，但登录返回 401 而非 503 |
| 行锁 5 s | 受理照常、落库等待、不重复扣减 | ✅ 202 立即返回；同 key 三次只扣一次 |

## 未做

- **Redis 掉线**：本项目 base/capacity 只把 Redis 用于 session store，业务路径不依赖它；停掉 Redis 影响的是会话而不是选课，价值低于上面三个实验，本轮跳过。
- **Toxiproxy 精细延迟**：本机无法访问 GitHub 下载二进制；改用"行锁 + SLEEP"注入同等语义的延迟，效果等价且不需要额外组件。
- **网络分区 / 时钟漂移**：需要多机环境，单机不适用。

## 复现

```powershell
# A：灌票 → kill → 重启
java -jar app.jar --enrollment.queue.worker-enabled=false
node bench/bench.js          # STUDENTS=2000 CONCURRENCY=2000
Stop-Process -Name java -Force
java -jar app.jar            # 13.9s 排空

# B：停库
docker stop campus-enrollment-mysql-1

# C：行锁注入
mysql -e "START TRANSACTION; SELECT id FROM sections WHERE id=991 FOR UPDATE; SELECT SLEEP(5); COMMIT;"
```
