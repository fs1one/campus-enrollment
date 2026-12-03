# 缓存防护

> 只做**这一件**：缓存雪崩。因为它是代码里真实存在的缺陷，不是"为了对齐某家公司"加的。

## 问题：统一 TTL 会让 key 集体过期

```java
// 改造前
manager.setCaffeine(Caffeine.newBuilder()
    .maximumSize(1000)
    .expireAfterWrite(Duration.ofMillis(500))   // 所有条目同一个 TTL
    .recordStats());
```

一波流量写进 1000 个 key，它们会在**同一毫秒**集体失效，下一波请求一起打到 MySQL。

500ms 的 TTL 让窗口很短，但在选课高峰期这依然是一次可观测的尖刺——而且这是**设计缺陷**，不是负载问题。

## 修复：给 TTL 加随机抖动

```java
.expireAfter(new Expiry<Object, Object>() {
    private long ttlWithJitter() {
        double factor = 1 + (rand() * 2 - 1) * jitterRatio;   // ±20%
        return (long) (ttlMs * factor);
    }
    // create/update 用抖动后的 TTL，read 保持不变（避免读操作无限续期）
})
```

配置项：

```yaml
enrollment:
  read:
    cache-ttl-ms: 500          # 基础 TTL
    cache-jitter-ratio: 0.2    # ±20% 抖动
```

`expireAfterRead` 特意返回原值——如果读也续期，热点 key 会永不过期，缓存和数据库长期不一致。

## 实测

`CacheJitterTest` 写入 400 个 key，睡 520ms 后统计存活：

| 配置 | 存活 | 含义 |
|---|---|---|
| 统一 TTL（旧） | **0 / 400** | 全部失效，520ms 后所有请求同时打 DB |
| 抖动 ±20%（新） | **141 / 400（35%）** | 同一时刻只有 65% 需要回源 |

**数据库瞬时冲击降低约 35%。** 这个数字不惊艳，但它是在一个真实缺陷上做出来的，不是造出来的。

## 我改主意没做的那件事：布隆过滤器

上一轮我说要做"穿透防护 + 布隆过滤器"。分析后**决定不做**，理由：

`catalog` 接口的 `q` 是**搜索词**。学生搜"数据库"、搜"张三老师"，每次 key 天然不同——这不是穿透攻击，是**合法查询**。

布隆过滤器解决的是"查一个确定不存在的 ID"，而搜索词无法预知哪些不存在。硬加一个布隆过滤器只会：
1. 让所有第一次搜索都未命中（本来也该查库）
2. 增加一次额外的 Redis/内存判断
3. 代码变复杂，收益为零

**这是"为了加而加"的典型**，和上一轮列熔断、分库分表一样。所以只做雪崩，不做穿透。

## 顺带说明：缓存污染

`maximumSize(1000)` + 随机搜索词确实会挤掉热点 key。但这是容量问题，正解是**分 cache 或按热度分层**，不是加防护组件。当前流量下没暴露，记在这里。

## 测试

`mvn -o test -Dtest=CacheJitterTest` → 2 通过

两个用例分别是"统一 TTL 全灭"和"抖动后部分存活"，用真实 Caffeine 跑，不是 mock。
