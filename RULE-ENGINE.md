# 规则引擎（B）

> 目标：把硬编码的规则判断变成**可插拔、可解释、可扩展**的结构。
> 真实教务系统的复杂度 80% 在业务规则，这部分做不好，性能再好也没用。

## 为什么不用 Drools / 通用表达式引擎

通用引擎写规则快，但有个致命问题：**规则一多就没人说得清某条判断是怎么来的**。

教务最怕的就是这个——学生来问"我为什么选不上"，你打开一个 .drl 文件或者一条 SpEL 表达式，
看不出这条规则是和谁冲突、参数从哪来、为什么是这个结果。

所以这里选**类型化规则**：

- 每种规则一个 Java 实现，必须写清 `code` / `message` / `detail`；
- 参数从 `policy_rules.params` 配置，但**判定逻辑是代码，可测试、可调试**；
- 拒绝原因天然结构化，直接进 `result_detail`（见 [EXPLAINABILITY.md](EXPLAINABILITY.md)）。

代价是加规则类型要改代码。但规则类型通常就那么几十种，而**解释能力**是天天要用的。

## 架构

```
PolicyEngine
  ├── 按 priority 排序跑一遍所有 PolicyRule
  ├── 收集全部失败（不短路）
  └── 单条规则抛异常时降级为 RULE_EVALUATION_FAILED，不影响其它规则

PolicyRule (接口)
  ├── code()      规则类型
  ├── priority()  执行顺序
  └── evaluate(RuleContext) → RuleVerdict

RuleContext (一次读齐的输入)
  ├── studentId / sectionId / courseId / termCode
  ├── completedCourses  已修成绩（courseId → grade）
  ├── currentTermCourses 本学期在修
  └── prerequisites     该课程的先修要求
```

**`RuleContext` 是设计的核心**：所有数据一次读齐，规则实现是纯函数。规则数量增长时不会变成
N 次数据库往返，也让每条规则都能用单元测试喂假数据验证。

## 关键设计：不短路

```java
public List<RuleVerdict> violations(RuleContext context) {
    // 跑完所有规则，收集全部失败
}
```

短路返回第一条实现简单，但学生拿到的会是"第一个问题"——改完再提交，又冒出第二个。

实测（两门先修课都没修）：

```json
{
  "missingPrerequisites": [
    {"courseId": 502, "course": "CS101 程序设计基础", "reason": "NOT_COMPLETED", "requiredGrade": 60.0},
    {"courseId": 503, "course": "MA101 高等数学",     "reason": "NOT_COMPLETED"}
  ],
  "count": 2
}
```

一次列全，学生知道要补两门，而不是补一门试一次。

## 先修课规则（PrerequisiteRule）

判定口径：

| 情况 | 结果 |
|---|---|
| 成绩表有记录且 ≥ minGrade（未配置则 60） | 通过 |
| 成绩表有记录但分数不够 | `GRADE_TOO_LOW` |
| 本学期在修，且 `allow_concurrent=true` | 通过（并发许可） |
| 本学期在修，但 `allow_concurrent=false` | `IN_PROGRESS_NOT_ALLOWED` |
| 完全没有记录 | `NOT_COMPLETED` |

`allow_concurrent` 对应真实场景里的"先修课可以同时修"（比如某些课程允许与前置课同学期）。

## 数据模型

```sql
-- 先修关系：关系型，不用 JSON，便于做图遍历和反向查询
course_prerequisites(course_id, prerequisite_course_id, min_grade, allow_concurrent)

-- 成绩：先修判定的数据源，真实系统由教务导入
course_grades(student_id, course_id, term_code, grade)   -- grade NULL = 在修未出分

-- 规则配置（为后续规则类型准备）
policy_rules(code, scope, scope_key, params, priority, enabled, version, ...)

-- 规则版本：单行表，任何规则变更 +1，多实例据此重载
policy_version(id, version)
```

## 与现有校验的关系

| 层 | 用途 | 特点 |
|---|---|---|
| `EligibilityService.evaluate` | 候选列表展示 | 一条 SQL 批量判断专业/年级/学分，快 |
| `PolicyEngine.violations` | 提交时的严格校验 | 逐条规则，可扩展，可解释 |

列表用轻量校验，提交走完整规则——这是分层的意义：列表要给几千个班都标出能不能选，
不能每个班跑一遍规则引擎。

## 实测

| 场景 | 结果 |
|---|---|
| 学生无先修成绩 | `PREREQUISITE_NOT_MET`，detail 列出缺的 1 门 |
| 学生有 85 分 | `SUCCEEDED ENROLLED` |
| 学生缺两门 | detail 列出 2 门，`count: 2` |

## 怎么加一条新规则

1. 实现 `PolicyRule`，返回明确的 `code/message/detail`；
2. 加 `@Component`，`PolicyEngine` 自动按 priority 排序注册；
3. 需要新数据就往 `RuleContext` 加字段（`PolicyRepository.ruleContext` 里一次读齐）；
4. 写单元测试喂假 `RuleContext`。

不需要改引擎、不需要改表。

## 分布式部分（下一步）

`policy_version` 表已就位，但还没接：

- 规则变更时 `version + 1`；
- 各实例定时（或订阅 Redis pub/sub）检查版本，变了就重载规则参数；
- 规则**代码**还是随版本发布，只有参数走热更新——这点要认，热更新只解决"改阈值"，不解决"改逻辑"。

## 测试

`mvn -o test` → 75 通过（3 个既有失败与时区/容器时钟相关，与本轮无关）
