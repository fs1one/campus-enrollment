package dev.campus.enrollment.catalog.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import dev.campus.enrollment.audit.application.AuditService;
import dev.campus.enrollment.catalog.dto.CatalogModels.*;
import dev.campus.enrollment.common.configuration.EnrollmentConfigurationLock;
import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.common.persistence.JdbcInsert;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CatalogService {
    private final JdbcTemplate db;
    private final JdbcInsert inserts;
    private final EnrollmentConfigurationLock configuration;
    private final AuditService audit;

    public CatalogService(JdbcTemplate db, JdbcInsert inserts,
            EnrollmentConfigurationLock configuration, AuditService audit) {
        this.db = db;
        this.inserts = inserts;
        this.configuration = configuration;
        this.audit = audit;
    }

    @org.springframework.cache.annotation.Cacheable(cacheNames="catalog",key="{#term,#q,#page,#size}",sync=true)
    public CatalogPage catalog(String term, String q, int page, int size) {
        String where = " WHERE (? = '' OR s.term_code = ?) AND (? = '' OR LOCATE(?,c.title)>0 OR LOCATE(?,c.code)>0 OR LOCATE(?,s.teacher)>0)";
        Object[] filters = {term, term, q, q, q, q};
        long total = db.queryForObject("SELECT COUNT(*) FROM sections s JOIN courses c ON c.id=s.course_id" + where,
                Long.class, filters);
        var params = new ArrayList<>(List.of(filters)); params.add(size); params.add((page-1)*size);
        var rows = db.query("""
                SELECT s.*, c.code, c.title, c.credits,
                  s.capacity-(SELECT COUNT(*) FROM enrollments e WHERE e.section_id=s.id) remaining
                FROM sections s JOIN courses c ON c.id=s.course_id
                """ + where + " ORDER BY s.id LIMIT ? OFFSET ?", (rs,n) -> new SectionView(rs.getLong("id"),
                rs.getLong("course_id"), rs.getString("code"), rs.getString("title"), rs.getBigDecimal("credits"),
                rs.getString("label"), rs.getString("term_code"), rs.getString("teacher"), rs.getString("location"),
                rs.getInt("capacity"), rs.getInt("remaining"), List.of()), params.toArray());
        return new CatalogPage(withMeetings(rows),total,page,size);
    }

    public List<SectionView> schedule(long studentId) {
        return withMeetings(db.query("""
                SELECT s.*,c.code,c.title,c.credits,
                  s.capacity-(SELECT COUNT(*) FROM enrollments e WHERE e.section_id=s.id) remaining
                FROM sections s JOIN courses c ON c.id=s.course_id JOIN enrollments mine ON mine.section_id=s.id
                WHERE mine.student_id=? ORDER BY s.term_code,s.id
                """,(rs,n) -> new SectionView(rs.getLong("id"),rs.getLong("course_id"),rs.getString("code"),
                rs.getString("title"),rs.getBigDecimal("credits"),rs.getString("label"),rs.getString("term_code"),
                rs.getString("teacher"),rs.getString("location"),rs.getInt("capacity"),rs.getInt("remaining"),List.of()),studentId));
    }

    // A personal timetable needs course details and slots, without counting every classmate.
    public List<TimetableEntry> timetable(long studentId) {
        var rows = db.query("""
                SELECT s.id,s.course_id,s.label,s.term_code,s.teacher,s.location,c.code,c.title,c.credits
                FROM sections s JOIN courses c ON c.id=s.course_id JOIN enrollments mine ON mine.section_id=s.id
                WHERE mine.student_id=? ORDER BY s.term_code,s.id
                """, (rs,n) -> new TimetableEntry(rs.getLong("id"),rs.getLong("course_id"),rs.getString("code"),
                rs.getString("title"),rs.getBigDecimal("credits"),rs.getString("label"),rs.getString("term_code"),
                rs.getString("teacher"),rs.getString("location"),List.of()), studentId);
        var grouped = meetings(rows.stream().map(TimetableEntry::sectionId).toList());
        return rows.stream().map(r -> new TimetableEntry(r.sectionId(),r.courseId(),r.courseCode(),r.courseTitle(),
                r.credits(),r.label(),r.termCode(),r.teacher(),r.location(),grouped.getOrDefault(r.sectionId(),List.of()))).toList();
    }

    private Map<Long,List<Meeting>> meetings(List<Long> sectionIds) {
        if(sectionIds.isEmpty()) return Map.of();
        String placeholders = sectionIds.stream().map(id -> "?").collect(Collectors.joining(","));
        record Slot(long sectionId, Meeting meeting) {}
        var slots = db.query("SELECT * FROM section_meetings WHERE section_id IN (" + placeholders + ") ORDER BY day_of_week,start_period",
                (rs,n) -> new Slot(rs.getLong("section_id"), new Meeting(rs.getInt("day_of_week"),
                        rs.getInt("start_period"), rs.getInt("end_period"))), sectionIds.toArray());
        return slots.stream().collect(Collectors.groupingBy(Slot::sectionId,
                Collectors.mapping(Slot::meeting, Collectors.toList())));
    }

    private List<SectionView> withMeetings(List<SectionView> rows) {
        var grouped = meetings(rows.stream().map(SectionView::sectionId).toList());
        return rows.stream().map(r -> new SectionView(r.sectionId(), r.courseId(), r.courseCode(),
                r.courseTitle(), r.credits(), r.label(), r.termCode(), r.teacher(), r.location(), r.capacity(), r.remainingSeats(),
                grouped.getOrDefault(r.sectionId(), List.of()))).toList();
    }

    public List<Map<String,Object>> courses() {
        return db.queryForList("SELECT id,code,title,credits FROM courses ORDER BY id DESC LIMIT 500");
    }

    @Transactional public long createCourse(CourseInput input, String actor) {
        configuration.forUpdate();
        long id = inserts.insert("INSERT INTO courses(code,title,credits) VALUES(?,?,?)", input.code().trim(), input.title().trim(), input.credits());
        audit.record(actor, "CREATE_COURSE", "course=" + id + " code=" + input.code());
        return id;
    }

    @Transactional public long createSection(SectionInput input, String actor) {
        validateMeetings(input.meetings());
        configuration.forUpdate();
        if (db.queryForObject("SELECT COUNT(*) FROM courses WHERE id=?", Long.class, input.courseId()) == 0)
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND,"COURSE_NOT_FOUND","课程不存在");
        long id = inserts.insert("INSERT INTO sections(course_id,label,capacity,term_code,teacher,location) VALUES(?,?,?,?,?,?)",
                input.courseId(), input.label().trim(), input.capacity(), input.termCode(), input.teacher().trim(), input.location().trim());
        saveMeetings(id,input.meetings());
        audit.record(actor,"CREATE_SECTION","section="+id+" term="+input.termCode());
        return id;
    }

    @Transactional public void updateSection(long id, SectionInput input, String actor) {
        validateMeetings(input.meetings());
        configuration.forUpdate();
        if (db.queryForObject("SELECT COUNT(*) FROM selection_requests WHERE section_id=?", Long.class,id)>0
                || db.queryForObject("SELECT COUNT(*) FROM enrollments WHERE section_id=?",Long.class,id)>0)
            throw problem("SECTION_FROZEN","该班已产生选课请求，课程与排课信息已冻结；请新建教学班");
        if (db.update("UPDATE sections SET course_id=?,label=?,capacity=?,term_code=?,teacher=?,location=? WHERE id=?",
                input.courseId(),input.label().trim(),input.capacity(),input.termCode(),input.teacher().trim(),input.location().trim(),id)==0)
            throw new EnrollmentProblem(HttpStatus.NOT_FOUND,"SECTION_NOT_FOUND","教学班不存在");
        db.update("DELETE FROM section_meetings WHERE section_id=?",id);
        saveMeetings(id,input.meetings());
        audit.record(actor,"UPDATE_SECTION","section="+id);
    }

    private void saveMeetings(long section,List<Meeting> meetings) {
        for(var m:meetings) db.update("INSERT INTO section_meetings(section_id,day_of_week,start_period,end_period) VALUES(?,?,?,?)",
                section,m.dayOfWeek(),m.startPeriod(),m.endPeriod());
    }
    private static void validateMeetings(List<Meeting> meetings) {
        for(int i=0;i<meetings.size();i++) {
            var a=meetings.get(i);
            if(a.startPeriod()>=a.endPeriod()) throw problem("INVALID_MEETING","结束节次必须大于开始节次（不含结束节次）");
            for(int j=0;j<i;j++) {
                var b=meetings.get(j);
                if(a.dayOfWeek()==b.dayOfWeek() && a.startPeriod()<b.endPeriod() && a.endPeriod()>b.startPeriod())
                    throw problem("INVALID_MEETING","同一教学班的上课时段不能重叠");
            }
        }
    }

    private static EnrollmentProblem problem(String code, String message) {
        return new EnrollmentProblem(HttpStatus.CONFLICT, code, message);
    }
}
