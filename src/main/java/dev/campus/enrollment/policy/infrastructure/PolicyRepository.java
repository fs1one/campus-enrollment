package dev.campus.enrollment.policy.infrastructure;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import dev.campus.enrollment.policy.dto.PolicyModels.AcademicProfile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PolicyRepository {
    public record Evaluation(long sectionId, boolean missingProfile, boolean majorAllowed,
                             boolean yearAllowed, boolean creditAllowed) {}

    private final JdbcTemplate db;

    public PolicyRepository(JdbcTemplate db) { this.db = db; }

    public AcademicProfile profile(long studentId) {
        return db.query("SELECT major_code,admission_year FROM students WHERE id=?",
                (rs, n) -> new AcademicProfile(rs.getString("major_code"),
                        rs.getObject("admission_year", Integer.class)), studentId).stream().findFirst().orElse(null);
    }

    public Map<String, BigDecimal> limits() {
        return db.query("SELECT term_code,max_credits FROM term_credit_limits ORDER BY term_code",
                (rs, n) -> Map.entry(rs.getString("term_code"), rs.getBigDecimal("max_credits")))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public Map<String, BigDecimal> selectedCredits(long studentId) {
        return db.query("""
                SELECT s.term_code,SUM(c.credits) AS selected
                FROM enrollments e JOIN sections s ON s.id=e.section_id JOIN courses c ON c.id=s.course_id
                WHERE e.student_id=? GROUP BY s.term_code
                """, (rs, n) -> Map.entry(rs.getString("term_code"), rs.getBigDecimal("selected")), studentId)
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public List<Evaluation> evaluate(long studentId, List<Long> sectionIds) {
        if (sectionIds.isEmpty()) return List.of();
        String placeholders = sectionIds.stream().map(id -> "?").collect(Collectors.joining(","));
        // Batch previews reuse one student-scoped total per term. Keep the single
        // section path used by the worker free of derived-table materialization.
        boolean batch = sectionIds.size() > 1;
        String selectedCredits = batch ? "selected.credits" : """
                (SELECT SUM(c2.credits) FROM enrollments e JOIN sections s2 ON s2.id=e.section_id
                 JOIN courses c2 ON c2.id=s2.course_id WHERE e.student_id=st.id AND s2.term_code=s.term_code)
                """;
        String selectedJoin = batch ? """
                LEFT JOIN (
                  SELECT s2.term_code,SUM(c2.credits) AS credits
                  FROM enrollments e JOIN sections s2 ON s2.id=e.section_id JOIN courses c2 ON c2.id=s2.course_id
                  WHERE e.student_id=? GROUP BY s2.term_code
                ) selected ON selected.term_code=s.term_code
                """ : "";
        var parameters = new java.util.ArrayList<Object>();
        parameters.add(studentId);
        if (batch) parameters.add(studentId);
        parameters.addAll(sectionIds);
        return db.query("""
                SELECT s.id,
                  ((st.major_code IS NULL AND EXISTS (SELECT 1 FROM section_allowed_majors m WHERE m.section_id=s.id))
                   OR (st.admission_year IS NULL AND EXISTS (SELECT 1 FROM section_allowed_admission_years y WHERE y.section_id=s.id))) AS missing_profile,
                  (NOT EXISTS (SELECT 1 FROM section_allowed_majors m WHERE m.section_id=s.id)
                   OR EXISTS (SELECT 1 FROM section_allowed_majors m WHERE m.section_id=s.id AND m.major_code=st.major_code)) AS major_allowed,
                  (NOT EXISTS (SELECT 1 FROM section_allowed_admission_years y WHERE y.section_id=s.id)
                   OR EXISTS (SELECT 1 FROM section_allowed_admission_years y WHERE y.section_id=s.id AND y.admission_year=st.admission_year)) AS year_allowed,
                  (lim.max_credits IS NULL OR EXISTS (SELECT 1 FROM enrollments e WHERE e.student_id=st.id AND e.section_id=s.id)
                   OR COALESCE(%s,0)+c.credits <= lim.max_credits) AS credit_allowed
                FROM sections s JOIN courses c ON c.id=s.course_id JOIN students st ON st.id=?
                LEFT JOIN term_credit_limits lim ON lim.term_code=s.term_code
                %s
                WHERE s.id IN (%s) ORDER BY s.id
                """.formatted(selectedCredits, selectedJoin, placeholders), (rs, n) -> new Evaluation(rs.getLong("id"),
                rs.getBoolean("missing_profile"), rs.getBoolean("major_allowed"),
                rs.getBoolean("year_allowed"), rs.getBoolean("credit_allowed")), parameters.toArray());
    }

    public List<String> majors(long sectionId) {
        return db.queryForList("SELECT major_code FROM section_allowed_majors WHERE section_id=? ORDER BY major_code",
                String.class, sectionId);
    }

    public List<Integer> admissionYears(long sectionId) {
        return db.queryForList("SELECT admission_year FROM section_allowed_admission_years WHERE section_id=? ORDER BY admission_year",
                Integer.class, sectionId);
    }

    public boolean sectionExists(long sectionId) {
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM sections WHERE id=?)", Boolean.class, sectionId);
    }

    public boolean sectionFrozen(long sectionId) {
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM selection_requests WHERE section_id=?) "
                + "OR EXISTS(SELECT 1 FROM enrollments WHERE section_id=?)", Boolean.class, sectionId, sectionId);
    }

    public boolean termFrozen(String term) {
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM selection_requests r JOIN sections s ON s.id=r.section_id WHERE s.term_code=?) "
                + "OR EXISTS(SELECT 1 FROM enrollments e JOIN sections s ON s.id=e.section_id WHERE s.term_code=?)",
                Boolean.class, term, term);
    }

    public void saveLimit(String term, BigDecimal limit) {
        db.update("INSERT INTO term_credit_limits(term_code,max_credits) VALUES(?,?) "
                + "ON DUPLICATE KEY UPDATE max_credits=?", term, limit, limit);
    }

    public void saveSectionRule(long sectionId, List<String> majors, List<Integer> years) {
        db.update("DELETE FROM section_allowed_majors WHERE section_id=?", sectionId);
        db.update("DELETE FROM section_allowed_admission_years WHERE section_id=?", sectionId);
        for (String major : majors) db.update("INSERT INTO section_allowed_majors VALUES(?,?)", sectionId, major);
        for (Integer year : years) db.update("INSERT INTO section_allowed_admission_years VALUES(?,?)", sectionId, year);
    }
}
