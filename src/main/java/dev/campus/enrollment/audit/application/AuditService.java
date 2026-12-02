package dev.campus.enrollment.audit.application;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    private final JdbcTemplate db;

    public AuditService(JdbcTemplate db) {
        this.db = db;
    }

    /** Uses the business transaction so failed operations do not leave success audit records. */
    public void record(String actor, String action, String detail) {
        db.update("INSERT INTO admin_audit(actor,action,detail) VALUES(?,?,?)", actor, action, detail);
    }

    public List<Map<String, Object>> history(long before, int limit) {
        return db.queryForList("SELECT id,actor,action,detail,created_at AS createdAt "
                + "FROM admin_audit WHERE id<? ORDER BY id DESC LIMIT ?", before, limit);
    }
}
