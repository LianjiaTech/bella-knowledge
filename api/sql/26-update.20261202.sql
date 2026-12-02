ALTER TABLE `file_upload`
    ADD COLUMN `auto_complete` boolean NOT NULL DEFAULT false COMMENT '是否自动完成',
    ADD COLUMN `expected_parts` int NULL COMMENT '预期分片数',
    ADD COLUMN `expected_bytes` bigint NULL COMMENT '预期总大小';
