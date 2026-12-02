package dev.campus.enrollment.enrollment.infrastructure.persistence;

import java.util.List;

import dev.campus.enrollment.enrollment.dto.CatalogEntry;
import dev.campus.enrollment.enrollment.model.Enrollment;
import dev.campus.enrollment.enrollment.model.Section;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EnrollmentMapper {
    record CandidateRow(long sectionId, String courseCode, String courseTitle, String label,
                        int capacity, int remainingSeats, boolean alreadyEnrolledInCourse,
                        boolean scheduleConflict) {}

    @Select("""
            SELECT s.id AS sectionId, c.code AS courseCode, c.title AS courseTitle,
                   s.label, s.capacity,
                   s.capacity - (SELECT COUNT(*) FROM enrollments e WHERE e.section_id = s.id)
                       AS remainingSeats
            FROM sections s JOIN courses c ON c.id = s.course_id
            ORDER BY s.id
            """)
    List<CatalogEntry> listSections();

    @Select("SELECT EXISTS (SELECT 1 FROM students WHERE id = #{studentId})")
    boolean studentExists(@Param("studentId") long studentId);

    @Select("SELECT EXISTS (SELECT 1 FROM courses WHERE id = #{courseId})")
    boolean courseExists(@Param("courseId") long courseId);

    @Select("""
            SELECT s.id AS sectionId, c.code AS courseCode, c.title AS courseTitle, s.label, s.capacity,
                   s.capacity - (SELECT COUNT(*) FROM enrollments seat WHERE seat.section_id = s.id)
                       AS remainingSeats,
                   EXISTS (
                       SELECT 1 FROM enrollments e JOIN sections enrolled ON enrolled.id = e.section_id
                       WHERE e.student_id = #{studentId} AND enrolled.course_id = s.course_id
                         AND enrolled.term_code = s.term_code
                   ) AS alreadyEnrolledInCourse,
                   EXISTS (
                       SELECT 1
                       FROM enrollments e
                       JOIN sections enrolled_section ON enrolled_section.id = e.section_id
                       JOIN section_meetings enrolled_meeting ON enrolled_meeting.section_id = e.section_id
                       JOIN section_meetings target_meeting ON target_meeting.section_id = s.id
                       WHERE e.student_id = #{studentId}
                         AND enrolled_section.term_code = s.term_code
                         AND enrolled_meeting.day_of_week = target_meeting.day_of_week
                         AND target_meeting.start_period < enrolled_meeting.end_period
                         AND target_meeting.end_period > enrolled_meeting.start_period
                   ) AS scheduleConflict
            FROM sections s JOIN courses c ON c.id = s.course_id
            WHERE s.course_id = #{courseId}
            ORDER BY s.id
            """)
    List<CandidateRow> listCourseCandidates(@Param("studentId") long studentId,
                                            @Param("courseId") long courseId);

    @Select("SELECT id FROM students WHERE id = #{studentId} FOR UPDATE NOWAIT")
    Long lockStudent(@Param("studentId") long studentId);

    @Select("SELECT id, course_id AS courseId, capacity FROM sections WHERE id = #{sectionId} FOR UPDATE NOWAIT")
    Section lockSection(@Param("sectionId") long sectionId);

    /** Lock-free read for the CAS strategy: no row lock is taken before the atomic update. */
    @Select("SELECT id, course_id AS courseId, capacity FROM sections WHERE id = #{sectionId}")
    Section findSection(@Param("sectionId") long sectionId);

    /**
     * CAS allocation: succeeds only while the section still has a free seat.
     * Returns 1 when this caller took the last seat, 0 when the section is full.
     */
    @Update("""
            UPDATE sections SET selected_count = selected_count + 1
             WHERE id = #{sectionId} AND selected_count < capacity
            """)
    int tryOccupy(@Param("sectionId") long sectionId);

    /** Used by the locking strategy, which already proved capacity under the row lock. */
    @Update("UPDATE sections SET selected_count = selected_count + 1 WHERE id = #{sectionId}")
    int bumpSelectedCount(@Param("sectionId") long sectionId);

    @Update("UPDATE sections SET selected_count = selected_count - 1 WHERE id = #{sectionId} AND selected_count > 0")
    int releaseSeat(@Param("sectionId") long sectionId);

    @Select("SELECT selected_count FROM sections WHERE id = #{sectionId}")
    int selectedCount(@Param("sectionId") long sectionId);

    @Select("""
            SELECT student_id AS studentId, section_id AS sectionId, enrolled_at AS enrolledAt
            FROM enrollments WHERE student_id = #{studentId} ORDER BY section_id
            """)
    List<Enrollment> listEnrollments(@Param("studentId") long studentId);

    @Select("""
            SELECT e.student_id AS studentId, e.section_id AS sectionId, e.enrolled_at AS enrolledAt
            FROM enrollments e JOIN sections s ON s.id = e.section_id
            WHERE e.student_id = #{studentId} AND s.course_id = #{courseId}
              AND s.term_code = (SELECT term_code FROM sections WHERE id = #{sectionId})
            """)
    Enrollment findForCourse(@Param("studentId") long studentId, @Param("courseId") long courseId,
                             @Param("sectionId") long sectionId);

    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM enrollments e
                JOIN sections enrolled_section ON enrolled_section.id = e.section_id
                JOIN sections target_section ON target_section.id = #{sectionId}
                JOIN section_meetings enrolled_meeting ON enrolled_meeting.section_id = e.section_id
                JOIN section_meetings target_meeting ON target_meeting.section_id = #{sectionId}
                WHERE e.student_id = #{studentId}
                  AND enrolled_section.term_code = target_section.term_code
                  AND enrolled_meeting.day_of_week = target_meeting.day_of_week
                  AND target_meeting.start_period < enrolled_meeting.end_period
                  AND target_meeting.end_period > enrolled_meeting.start_period
            )
            """)
    boolean hasScheduleConflict(@Param("studentId") long studentId, @Param("sectionId") long sectionId);

    /** 冲突的具体来源：哪门课、星期几、第几节。给用户看的解释不是「冲突了」，而是「和数据库 A 班撞了周三 1-3 节」。 */
    record ScheduleConflict(long sectionId, String courseCode, String courseTitle,
                            int dayOfWeek, int startPeriod, int endPeriod) {}

    @Select("""
            SELECT e.section_id AS sectionId, c.code AS courseCode, c.title AS courseTitle,
                   m.day_of_week AS dayOfWeek, m.start_period AS startPeriod, m.end_period AS endPeriod
            FROM enrollments e
            JOIN sections enrolled ON enrolled.id = e.section_id
            JOIN courses c ON c.id = enrolled.course_id
            JOIN sections target ON target.id = #{sectionId}
            JOIN section_meetings m ON m.section_id = e.section_id
            JOIN section_meetings tm ON tm.section_id = #{sectionId}
            WHERE e.student_id = #{studentId}
              AND enrolled.term_code = target.term_code
              AND m.day_of_week = tm.day_of_week
              AND tm.start_period < m.end_period
              AND tm.end_period > m.start_period
            ORDER BY m.day_of_week, m.start_period
            LIMIT 1
            """)
    ScheduleConflict findScheduleConflict(@Param("studentId") long studentId, @Param("sectionId") long sectionId);

    @Select("SELECT COUNT(*) FROM enrollments WHERE section_id = #{sectionId}")
    int countInSection(@Param("sectionId") long sectionId);

    @Insert("INSERT INTO enrollments(student_id, section_id) VALUES (#{studentId}, #{sectionId})")
    void insert(@Param("studentId") long studentId, @Param("sectionId") long sectionId);

    @Delete("DELETE FROM enrollments WHERE student_id = #{studentId} AND section_id = #{sectionId}")
    int delete(@Param("studentId") long studentId, @Param("sectionId") long sectionId);

    @Update("UPDATE students SET roster_version = roster_version + 1 WHERE id = #{studentId}")
    void incrementRosterVersion(@Param("studentId") long studentId);
}
