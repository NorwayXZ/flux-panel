-- Link Agent-driven dynamic DNS rules to node/failover IP auto-sync and add configurable connectivity probe source for entry failover.
-- Compatible with MySQL 5.7 and MySQL 8; safe to run more than once.
SET @col_exists := (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='dynamic_dns_rule' AND column_name='sync_node_ip');
SET @sql := IF(@col_exists=0,
               'ALTER TABLE `dynamic_dns_rule` ADD COLUMN `sync_node_ip` tinyint NOT NULL DEFAULT 1 AFTER `enabled`',
               'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @col_exists := (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='cross_entry_failover_group' AND column_name='probe_source_type');
SET @sql := IF(@col_exists=0,
               'ALTER TABLE `cross_entry_failover_group` ADD COLUMN `probe_source_type` varchar(16) NOT NULL DEFAULT ''panel'' AFTER `ttl`',
               'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @col_exists := (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='cross_entry_failover_group' AND column_name='probe_source_id');
SET @sql := IF(@col_exists=0,
               'ALTER TABLE `cross_entry_failover_group` ADD COLUMN `probe_source_id` bigint DEFAULT NULL AFTER `probe_source_type`',
               'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
