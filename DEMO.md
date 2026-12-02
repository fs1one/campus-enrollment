# 5 分钟演示脚本

> 目标：任何人在 5 分钟内看懂"这个项目到底证明了什么"，并能现场跑出一条数据。

## 0. 开场（20 秒）

> 这是一个选课系统。功能部分很普通——登录、选课、退课、排队。
> 我做的不是功能，是**把每个技术决策变成可测的数字**：哪个方案快、快多少、代价是什么、什么时候会崩。

## 1. 先看结论（40 秒）

打开 [README.md](README.md) 的"核心结论"表，只讲三行：

| 问题 | 答案 | 数据 |
|---|---|---|
| 串行下悲观锁还是 CAS？ | 悲观锁略优 | 74.55s vs 79.70s |
| 放开并行谁更快？ | 只有 CAS 能用 | CAS+并行 42.12s；悲观锁并行 118/1000 票失败 |
| 最优能到多快？ | 4.7× | 74.55s → 15.95s |

一句话总结：**"我没选更快的那条路，我选了能说清代价的那条。"**

## 2. 现场跑一条（90 秒）

```powershell
# 起库
docker start campus-enrollment-mysql-1 book-redis

# 起服务（最优配置）
java -Xms2g -Xmx2g -jar target/campus-enrollment-0.1.0-SNAPSHOT.jar `
  --spring.profiles.active=capacity,demo `
  --enrollment.strategy=cas --enrollment.queue.section-parallelism=4

# 造 2000 张票、500 并发
cd bench
mysql -h127.0.0.1 -P3307 -uenrollment -penrollment-local enrollment -e "source reset-2k.sql"
$env:STUDENTS='2000'; $env:CONCURRENCY='500'; $env:SECTIONS='991,992,993,994,995,996,997,998,999,1000'; node bench.js
```

预期输出：`accepted 2000`、`qps ≈ 1100`、`p99 ≈ 720ms`，排空 6 秒左右。

**现场看点**：`enrollments` 恰好等于容量，`selected_count` 与之一致——零超卖。

## 3. 讲一个真 bug（90 秒）

打开 [STEADY-STATE.md](STEADY-STATE.md) 的"head 推进竞态"：

> 10000 请求规模下，队列永远排不干净，每轮剩 7–46 张票。查下来 head 被并发推进到了 `next_ticket`，越过了还在处理中的票——那 1% 的票既不是队头、也不在窗口里，永远没人认领。
>
> 修复前 382 秒超时，修复后 28.05 秒。

**这是整个项目最有价值的一段**：它只在规模化并发下出现，单批 1000 请求跑了十几轮都没暴露。

## 4. 讲代价（60 秒）

打开 [RESERVATION.md](RESERVATION.md) 的对比表：

> 我还实现了"预占-确认-释放"的库存模型。它让排空快 3 倍（1.79s vs 6.07s），但受理失败率 32–37%——因为受理阶段就开始抢行锁。
>
> 所以它适合低并发预占，不适合当主路径。**这是设计取舍，不是 bug。**

## 5. 收尾（30 秒）

> 项目里 9 份文档，每份对应一个实验；所有数字都能用 `bench/` 里的脚本复现。
> 我最想强调的是：这些结论里有两条是推翻我自己前一轮判断的——CAS 在并行下才赢，堆比策略影响更大。

## 常见追问

| 追问 | 怎么答 |
|---|---|
| 为什么不上 k6？ | 本机访问不了 GitHub 下载二进制，自建 Node 压测器，指标口径（QPS/P50/P95/P99/成功率）与 k6 对齐 |
| 为什么不用 Redis 预扣？ | 跨进程无共同事务，要配套预留账本 + 对账 + 租约，在当前串行架构下收益不抵复杂度，论文档里写了设计没实现 |
| 零超卖怎么保证的？ | 悲观锁靠行锁 + 锁内 count；CAS 靠 `UPDATE ... WHERE selected_count < capacity` 的影响行数；两种都保持 `selected_count == COUNT(enrollments)` |
| 数据可信吗？ | 每组数据都有 `bench/result-*.json` 原始记录；跨时段绝对值不可比的地方，文档里明确标注了 |
| 最难的部分？ | 不是写代码，是**让测量本身可信**——一开始用单批洪峰测吞吐，后来才发现测量方法错了，重做了整整一轮 |
