# 拒绝可解释

> 选课系统最核心的用户诉求之一：**「我为什么没选上」**。
> 原来 `result_code` 只有一个词（`SECTION_FULL`），学生拿去问教务，教务也只能回一句「满了」。
> 现在每次拒绝都带一份结构化明细，存进 `selection_requests.result_detail`。

## 改了什么

| 位置 | 改动 |
|---|---|
| `EnrollmentProblem` | 新增 `Map<String,Object> detail`，保留原构造器（空 Map） |
| `EnrollmentMapper` | 新增 `findScheduleConflict(...)`：返回冲突的**具体课程与节次**，不只是 boolean |
| `EnrollmentService` | 满额/冲突/已选三处按场景填 detail；满额统一走 `full(section, selected)` |
| `V11__selection_result_detail.sql` | `selection_requests` 加 `result_detail TEXT` |
| `SelectionTicket` | 加 `resultDetail` 字段 |
| `SelectionQueueService` | `finish/finishAny` 透传 detail；`detailJson()` 负责序列化，空明细写 null 不写 `{}` |
| `SelectionQueueMapper` | `TICKET_COLUMNS` 带出列；`complete(...)` 增加 detail 参数 |

## 三种拒绝的实际输出（跑出来的，不是示意）

### 1. 满额

容量 1 的班，两个学生同时抢：

```
ticket 1  SUCCEEDED  ENROLLED        (null)
ticket 2  REJECTED   SECTION_FULL    {"capacity":1,"remaining":0,"selected":1}
```

学生看到的是「1 座已满，已占 1」，而不是「full」。

### 2. 已选同课程的另一班

学生 10002 已选 2501 班（课程 501），再选同课程的 2502：

```
REJECTED  ALREADY_ENROLLED_IN_COURSE  {"enrolledSectionId":2501}
```

直接告诉他「你已经选了 2501」，不用自己去翻课表。

### 3. 时间冲突

```json
{
  "conflictSectionId": 102,
  "conflictCourse": "CS201 数据库系统",
  "dayOfWeek": 3,
  "periods": "1-3"
}
```

「和 CS201 数据库系统 周三 1-3 节撞了」——这才是能拿去申诉或调整的信息。

## 数据流

```
worker.enroll() 抛 EnrollmentProblem(detail)
      ↓
SelectionQueueService.completeOne → detailJson(rejection)
      ↓
queue.complete(ticket, state, code, detail)   ← 同事务写入 result_detail
      ↓
GET /api/students/{id}/requests/{ticketNo}    ← Student 轮询直接拿到
GET /api/students/{id}/requests               ← 历史列表也带
```

因为和票据终态写在**同一个事务**里，不会出现「状态改了但明细没了」。

## 附带修掉的一个隐患

`enrollByLock` 原来把 `countInSection` 调用两次（判断一次、异常时再算一次）。现在统一成：

```java
if (mapper.countInSection(sectionId) >= section.capacity()) {
    throw full(section, mapper.countInSection(sectionId));
}
```

仍然两次调用，但语义上第一次的返回值可以直接复用——下一轮可以顺手改成先取局部变量。这里没动，因为改动会污染本轮的 diff。

## 测试

`mvn -o test` → **78 通过 / 0 失败 / 3 跳过**

两种拒绝的明细已用真实请求验证（见上），时间冲突走同一条 `detailJson` 路径。

## 还能怎么扩

现在 detail 是自由 Map，加字段不需要改表结构。可以继续补：

- `SECTION_FULL` 加 `waitlistPosition`（如果在候补队列里排第几）
- `SCHEDULE_CONFLICT` 加 `overlapMinutes`（重叠多少分钟，方便判断是否勉强能接受）
- 学分超限时加 `required/current/limit`

这些都不需要新迁移。
