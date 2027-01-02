package com.admin.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;

@Slf4j
@Component
public class AssetAndDynamicDnsSchemaInitializer {
    private final JdbcTemplate jdbcTemplate;

    public AssetAndDynamicDnsSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initialize() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS dynamic_dns_provider ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,name varchar(100) NOT NULL,provider varchar(24) NOT NULL,"
                    + "credential_a varchar(2048) NOT NULL,credential_b varchar(2048) DEFAULT NULL,enabled tinyint NOT NULL DEFAULT 1,"
                    + "last_error varchar(500) DEFAULT NULL,created_time bigint NOT NULL,updated_time bigint NOT NULL,"
                    + "PRIMARY KEY(id),UNIQUE KEY uk_dynamic_dns_provider(provider,name)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS dynamic_dns_rule ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,name varchar(100) NOT NULL,source_type varchar(16) NOT NULL DEFAULT 'node',"
                    + "node_id bigint DEFAULT NULL,connector_id bigint DEFAULT NULL,"
                    + "provider_source varchar(16) NOT NULL DEFAULT 'dynamic',provider_ref_id bigint NOT NULL,provider varchar(24) NOT NULL,"
                    + "zone_ref_id bigint DEFAULT NULL,zone_name varchar(253) NOT NULL,record_name varchar(253) NOT NULL,"
                    + "record_type varchar(8) NOT NULL,ttl int NOT NULL DEFAULT 600,check_interval_seconds int NOT NULL DEFAULT 60,"
                    + "enabled tinyint NOT NULL DEFAULT 1,sync_node_ip tinyint NOT NULL DEFAULT 1,last_detected_ip varchar(128) DEFAULT NULL,last_applied_ip varchar(128) DEFAULT NULL,"
                    + "provider_record_id varchar(128) DEFAULT NULL,last_status varchar(24) NOT NULL DEFAULT 'pending',"
                    + "last_error varchar(500) DEFAULT NULL,last_checked_at bigint DEFAULT NULL,last_updated_at bigint DEFAULT NULL,"
                    + "created_time bigint NOT NULL,updated_time bigint NOT NULL,PRIMARY KEY(id),"
                    + "UNIQUE KEY uk_dynamic_dns_record(provider,zone_name,record_name,record_type),KEY idx_dynamic_dns_due(enabled,last_checked_at)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            ensureColumn("dynamic_dns_rule", "source_type", "varchar(16) NOT NULL DEFAULT 'node' AFTER name");
            ensureColumn("dynamic_dns_rule", "connector_id", "bigint DEFAULT NULL AFTER node_id");
            ensureColumn("dynamic_dns_rule", "sync_node_ip", "tinyint NOT NULL DEFAULT 1 AFTER enabled");
            ensureNullableColumn("dynamic_dns_rule", "node_id", "bigint DEFAULT NULL");
            ensureIndex("dynamic_dns_rule", "idx_dynamic_dns_source", "source_type,node_id,connector_id");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS dynamic_dns_history ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,rule_id bigint NOT NULL,old_ip varchar(128) DEFAULT NULL,"
                    + "new_ip varchar(128) DEFAULT NULL,status varchar(24) NOT NULL,error varchar(500) DEFAULT NULL,created_time bigint NOT NULL,"
                    + "PRIMARY KEY(id),KEY idx_dynamic_dns_history(rule_id,created_time)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        } catch (DataAccessException e) {
            log.error("Asset and dynamic DNS storage initialization failed", e);
        }
    }

    private void ensureColumn(String table, String column, String definition) {
        SchemaSupport.ensureColumn(jdbcTemplate, table, column, definition);
    }

    private void ensureNullableColumn(String table, String column, String definition) {
        String nullable = jdbcTemplate.queryForObject(
                "SELECT IS_NULLABLE FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
                String.class, table, column);
        if (!"YES".equalsIgnoreCase(nullable)) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` MODIFY COLUMN `" + column + "` " + definition);
        }
    }

    private void ensureIndex(String table, String index, String columns) {
        SchemaSupport.ensureIndex(jdbcTemplate, table, index, columns);
    }
}
