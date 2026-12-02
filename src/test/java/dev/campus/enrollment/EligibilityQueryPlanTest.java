package dev.campus.enrollment;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.campus.enrollment.catalog.application.CatalogService;
import dev.campus.enrollment.policy.infrastructure.PolicyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;

/** Real MySQL plan regression; fixtures and plans never use the demo database. */
@SpringBootTest(properties = {"enrollment.queue.worker-enabled=false"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(45)
class EligibilityQueryPlanTest {
    @MockitoSpyBean JdbcTemplate db;
    @Autowired PolicyRepository policies;
    @Autowired CatalogService catalog;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) {
        String url = System.getenv("ENROLLMENT_QUERY_DB_URL");
        if (url == null) {
            var mysql = new MySQLContainer<>("mysql:8.4").withDatabaseName("enrollment_query_test");
            mysql.start();
            props.add("spring.datasource.url", mysql::getJdbcUrl);
            props.add("spring.datasource.username", mysql::getUsername);
            props.add("spring.datasource.password", mysql::getPassword);
        } else {
            if (!url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/enrollment_query_test"))
                throw new IllegalArgumentException("Use the dedicated local schema enrollment_query_test");
            props.add("spring.datasource.url", () -> url);
            props.add("spring.datasource.username", () -> requiredEnv("ENROLLMENT_QUERY_DB_USER"));
            props.add("spring.datasource.password", () -> requiredEnv("ENROLLMENT_QUERY_DB_PASSWORD"));
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    @BeforeEach
    void fixtures() {
        for (String table : List.of("SPRING_SESSION", "user_accounts", "admin_audit", "selection_rounds",
                "selection_requests", "selection_sequences", "enrollments", "section_allowed_majors",
                "section_allowed_admission_years", "term_credit_limits", "section_meetings", "sections", "courses", "students"))
            db.update("DELETE FROM " + table);
        for (int start = 1; start <= 4096; start += 512) {
            String values = IntStream.range(start, Math.min(start + 512, 4097))
                    .mapToObj(id -> "(" + id + ",'Synthetic student','CS',2026)").collect(java.util.stream.Collectors.joining(","));
            db.update("INSERT INTO students(id,name,major_code,admission_year) VALUES " + values);
        }
        db.update("UPDATE students SET major_code='EE',admission_year=2025 WHERE id=2");
        db.update("UPDATE students SET major_code=NULL,admission_year=NULL WHERE id=3");
        db.update("INSERT INTO courses(id,code,title,credits) VALUES(10,'BASE','Existing',2),(20,'NEXT','Candidate',2)");
        db.update("INSERT INTO sections(id,course_id,label,capacity) VALUES(101,10,'Existing 1',4096),(102,10,'Existing 2',4096),"
                + "(103,10,'Existing 3',4096),(104,10,'Existing 4',4096)");
        String candidates = IntStream.rangeClosed(1001, 1100).mapToObj(id -> "(" + id + ",20,'Candidate',10)")
                .collect(java.util.stream.Collectors.joining(","));
        db.update("INSERT INTO sections(id,course_id,label,capacity) VALUES " + candidates);
        db.update("INSERT INTO enrollments(student_id,section_id) SELECT st.id,s.id FROM students st CROSS JOIN sections s WHERE s.id BETWEEN 101 AND 104");
        db.update("INSERT INTO term_credit_limits(term_code,max_credits) VALUES('2026-FALL',9.5),('2027-SPRING',0.5)");
        db.update("INSERT INTO section_meetings(section_id,day_of_week,start_period,end_period) VALUES(101,1,1,3),(102,2,1,3),(103,3,1,3),(104,4,1,3)");
        db.execute("ANALYZE TABLE students,sections,courses,enrollments");
        clearInvocations(db);
    }

    @Test
    void batchDoesNotRescanSelectedCoursesPerCandidate() throws Exception {
        var observations = new ArrayList<Map<String, Object>>();
        long hundredCandidateIndexNext = 0;
        for (int count : List.of(1, 16, 100)) {
            clearInvocations(db);
            var rows = policies.evaluate(1, IntStream.range(1001, 1001 + count).mapToObj(i -> (long)i).toList());
            assertThat(rows).hasSize(count).allSatisfy(row -> assertThat(row.creditAllowed()).isFalse());
            var measured = explainCaptured("missing_profile");
            emit("partial-" + count, measured);
            observations.add(Map.of("candidateCount", count, "query", measured));
            if (count == 100) {
                var reads = (Map<?, ?>)measured.get("sessionReads");
                hundredCandidateIndexNext = ((Number)reads.get("Handler_read_next")).longValue();
            }
        }
        // Also measure the other suspected read; do not attribute all page latency to eligibility.
        clearInvocations(db);
        assertThat(catalog.schedule(1)).hasSize(4).allSatisfy(row -> assertThat(row.remainingSeats()).isZero());
        var schedule = explainCaptured("JOIN enrollments mine");
        emit("plan", Map.of("students", 4096, "enrollments", 16384, "existingEnrollmentRowsPerStudent", 4,
                "distinctSelectedCoursesPerStudent", 1,
                "eligibility", observations, "schedule", schedule));
        compareInterleavedIfRequested(observations);
        assertThat(hundredCandidateIndexNext).as("Index traversal for 100 candidates must not rescan four selected courses 100 times")
                .isLessThanOrEqualTo(124);
    }

    @Test
    void batchAndSingleDecisionsMatchAcrossTermsProfilesDecimalsAndAlreadySelected() throws Exception {
        db.update("INSERT INTO courses(id,code,title,credits) VALUES(30,'HALF','Half credit',0.5)");
        for (int id = 1001; id <= 1100; id++) {
            String term = id % 3 == 0 ? "2027-SPRING" : id % 3 == 1 ? "2028-UNLIMITED" : "2026-FALL";
            db.update("UPDATE sections SET term_code=?,course_id=? WHERE id=?", term, id % 2 == 0 ? 30 : 20, id);
            if (id % 5 == 0) db.update("INSERT INTO section_allowed_majors VALUES(?,'CS')", id);
            if (id % 7 == 0) db.update("INSERT INTO section_allowed_admission_years VALUES(?,2026)", id);
        }
        int compared = 0;
        for (long student : List.of(1L, 2L, 3L)) {
            assertThat(policies.evaluate(student, List.of())).isEmpty();
            for (int size : List.of(1, 16, 100)) {
                var ids = new ArrayList<>(IntStream.range(1001, 1001 + size).mapToObj(i -> (long)i).toList());
                ids.add(101L); ids.add(1001L); ids.add(999999L);
                var batch = policies.evaluate(student, ids);
                var expectedIds = ids.stream().filter(id -> id != 999999).distinct().sorted().toList();
                assertThat(batch).extracting(PolicyRepository.Evaluation::sectionId).containsExactlyElementsOf(expectedIds);
                for (var row : batch) {
                    long id = row.sectionId();
                    boolean major = id == 101 || id % 5 != 0 || student == 1;
                    boolean year = id == 101 || id % 7 != 0 || student == 1;
                    boolean missing = student == 3 && id != 101 && (id % 5 == 0 || id % 7 == 0);
                    BigDecimal credits = id % 2 == 0 ? new BigDecimal("0.5") : new BigDecimal("2");
                    boolean credit = id == 101 || id % 3 == 1
                            || (id % 3 == 0 ? credits.compareTo(new BigDecimal("0.5")) <= 0
                            : new BigDecimal("8").add(credits).compareTo(new BigDecimal("9.5")) <= 0);
                    assertThat(row).isEqualTo(new PolicyRepository.Evaluation(id, missing, major, year, credit));
                    assertThat(policies.evaluate(student, List.of(id))).containsExactly(row);
                    compared++;
                }
            }
        }
        assertThat(policies.evaluate(999999, List.of(1001L))).isEmpty();
        assertThat(policies.evaluate(999999, List.of(1001L, 1002L))).isEmpty();
        emit("rules", Map.of("batchDecisionsComparedWithIndependentOracleAndSingle", compared,
                "missingStudentReturnsEmpty", true, "emptyInputReturnsEmpty", true));
    }

    private Map<String, Object> explainCaptured(String marker) {
        var invocation = mockingDetails(db).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("query") && call.getRawArguments().length == 3
                        && call.getRawArguments()[0] instanceof String sql && sql.contains(marker))
                .findFirst().orElseThrow();
        Object[] args = invocation.getRawArguments();
        String sql = (String) args[0];
        Object[] parameters = (Object[]) args[2];
        String plan = String.join("\n", db.queryForList("EXPLAIN ANALYZE " + sql, String.class, parameters));
        String jsonPlan = String.join("\n", db.queryForList("EXPLAIN FORMAT=JSON " + sql, String.class, parameters));
        // MySQL's TREE omits SELECT-list child iterators, including under a consuming
        // aggregate. Measure the unwrapped statement on one physical connection too.
        var reads = db.execute((ConnectionCallback<Map<String, Long>>) connection -> {
            var before = sessionReads(connection);
            int rowCount = 0;
            try (var statement = connection.prepareStatement(sql)) {
                for (int i = 0; i < parameters.length; i++) statement.setObject(i + 1, parameters[i]);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) rows.getObject(column);
                        rowCount++;
                    }
                }
            }
            var delta = sessionReads(connection);
            delta.replaceAll((key, value) -> value - before.get(key));
            delta.put("resultRows", (long)rowCount);
            return delta;
        });
        return Map.of("sql", sql, "parameters", parameters, "plan", plan,
                "jsonPlan", jsonPlan, "sessionReads", reads);
    }

    private static Map<String, Long> sessionReads(Connection connection) throws SQLException {
        var values = new HashMap<String, Long>();
        try (var statement = connection.createStatement();
                var rows = statement.executeQuery("SHOW SESSION STATUS WHERE Variable_name IN ('Handler_read_key','Handler_read_next','Handler_read_rnd_next')")) {
            while (rows.next()) values.put(rows.getString(1), rows.getLong(2));
        }
        return values;
    }

    private record StatementQuery(String sql, Object[] parameters) {}
    private record TimedRows(double milliseconds, List<PolicyRepository.Evaluation> rows) {}

    private void compareInterleavedIfRequested(List<Map<String, Object>> observations) throws Exception {
        String baselineFile = System.getenv("ENROLLMENT_QUERY_BASELINE_REPORT");
        if (baselineFile == null || baselineFile.isBlank()) return;
        var baseline = json.readTree(Files.readString(Path.of(baselineFile))).path("plan").path("eligibility");
        var comparisons = new ArrayList<Map<String, Object>>();
        for (var observation : observations) {
            int count = (int)observation.get("candidateCount");
            var prior = java.util.stream.StreamSupport.stream(baseline.spliterator(), false)
                    .filter(item -> item.path("candidateCount").asInt() == count).findFirst().orElseThrow().path("query");
            var current = json.valueToTree(observation.get("query"));
            for (boolean pageShape : count == 16 ? List.of(false, true) : List.of(false)) {
                var oldQuery = statementQuery(prior, pageShape);
                var newQuery = statementQuery(current, pageShape);
                List<Double> oldSamples = new ArrayList<>(), newSamples = new ArrayList<>();
                db.execute((ConnectionCallback<Void>) connection -> {
                    for (int iteration = -4; iteration < 24; iteration++) {
                        TimedRows oldResult, newResult;
                        if ((iteration & 1) == 0) {
                            oldResult = timeRows(connection, oldQuery); newResult = timeRows(connection, newQuery);
                        } else {
                            newResult = timeRows(connection, newQuery); oldResult = timeRows(connection, oldQuery);
                        }
                        assertThat(newResult.rows()).containsExactlyElementsOf(oldResult.rows());
                        if (iteration >= 0) { oldSamples.add(oldResult.milliseconds()); newSamples.add(newResult.milliseconds()); }
                    }
                    return null;
                });
                comparisons.add(Map.of("candidateCount", count, "includesFourAlreadySelected", pageShape,
                        "warmupPairs", 4, "measuredPairs", 24, "alternatingOrder", true,
                        "beforeMs", timingSummary(oldSamples), "afterMs", timingSummary(newSamples),
                        "beforeSamplesMs", oldSamples, "afterSamplesMs", newSamples));
            }
        }
        emit("paired", Map.of("scope", "Same-connection alternating SQL comparison; includes prepare, execute and row mapping; no concurrent writes or HTTP load",
                "allComparedResultsEqual", true, "comparisons", comparisons));
    }

    private static StatementQuery statementQuery(com.fasterxml.jackson.databind.JsonNode query, boolean pageShape) {
        String sql = query.path("sql").asText();
        if (!sql.stripLeading().startsWith("SELECT ") || !sql.contains("missing_profile") || sql.contains(";"))
            throw new IllegalArgumentException("Comparison requires a captured eligibility SELECT");
        var args = new ArrayList<Object>();
        for (var item : query.path("parameters")) args.add(item.longValue());
        if (pageShape) for (int i = 0; i < 4; i++) args.set(args.size() - 4 + i, 101L + i);
        return new StatementQuery(sql, args.toArray());
    }

    private static TimedRows timeRows(Connection connection, StatementQuery query) throws SQLException {
        long started = System.nanoTime();
        var values = new ArrayList<PolicyRepository.Evaluation>();
        try (var statement = connection.prepareStatement(query.sql())) {
            for (int i = 0; i < query.parameters().length; i++) statement.setObject(i + 1, query.parameters()[i]);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) values.add(new PolicyRepository.Evaluation(rows.getLong("id"), rows.getBoolean("missing_profile"),
                        rows.getBoolean("major_allowed"), rows.getBoolean("year_allowed"), rows.getBoolean("credit_allowed")));
            }
        }
        return new TimedRows((System.nanoTime() - started) / 1_000_000.0, values);
    }

    private static Map<String, Double> timingSummary(List<Double> samples) {
        var sorted = samples.stream().sorted().toList();
        return Map.of("p50", sorted.get(11), "p95", sorted.get(22), "max", sorted.get(23));
    }

    private void emit(String name, Map<String, Object> data) throws Exception {
        String evidence = System.getenv("ENROLLMENT_QUERY_EVIDENCE_DIR");
        if (evidence != null) Files.writeString(Path.of(evidence, name + ".json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(data) + "\n");
        System.out.println("ELIGIBILITY_QUERY_OBSERVATION " + name + " " + json.writeValueAsString(data));
    }
}
