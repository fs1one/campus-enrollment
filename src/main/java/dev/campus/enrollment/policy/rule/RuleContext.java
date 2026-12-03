package dev.campus.enrollment.policy.rule;

import java.util.List;
import java.util.Map;

/**
 * 规则求值上下文：一次求值需要的全部输入，由引擎一次性备好，规则实现不再查库。
 * <p>
 * 这样做的代价是上下文要带够数据，收益是同一次选课请求只读一次数据库——
 * 规则数量增长时不会变成 N 次往返。
 */
public record RuleContext(
        long studentId,
        long sectionId,
        long courseId,
        String termCode,
        /** 学生已修课程及成绩：courseId -> grade（null 表示在修/无成绩）。 */
        Map<Long, Double> completedCourses,
        /** 学生当前学期已选课程 id，用于"同 Term 修读"判断。 */
        List<Long> currentTermCourses,
        /** 该课程的全部先修要求，已按 course_prerequisites 读好。 */
        List<Prerequisite> prerequisites) {

    /** 一条先修要求。 */
    public record Prerequisite(long courseId, String courseCode, String courseTitle,
                               Double minGrade, boolean allowConcurrent) {}
}
