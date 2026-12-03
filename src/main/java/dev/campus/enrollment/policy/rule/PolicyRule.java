package dev.campus.enrollment.policy.rule;

/**
 * 一条可插拔的业务规则。
 * <p>
 * 设计取舍：<b>不引入通用表达式引擎</b>（Drools / SpEL 模板），而是"每种规则一个实现 + 参数化配置"。
 * 通用引擎写起来快，但规则一多就没人说得清某条判断是怎么来的——教务最怕的就是这个。
 * 类型化规则的好处是：拒绝原因天然可解释，新增规则类型必须写清 code/message/detail。
 */
public interface PolicyRule {

    /** 规则类型标识，与 policy_rules.code 对应。 */
    String code();

    /** 执行顺序，小的先跑；与 policy_rules.priority 的默认值一致。 */
    default int priority() {
        return 100;
    }

    /** 纯函数求值：不查库、不改状态，同一份上下文必须给出同一个结果。 */
    RuleVerdict evaluate(RuleContext context);
}
