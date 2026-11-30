-- ============================================================
-- MySQL 建表脚本（Spring Boot 启动时自动执行）
-- 使用 IF NOT EXISTS，可重复执行；已有表结构不会被修改
-- ============================================================

CREATE TABLE IF NOT EXISTS users
(
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    username     VARCHAR(50)  NOT NULL,
    password     VARCHAR(255) NOT NULL,
    display_name VARCHAR(100) DEFAULT NULL,
    role         VARCHAR(20)  NOT NULL DEFAULT 'USER',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_username (username)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS chat_message
(
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    conversation_id VARCHAR(64) NOT NULL,
    message_type    VARCHAR(16) NOT NULL,
    payload         LONGTEXT    NOT NULL,
    created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_chat_message_conversation (conversation_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS user_memory
(
    id                     BIGINT      NOT NULL AUTO_INCREMENT,
    user_id                VARCHAR(64) NOT NULL,
    content                LONGTEXT    NOT NULL,
    category               VARCHAR(32)  DEFAULT NULL,
    importance             INT         NOT NULL DEFAULT 5,
    status                 VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    vector_id              VARCHAR(64)  DEFAULT NULL,
    source_conversation_id VARCHAR(64)  DEFAULT NULL,
    created_at             DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at             DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_user_memory_user (user_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- ------------------------------------------------------------
-- 业务编号序列
-- 隔离维度：biz_type（业务类型） + biz_date（业务日期）
--   · 不同业务类型各自独立发号，互不串号
--   · 每天从 0001 重新开始，编号长度稳定
--   · 主键行级锁只锁当前 (biz_type, biz_date)，不同业务线互不阻塞
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS biz_sequence
(
    biz_type      VARCHAR(32) NOT NULL COMMENT '业务类型，如 WO（工单）',
    biz_date      CHAR(8)     NOT NULL COMMENT '业务日期 yyyyMMdd',
    prefix        VARCHAR(16) NOT NULL COMMENT '编号前缀，如 WO',
    current_value INT         NOT NULL DEFAULT 1 COMMENT '当前已分配到的序号',
    updated_at    DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (biz_type, biz_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT '业务编号序列';

-- ------------------------------------------------------------
-- 工单表
-- status 存枚举名而非状态码：可直接读、增减状态不用维护码表
-- version 乐观锁：转派/审批是低冲突场景，比悲观行锁轻
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS work_order
(
    id          VARCHAR(32)  NOT NULL COMMENT '工单号：WO-yyyyMMdd-0001',
    title       VARCHAR(200) NOT NULL COMMENT '标题',
    description TEXT COMMENT '描述',
    priority    VARCHAR(16)  NOT NULL COMMENT 'HIGH / MEDIUM / LOW',
    status      VARCHAR(32)  NOT NULL COMMENT '状态枚举名',
    reporter_id VARCHAR(64)  NOT NULL COMMENT '创建人',
    assignee_id VARCHAR(64)  DEFAULT NULL COMMENT '当前处理人',
    version     INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_wo_assignee_status (assignee_id, status),
    KEY idx_wo_status_created (status, created_at),
    KEY idx_wo_reporter (reporter_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT '工单表';
