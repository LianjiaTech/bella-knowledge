ALTER TABLE `file_upload`
    ADD COLUMN `auto_complete` boolean NOT NULL DEFAULT false COMMENT '是否自动完成',
    ADD COLUMN `expected_parts` int NULL COMMENT '预期分片数',
    ADD COLUMN `expected_bytes` bigint NULL COMMENT '预期总大小',
    ADD COLUMN `last_part_etag` varchar(256) NULL COMMENT '完成时最后一片ETag',
    ADD COLUMN `last_part_size` bigint NULL COMMENT '完成时最后一片大小';
