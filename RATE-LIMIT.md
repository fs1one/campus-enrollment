# 写限流

> 公网选课系统的基本盘：防止单个学生脚本刷、防止单 IP 打爆。
> 只拦**写操作**（选课/退课提交），读接口已有并发上限保护（`ReadCapacityConfiguration`）。

## 实现

| 组件 | 作用 |
|---|---|
| `WriteRateLimitConfiguration` | `WebMvcConfigurer` + `HandlerInterceptor`，只拦 `PUT/DELETE /api/students/{id}/enrollments/{sid}` |
| Caffeine 本地缓存 | 一分钟窗口计数，20 万 key 上限 |
| 双层配额 | 学生维度 + 来源 IP 维度，任一超限即 429 |
| `ErrorResponse.detail` | 429 响应带 `{scope, limitPerMinute}`，前端能算出还要等多久 |

## 配置

```yaml
enrollment:
  rate-limit:
    enabled: ${RATE_LIMIT_ENABLED:true}
    student-per-minute: ${RATE_LIMIT_STUDENT:30}
    ip-per-minute: ${RATE_LIMIT_IP:300}
```

## 实测

配置 `student-per-minute=10`，同一学生连续提交：

```
第 11 次开始限流：
{"code":"STUDENT_RATE_LIMITED",
 "message":"选课提交过于频繁，请稍后再试",
 "detail":{"scope":"student","limitPerMinute":10}}
状态分布: {"202":10,"429":4}
```

第 1–10 次正常受理（202），第 11 次起 429，响应带 `Retry-After: 60`。

## 踩到的坑：计数被加了两次

第一版直接 `incrementAndGet()`，结果第 6 次就触发（配额 10）。

原因：同一个请求被多个匹配的拦截器链命中，`preHandle` 执行两次，计数翻倍。

修复：用请求属性做幂等——

```java
if (request.getAttribute(CHECKED) != null) return true;
request.setAttribute(CHECKED, Boolean.TRUE);
```

修复后第 11 次触发，与配置一致。

## 测试环境

`src/test/resources/application.yml` 里关闭限流：

```yaml
enrollment:
  rate-limit:
    enabled: false
```

理由：`EnrollmentHttpTest` 会在几秒内发几十次选课请求，那是验证并发正确性，不是滥用。限流本身用 `bench/rate-test.js` 单独验证。

## 已知限制

**计数是进程内的。** 多实例部署时，同一学生打到不同实例上会各自计数，实际配额变成 N 倍。真实部署要换成 Redis 计数（`INCR` + `EXPIRE`）或网关层限流。

这一条没有在本版解决——写在这里，比假装解决了更诚实。

## 还能加什么

- 按学号做"突发 vs 持续"两层（令牌桶 + 漏桶），现在只有固定窗口；
- 登录失败也计数（防撞库），现在只限选课提交；
- 限流命中写审计表，便于事后判断"是外挂还是手抖"。
