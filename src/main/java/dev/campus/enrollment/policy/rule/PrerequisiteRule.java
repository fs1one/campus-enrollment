package dev.campus.enrollment.policy.rule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 先修课规则：修读某课程前必须已完成其全部先修课，且成绩达标。
 * <p>
 * 判定口径：
 * <ul>
 *   <li>成绩表里有这门课且分数 ≥ minGrade（未配置则 ≥ 60）→ 通过；</li>
 *   <li>成绩表里有记录但无分数（在修未出分）→ 仅当 allowConcurrent 且确实在本学期选课中才通过；</li>
 *   <li>其余一律不通过。</li>
 * </ul>
 * 拒绝时一次列出<b>全部</b>缺失的先修课，而不是第一条——学生改完一个再撞下一个是最糟的体验。
 */
@Component
public class PrerequisiteRule implements PolicyRule {
    private static final double DEFAULT_PASS_GRADE = 60.0;

    @Override
    public String code() {
        return "PREREQUISITE";
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public RuleVerdict evaluate(RuleContext context) {
        if (context.prerequisites().isEmpty()) {
            return RuleVerdict.pass();
        }
        var failures = new ArrayList<Map<String, Object>>();
        for (RuleContext.Prerequisite prerequisite : context.prerequisites()) {
            Double grade = context.completedCourses().get(prerequisite.courseId());
            boolean takingThisTerm = context.currentTermCourses().contains(prerequisite.courseId());

            if (grade == null) {
                String why = takingThisTerm && prerequisite.allowConcurrent()
                        ? "IN_PROGRESS_ALLOWED"
                        : takingThisTerm ? "IN_PROGRESS_NOT_ALLOWED" : "NOT_COMPLETED";
                if ("IN_PROGRESS_ALLOWED".equals(why)) {
                    continue;
                }
                failures.add(describe(prerequisite, why, null));
                continue;
            }
            double required = prerequisite.minGrade() == null ? DEFAULT_PASS_GRADE : prerequisite.minGrade();
            if (grade < required) {
                failures.add(describe(prerequisite, "GRADE_TOO_LOW", grade));
            }
        }
        if (failures.isEmpty()) {
            return RuleVerdict.pass();
        }
        return RuleVerdict.fail("PREREQUISITE_NOT_MET",
                "先修课程未满足要求",
                Map.of("missingPrerequisites", List.copyOf(failures), "count", failures.size()));
    }

    private static Map<String, Object> describe(RuleContext.Prerequisite prerequisite,
                                                String reason, Double actualGrade) {
        var detail = new java.util.LinkedHashMap<String, Object>();
        detail.put("courseId", prerequisite.courseId());
        detail.put("course", prerequisite.courseCode() + " " + prerequisite.courseTitle());
        detail.put("reason", reason);
        if (prerequisite.minGrade() != null) {
            detail.put("requiredGrade", prerequisite.minGrade());
        }
        if (actualGrade != null) {
            detail.put("actualGrade", actualGrade);
        }
        detail.put("allowConcurrent", prerequisite.allowConcurrent());
        return Map.copyOf(detail);
    }
}
