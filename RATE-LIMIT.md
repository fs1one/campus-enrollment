# 写限流

> 公网选课系统的基本盘：防止单个学生脚本刷。
> 只拦**写操作**（选课/退课提交），读接口已有并发上限保护（`ReadCapacityConfiguration`）。

## 实现（v2：跨实例）

| 组件 | 作用 |
|---|---|
| `WriteRateLimitConfiguration` | `HandlerInterceptor`，只拦 `PUT/DELETE /api/students/{id}/enrollments/{sid}` |
| **Redis 计数** | Lua 脚本原子 `INCR + EXPIRE`，key `enroll:rate:student:{id}`，**跨实例共享** |
| Caffeine 兜底 | Redis 不可用时退回本地计数，打 `enrollment.rate.redis.fallback` 指标 |
| 429 响应 | `Retry-After: 60` + `detail{scope, limitPerMinute}` |

```lua
local current = redis.call('INCR', KEYS[1])
if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
return current
```

`INCR` 和 `EXPIRE` 必须在同一个脚本里——分开调用时如果 `EXPIRE` 失败，key 会永不过期，该学生被永久封禁。

## IP 维度默认关闭

`ip-per-minute` 默认 **0（关闭）**。

理由来自 [MULTI-INSTANCE.md](MULTI-INSTANCE.md) 的实测：双实例 + 3000 请求，2400 个被 IP 限流误杀（80%）。学校场景几万学生共享同一个 NAT 出口，按 IP 限速必然误伤。

**按来源限速是网关/反向代理的职责**（Nginx `limit_req`、云 WAF），放在应用层既不准也没法按实例协调。

## 实测：跨实例一致

两个实例（8080 / 8081）交替接收同一学生的请求，配额 10/分钟：

```
第 11 次开始限流：{"code":"STUDENT_RATE_LIMITED",...,"detail":{"limitPerMinute":10}}
状态分布: {"202":10,"429":6}

Redis: enroll:rate:student:10005 = 16   (16 次请求全部计数)
       TTL = 59s                         (过期正确)
```

关键点：**第 11 次**才触发，不是每个实例各 10 次。v1 的进程内计数会变成总共 20 次才限流（配额翻倍）。

## 降级路径的一个诚实说明

Redis 停掉后测降级，结果 5 个请求全部 503——**但不是限流的问题**：capacity profile 用 Redis 存 session，Redis 挂了 `SessionStoreAvailabilityConfiguration` 先短路了，请求根本到不了限流拦截器。

所以"Redis 挂 → 退回本地计数"这条路径在这个配置下无法单独验证。代码保留（`try/catch` + fallback + 指标），但真实场景里 Redis 挂 = 会话挂，系统整体不可用，限流的降级只是防御性设计，不是可用性保障。

要真正验证它，得用 base profile（JDBC session）+ 一个独立的 Redis 实例。

## 配置

```yaml
enrollment:
  rate-limit:
    enabled: ${RATE_LIMIT_ENABLED:true}
    student-per-minute: ${RATE_LIMIT_STUDENT:30}
    ip-per-minute: ${RATE_LIMIT_IP:0}        # 0 = 关闭，交给网关
    window-seconds: ${RATE_LIMIT_WINDOW:60}
```

## 测试环境

`src/test/resources/application.yml` 关闭限流：用例会在几秒内发几十次选课，那是并发正确性验证。

限流本身用 `bench/rate-test.js` 单独验证（支持 `BASES` 多实例轮转）。

## 还能加什么

- 学生维度做成令牌桶（现在固定窗口，窗口边界有 2 倍突发）；
- 登录失败也计数（防撞库），现在只限选课提交；
- 限流命中写审计表，便于事后区分"外挂"和"手抖"。

## 三种算法（v3）

从固定窗口扩成三种可切换实现，全部走 Redis Lua 原子执行：

| 算法 | 特点 | 适用 |
|---|---|---|
| `fixed-window` | 最省内存，**窗口边界允许 2 倍突发** | 粗粒度保护 |
| `sliding-window` | 任意窗口内严格不超限，ZSET 记录时间戳 | 精确计费/配额 |
| `token-bucket` | 允许配置突发容量，长期平均速率受控 | **默认**，最贴近真实网关 |

配置：`enrollment.rate-limit.algorithm: token-bucket | sliding-window | fixed-window`

### 为什么默认令牌桶

学生提交是**突发式**的（课间、放号那一刻集中提交），一刀切平滑会误伤正常用户。
令牌桶用 capacity 允许突发、用 refill 控制长期速率，是网关的通用做法。

### 实测（真实 Redis，21 组断言）

```
并发 200 次、上限 20：
  FIXED_WINDOW   放行 20  ← 严格守住
  SLIDING_WINDOW 放行 20  ← 严格守住
  TOKEN_BUCKET   放行 20  ← 严格守住

4 个周期（每周期 1000ms、配额 3）累计放行：
  FIXED_WINDOW   = 6
  SLIDING_WINDOW = 6
  TOKEN_BUCKET   = 10   ← 按流逝时间连续补充，稳定流量下更宽松

空闲 3 个窗口后：令牌桶一次放行 5 个（桶满即突发）
```

**并发安全是这三条里最关键的**：读-算-写分开执行会超发，Lua 单线程执行把判断和扣减合成原子操作。

### 一个诚实的边界

固定窗口的「2 倍突发」是理论清晰的（窗口末尾打满 + 窗口开头再打满），但用 sleep 精确卡边界的测试
时序精度不够（±20ms），实测里固定窗口和滑动窗口表现接近。这个差异写在文档里，没有假装测出来。