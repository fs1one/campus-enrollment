package dev.campus.enrollment.policy.rule;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 规则引擎：按 priority 顺序跑一遍所有规则，<b>收集全部失败而不短路</b>。
 * <p>
 * 短路返回第一条失败实现简单，但学生拿到的会是"第一个问题"而不是"全部问题"——改完一个再提交，
 * 又冒出第二个，体验很差。真实教务系统会一次列出所有不满足项，这里对齐这个行为。
 * <p>
 * 代价是每条规则都要跑，所以 {@link RuleContext} 必须一次备齐数据，规则实现不允许查库。
 */
@Component
public class PolicyEngine {
    private final List<PolicyRule> rules;

    public PolicyEngine(List<PolicyRule> rules) {
        this.rules = rules.stream()
                .sorted(Comparator.comparingInt(PolicyRule::priority))
                .toList();
    }

    /** 跑完所有规则，返回失败项；全部通过时返回空列表。 */
    public List<RuleVerdict> violations(RuleContext context) {
        var failures = new ArrayList<RuleVerdict>();
        for (PolicyRule rule : rules) {
            RuleVerdict verdict;
            try {
                verdict = rule.evaluate(context);
            } catch (RuntimeException broken) {
                // 单条规则实现出错不应让整次选课失败，降级为"该规则不通过"并留下可追踪的 code。
                failures.add(RuleVerdict.fail("RULE_EVALUATION_FAILED",
                        "规则求值异常，请联系管理员",
                        Map.of("rule", rule.code(), "error", String.valueOf(broken.getMessage()))));
                continue;
            }
            if (verdict != null && !verdict.passed()) {
                failures.add(verdict);
            }
        }
        return failures;
    }

    /** 已注册的规则 code，便于自检与文档生成。 */
    public List<String> registeredCodes() {
        return rules.stream().map(PolicyRule::code).toList();
    }
}
