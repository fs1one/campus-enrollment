-- 规则引擎：类型化规则 + 参数化配置 + 版本号（用于多实例失效广播）
CREATE TABLE policy_rules (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(64) NOT NULL COMMENT '规则类型：PREREQUISITE / CREDIT_LIMIT / MAJOR_SCOPE ...',
    scope VARCHAR(16) NOT NULL DEFAULT 'GLOBAL' COMMENT 'GLOBAL / TERM / COURSE / SECTION',
    scope_key VARCHAR(64) NULL COMMENT 'term_code / course_id / section_id',
    params JSON NULL COMMENT '规则参数，结构由 code 决定',
    priority INT NOT NULL DEFAULT 100 COMMENT '执行顺序，小的先跑',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    effective_from DATETIME(6) NULL,
    effective_to DATETIME(6) NULL,
    version BIGINT NOT NULL DEFAULT 1 COMMENT '每次变更 +1，多实例据此失效缓存',
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    updated_by VARCHAR(64) NULL,
    UNIQUE KEY uk_policy_rule (code, scope, scope_key),
    KEY idx_policy_enabled (enabled, priority)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 先修课：关系型存储，比塞进 JSON 更好查、更好做图遍历
CREATE TABLE course_prerequisites (
    course_id BIGINT NOT NULL,
    prerequisite_course_id BIGINT NOT NULL,
    min_grade DECIMAL(4,1) NULL COMMENT '最低成绩，NULL 表示及格即可',
    allow_concurrent BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否允许同 Term 修读（并发许可）',
    PRIMARY KEY (course_id, prerequisite_course_id),
    KEY idx_prereq_reverse (prerequisite_course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 规则发布版本：单行表，任何规则变更时 +1；实例轮询此值决定是否重载
CREATE TABLE policy_version (
    id INT NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL DEFAULT 1,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO policy_version (id, version) VALUES (1, 1) ON DUPLICATE KEY UPDATE id = id;

-- 成绩表：先修课判定的数据源。真实系统里由教务系统对接导入，这里作为本地快照。
CREATE TABLE course_grades (
    student_id BIGINT NOT NULL,
    course_id BIGINT NOT NULL,
    term_code VARCHAR(16) NOT NULL,
    grade DECIMAL(4,1) NULL COMMENT 'NULL 表示在修未出分',
    PRIMARY KEY (student_id, course_id),
    KEY idx_course_grades_course (course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
