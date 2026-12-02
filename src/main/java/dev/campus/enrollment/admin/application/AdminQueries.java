package dev.campus.enrollment.admin.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AdminQueries {
    private static final Set<String> STUDENT_ROUTES=Set.of(
            "/api/catalog",
            "/api/rounds",
            "/api/sections",
            "/api/students/{studentId}/courses/{courseId}/sections",
            "/api/students/{studentId}/eligibility",
            "/api/students/{studentId}/dashboard",
            "/api/students/{studentId}/enrollments",
            "/api/students/{studentId}/enrollments/{sectionId}",
            "/api/students/{studentId}/enrollments/{sectionId}/requests/{ticketNo}",
            "/api/students/{studentId}/requests",
            "/api/students/{studentId}/requests/status",
            "/api/students/{studentId}/schedule",
            "/api/students/{studentId}/timetable");
    private final JdbcTemplate db;
    private final MeterRegistry runtime;

    public AdminQueries(JdbcTemplate db,MeterRegistry runtime) {
        this.db = db;
        this.runtime=runtime;
    }

    public Map<String,Object> metrics() {
        return Map.of("pending",db.queryForObject("SELECT COALESCE(SUM(pending_count),0) FROM selection_sequences",Long.class),
                "failed",db.queryForObject("SELECT COUNT(*) FROM selection_requests WHERE state='FAILED'",Long.class),
                "enrolled",db.queryForObject("SELECT COUNT(*) FROM enrollments",Long.class),
                "oldestPendingSeconds",db.queryForObject("SELECT COALESCE(MAX(TIMESTAMPDIFF(SECOND,q.accepted_at,CURRENT_TIMESTAMP(6))),0) FROM selection_sequences s JOIN selection_requests q ON q.section_id=s.section_id AND q.ticket_no=s.head_ticket WHERE s.pending_count>0",Long.class),
                "serverTime",Instant.now(),"instanceRuntime",instanceRuntime());
    }

    // These are counters for this JVM. Durable totals above are shared across all instances.
    public Map<String,Object> instanceRuntime() {
        var result=new LinkedHashMap<String,Object>();
        for(var name:List.of("enrollment.admission.waiting","enrollment.admission.inflight",
                "enrollment.read.inflight","enrollment.read.status.inflight")){
            var gauge=runtime.find(name).gauge();result.put(name,gauge==null?0:gauge.value());
        }
        for(var name:List.of("enrollment.admission.batch.size","enrollment.queue.full.batch.size")){
            var summary=runtime.find(name).summary();
            result.put(name+".count",summary==null?0:summary.count());
            result.put(name+".mean",summary==null||summary.count()==0?0:summary.mean());
            result.put(name+".total",summary==null?0:summary.totalAmount());
        }
        var commit=runtime.find("enrollment.admission.commit").timer();
        result.put("admissionCommitMeanMs",commit==null||commit.count()==0?0:commit.mean(TimeUnit.MILLISECONDS));
        result.put("admissionCommitMaxMs",commit==null?0:commit.max(TimeUnit.MILLISECONDS));
        var rejected=runtime.find("enrollment.read.rejected").counter();result.put("queryBusy",rejected==null?0:rejected.count());
        var statusRejected=runtime.find("enrollment.read.status.rejected").counter();
        result.put("statusQueryBusy",statusRejected==null?0:statusRejected.count());
        result.put("studentHttpRequests",studentHttpRequests());
        var redisCommands=redisCommandLatencies();
        result.put("redisCommandLatencyAvailable",!redisCommands.isEmpty());
        result.put("redisCommandLatencies",redisCommands);
        result.put("runtimeLoad",runtimeLoad());
        result.put("tomcatMetricsAvailable",!tomcatConnectors().isEmpty());
        result.put("tomcatConnectors",tomcatConnectors());
        var pools=runtime.find("hikaricp.connections.max").gauges().stream()
                .map(gauge->gauge.getId().getTag("pool")).filter(java.util.Objects::nonNull).distinct().sorted()
                .map(this::connectionPool).toList();
        result.put("connectionPoolMetricsAvailable",!pools.isEmpty());
        result.put("connectionPools",pools);
        return result;
    }

    private Map<String,Object> runtimeLoad() {
        var result=new LinkedHashMap<String,Object>();
        result.put("processCpuUsage",singleGauge("process.cpu.usage"));
        result.put("systemCpuUsage",singleGauge("system.cpu.usage"));
        result.put("jvmLiveThreads",singleGauge("jvm.threads.live"));
        var heapUsed=runtime.find("jvm.memory.used").tag("area","heap").gauges().stream()
                .mapToDouble(gauge->finite(gauge.value())==null?0:finite(gauge.value())).sum();
        var heapMax=runtime.find("jvm.memory.max").tag("area","heap").gauges().stream()
                .mapToDouble(gauge->finite(gauge.value())==null?0:finite(gauge.value())).sum();
        result.put("jvmHeapUsedBytes",heapUsed);
        result.put("jvmHeapMaxBytes",heapMax>0?heapMax:null);
        return result;
    }

    private Double singleGauge(String name) {
        var gauge=runtime.find(name).gauges().stream().findFirst().orElse(null);
        return gauge==null?null:finite(gauge.value());
    }

    private List<Map<String,Object>> tomcatConnectors() {
        return runtime.find("tomcat.threads.config.max").gauges().stream()
                .map(gauge->gauge.getId().getTag("name"))
                .filter(Objects::nonNull).distinct().sorted()
                .map(this::tomcatConnector).toList();
    }

    private Map<String,Object> tomcatConnector(String connector) {
        var result=new LinkedHashMap<String,Object>();
        result.put("name",connector);
        for(var metric:List.of("tomcat.threads.busy","tomcat.threads.current","tomcat.threads.config.max",
                "tomcat.connections.current","tomcat.connections.config.max","tomcat.connections.keepalive.current")) {
            var gauge=runtime.find(metric).tag("name",connector).gauge();
            result.put(switch(metric) {
                case "tomcat.threads.busy" -> "busyThreads";
                case "tomcat.threads.current" -> "currentThreads";
                case "tomcat.threads.config.max" -> "maxThreads";
                case "tomcat.connections.current" -> "currentConnections";
                case "tomcat.connections.config.max" -> "maxConnections";
                default -> "keepAliveConnections";
            },gauge==null?null:finite(gauge.value()));
        }
        return result;
    }

    private List<Map<String,Object>> studentHttpRequests() {
        return runtime.find("http.server.requests").timers().stream()
                .filter(timer->STUDENT_ROUTES.contains(timer.getId().getTag("uri")))
                .sorted(Comparator.comparing(AdminQueries::requestSortKey))
                .map(this::studentHttpRequest)
                .toList();
    }

    private static String requestSortKey(Timer timer) {
        var id=timer.getId();
        return String.join("|",Objects.toString(id.getTag("uri"),""),
                Objects.toString(id.getTag("method"),""),Objects.toString(id.getTag("status"),""));
    }

    private Map<String,Object> studentHttpRequest(Timer timer) {
        var id=timer.getId();
        var result=new LinkedHashMap<String,Object>();
        result.put("uri",id.getTag("uri"));
        result.put("method",id.getTag("method"));
        result.put("status",id.getTag("status"));
        result.put("count",timer.count());
        result.put("totalMs",timer.totalTime(TimeUnit.MILLISECONDS));
        result.put("meanMs",timer.mean(TimeUnit.MILLISECONDS));
        result.put("windowMaxMs",timer.max(TimeUnit.MILLISECONDS));
        result.put("windowP50Ms",percentile(timer,0.50));
        result.put("windowP95Ms",percentile(timer,0.95));
        result.put("windowP99Ms",percentile(timer,0.99));
        result.put("percentileSource","rolling-meter-percentile; not a per-wave percentile");
        return result;
    }

    private List<Map<String,Object>> redisCommandLatencies() {
        var result=new ArrayList<Map<String,Object>>();
        for(var metric:List.of("lettuce.command.firstresponse","lettuce.command.completion")) {
            String phase=metric.endsWith("firstresponse")?"first-response":"completion";
            var grouped=new java.util.TreeMap<String,List<Timer>>();
            for(var timer:runtime.find(metric).timers()) {
                String command=timer.getId().getTag("command");
                if(command!=null)grouped.computeIfAbsent(command,ignored->new ArrayList<>()).add(timer);
            }
            for(var entry:grouped.entrySet()) {
                var timers=entry.getValue();long count=timers.stream().mapToLong(Timer::count).sum();
                if(count==0)continue;
                double totalMs=timers.stream().mapToDouble(timer->timer.totalTime(TimeUnit.MILLISECONDS)).sum();
                double maxMs=timers.stream().mapToDouble(timer->timer.max(TimeUnit.MILLISECONDS)).max().orElse(0);
                var row=new LinkedHashMap<String,Object>();
                row.put("command",entry.getKey());row.put("phase",phase);row.put("count",count);
                row.put("totalMs",totalMs);row.put("meanMs",count==0?null:totalMs/count);
                row.put("windowMaxMs",maxMs);row.put("series",timers.size());
                row.put("windowP50Ms",timers.size()==1?percentile(timers.get(0),0.50):null);
                row.put("windowP95Ms",timers.size()==1?percentile(timers.get(0),0.95):null);
                row.put("windowP99Ms",timers.size()==1?percentile(timers.get(0),0.99):null);
                row.put("percentileSource","lettuce-client-rolling-meter; send-to-first-response or send-to-completion");
                result.add(row);
            }
        }
        result.sort(Comparator.comparing(row->row.get("command").toString()+"|"+row.get("phase")));
        return result;
    }

    private static Double percentile(Timer timer,double percentile) {
        for(var value:timer.takeSnapshot().percentileValues()) {
            if(Math.abs(value.percentile()-percentile)<0.000001) {
                double milliseconds=value.value(TimeUnit.MILLISECONDS);
                return milliseconds>0 && Double.isFinite(milliseconds)?milliseconds:null;
            }
        }
        return null;
    }

    private Map<String,Object> connectionPool(String pool) {
        var result=new LinkedHashMap<String,Object>();
        result.put("pool",pool);
        for(var name:List.of("active","idle","pending","max","min")) {
            var gauge=runtime.find("hikaricp.connections."+name).tag("pool",pool).gauge();
            result.put(name,gauge==null?null:finite(gauge.value()));
        }
        var total=runtime.find("hikaricp.connections").tag("pool",pool).gauge();
        result.put("total",total==null?null:finite(total.value()));
        for(var name:List.of("acquire","usage")) {
            var timer=runtime.find("hikaricp.connections."+name).tag("pool",pool).timer();
            // Cumulative durations/counts since JVM start; max uses the registry's time window.
            result.put(name,timer==null?null:Map.of("count",timer.count(),
                    "totalMs",timer.totalTime(TimeUnit.MILLISECONDS),"meanMs",timer.mean(TimeUnit.MILLISECONDS),
                    "maxMs",timer.max(TimeUnit.MILLISECONDS)));
        }
        var timeouts=runtime.find("hikaricp.connections.timeout").tag("pool",pool).counter();
        result.put("timeouts",timeouts==null?null:finite(timeouts.count()));
        return result;
    }

    private static Double finite(double value) {
        return Double.isFinite(value)?value:null;
    }

    public List<Map<String,Object>> results(String term,int page,int size) {
        return db.queryForList("""
                SELECT e.student_id AS studentId, st.name, u.username, s.id AS sectionId,
                  c.code AS courseCode,c.title AS courseTitle,s.label,s.term_code AS termCode,e.enrolled_at AS enrolledAt
                FROM enrollments e JOIN students st ON st.id=e.student_id
                LEFT JOIN user_accounts u ON u.student_id=st.id
                JOIN sections s ON s.id=e.section_id JOIN courses c ON c.id=s.course_id
                WHERE (?='' OR s.term_code=?) ORDER BY s.id,e.student_id LIMIT ? OFFSET ?
                """,term,term,size,(page-1)*size);
    }
}
