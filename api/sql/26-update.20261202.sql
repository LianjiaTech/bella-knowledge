ALTER TABLE `file_upload`
    ADD COLUMN `auto_complete` boolean NOT NULL DEFAULT false COMMENT '是否自动完成',
    ADD COLUMN `expected_parts` int NULL COMMENT '预期分片数',
    ADD COLUMN `expected_bytes` bigint NULL COMMENT '预期总大小',
    ADD COLUMN `uploaded_parts` int NOT NULL DEFAULT 0 COMMENT '已写入的分片次数（含重传），用于自动完成快速门控';
