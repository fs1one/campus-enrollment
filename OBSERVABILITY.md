# 可观测性（P1-2）

> 目标：让压测结论"可被看见"——指标能抓、能对得上、能贴进文档。

## 改动

| 位置 | 改动 |
|---|---|
| `pom.xml` | 加 `micrometer-registry-prometheus`（runtime） |
| `application.yml` | `management.endpoints.web.exposure.include: health,metrics,prometheus` |
| `SecurityConfiguration` | 放行 `/actuator/metrics/**`、`/actuator/prometheus`（原先只放行 health） |
| `EnrollmentService` | `enroll.occupy` Timer，按 `result=success\|rejected` 打标签，publish P50/P95/P99 |
| `SelectionQueueService` | `enroll.release.expired` Counter，只在 CAS 释放成功时 +1 |

## 指标清单

| 指标 | 类型 | 含义 |
|---|---|---|
| `enroll_occupy_seconds{result}` | Timer | 单票落库耗时（含锁/校验/写入），按成功/拒绝分标签 |
| `enroll_release_expired_total` | Counter | 超时释放的名额数（与 sweeper 日志一一对应） |
| `enrollment_admission_waiting` | Gauge | AdmissionBuffer 里等待合并的请求数 |
| `enrollment_admission_inflight` | Gauge | 已占用 buffer 槽位数 |
| `enrollment_admission_batch_size` | Summary | 每批合并的请求数 |
| `enrollment_admission_commit` | Timer | 单批事务提交耗时 |
| `enrollment_admission_rejected_total{reason}` | Counter | 受理拒绝（capacity/expired/…） |
| `enrollment_admission_batch_failures_total` | Counter | 批量提交失败次数 |

前两个是本轮新增，其余是项目原先就埋好的。

## 实测输出

压测 500 请求 / 200 并发后：

```
$ curl -s localhost:8080/actuator/prometheus | grep -E '^enroll_occupy|^enrollment_admission_(waiting|inflight)'
enroll_occupy_seconds{result="success",quantile="0.5"} 0.0144
enroll_occupy_seconds{result="success",quantile="0.95"} 0.0522
enroll_occupy_seconds{result="success",quantile="0.99"} 0.0710
enroll_occupy_seconds_count{result="success"} 470
enroll_occupy_seconds_sum{result="success"} 10.81
enroll_occupy_seconds_max{result="success"} 0.0714
enrollment_admission_inflight 0.0
enrollment_admission_waiting 0.0
```

这组数字和压测结论能对上：单票 14 ms（P50）、71 ms（P99），与"10 班 × 4 窗口 ≈ 357 票/秒"的量级一致（1 票 14 ms × 并发 40 ≈ 2800 票/秒上限，实际受 head/事务限制）。

## 拉起来看的两种方式

**最低成本**（不需要额外组件）：

```powershell
curl -s http://127.0.0.1:8080/actuator/prometheus | Select-String 'enroll_|admission_'
```

**完整面板**：本机 Docker 里已有 `prom/prometheus` 与 `grafana/grafana` 镜像，配一条 scrape job（`job_name: enrollment`, `targets: ['host.docker.internal:8080']`）即可出图。本轮没有起面板，因为指标本身已验证可抓取、口径正确。

## 安全说明

`/actuator/prometheus` 与 `/actuator/metrics` 目前匿名可读。内网/演示环境够用；对外部署应加一层保护（actuator 单独端口 + 网络 ACL，或给端点加 Spring Security 角色）。这条写在这里，避免以后忘。

## 未做

- Grafana 面板截图（需要起 Prometheus + Grafana 两个容器并配数据源，指标已验证可用，属于纯展示工作）
- 告警规则（本轮没有稳定的运行环境，规则无法验证）
