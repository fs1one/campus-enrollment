package dev.campus.enrollment.student.application;

import java.util.List;
import java.util.Map;

import dev.campus.enrollment.audit.application.AuditService;
import dev.campus.enrollment.common.persistence.JdbcInsert;
import dev.campus.enrollment.common.configuration.EnrollmentConfigurationLock;
import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.policy.dto.PolicyModels.AcademicProfile;
import dev.campus.enrollment.student.dto.CreateStudentRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;

@Service
public class StudentService {
    private final JdbcTemplate db;
    private final JdbcInsert inserts;
    private final PasswordEncoder passwords;
    private final AuditService audit;
    private final EnrollmentConfigurationLock configuration;

    public StudentService(JdbcTemplate db, JdbcInsert inserts, PasswordEncoder passwords, AuditService audit,
            EnrollmentConfigurationLock configuration) {
        this.db = db;
        this.inserts = inserts;
        this.passwords = passwords;
        this.audit = audit;
        this.configuration = configuration;
    }

    @Transactional public long createStudent(CreateStudentRequest input, String actor) {
        long id = inserts.insert("INSERT INTO students(name,major_code,admission_year) VALUES(?,?,?)",
                input.name().trim(), input.majorCode(), input.admissionYear());
        db.update("INSERT INTO user_accounts(username,password_hash,display_name,role,student_id) VALUES(?,?,?,'STUDENT',?)",
                input.username(),passwords.encode(input.password()),input.name().trim(),id);
        audit.record(actor,"CREATE_STUDENT","student="+id+" username="+input.username());
        return id;
    }

    public List<Map<String,Object>> students(String q,int page,int size) {
        return db.queryForList("SELECT s.id,s.name,u.username,s.major_code AS majorCode,s.admission_year AS admissionYear "
                + "FROM students s JOIN user_accounts u ON u.student_id=s.id "
                + "WHERE LOCATE(?,u.username)>0 OR LOCATE(?,s.name)>0 ORDER BY s.id LIMIT ? OFFSET ?",q,q,size,(page-1)*size);
    }

    @Transactional
    public void updateAcademicProfile(long studentId, AcademicProfile profile, String actor) {
        configuration.forUpdate();
        var rows = db.queryForList("SELECT id FROM students WHERE id=? FOR UPDATE", Long.class, studentId);
        if (rows.isEmpty()) throw new EnrollmentProblem(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "学生不存在");
        boolean active = db.queryForObject("SELECT EXISTS(SELECT 1 FROM selection_requests WHERE student_id=? AND state='PENDING') "
                + "OR EXISTS(SELECT 1 FROM enrollments WHERE student_id=?)", Boolean.class, studentId, studentId);
        if (active) throw new EnrollmentProblem(HttpStatus.CONFLICT, "STUDENT_PROFILE_FROZEN",
                "该学生存在待处理申请或已选课程，学籍信息暂不可修改");
        db.update("UPDATE students SET major_code=?,admission_year=? WHERE id=?",
                profile.majorCode(), profile.admissionYear(), studentId);
        audit.record(actor, "UPDATE_ACADEMIC_PROFILE", "student=" + studentId
                + " major=" + profile.majorCode() + " admissionYear=" + profile.admissionYear());
    }
}
