package com.admin.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;

/**
 * Retains migration-backed legacy tables for safe rollback, exit-pool IP reputation settings, and node deletion cascade;
 * standalone management APIs and background jobs for these removed modules no longer run.
 */
@Slf4j
@Component
public class LegacyApplicationSchemaInitializer {
    private final JdbcTemplate jdbcTemplate;

    public LegacyApplicationSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initialize() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS docker_app_instance ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT, user_id int NOT NULL, node_id bigint NOT NULL, "
                    + "template_id varchar(40) NOT NULL, name varchar(100) NOT NULL, container_name varchar(120) NOT NULL, "
                    + "image varchar(200) NOT NULL, host_port int NOT NULL, container_port int NOT NULL, "
                    + "domain_route_id bigint DEFAULT NULL, state varchar(24) NOT NULL DEFAULT 'draft', "
                    + "last_error varchar(500) DEFAULT NULL, last_command text DEFAULT NULL, rollback_command text DEFAULT NULL, "
                    + "backup_path varchar(500) DEFAULT NULL, detected tinyint NOT NULL DEFAULT 0, "
                    + "created_time bigint NOT NULL, updated_time bigint NOT NULL, PRIMARY KEY (id), "
                    + "UNIQUE KEY uk_docker_app_node_container (node_id, container_name), "
                    + "KEY idx_docker_app_node (node_id,state), KEY idx_docker_app_user (user_id,state), "
                    + "KEY idx_docker_app_domain_route (domain_route_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS docker_app_event ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT, app_id bigint DEFAULT NULL, node_id bigint NOT NULL, "
                    + "event_type varchar(32) NOT NULL, status varchar(24) NOT NULL, detail varchar(500) DEFAULT NULL, "
                    + "created_time bigint NOT NULL, PRIMARY KEY (id), KEY idx_docker_app_event_app (app_id,created_time), "
                    + "KEY idx_docker_app_event_node (node_id,created_time)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            ensureColumn("docker_app_instance", "compose_path", "varchar(500) DEFAULT NULL AFTER rollback_command");
            ensureColumn("docker_app_instance", "version_label", "varchar(80) DEFAULT NULL AFTER image");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS server_asset ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,node_id bigint DEFAULT NULL,name varchar(120) NOT NULL,"
                    + "provider varchar(100) DEFAULT NULL,region varchar(100) DEFAULT NULL,cpu_spec varchar(100) DEFAULT NULL,"
                    + "memory_mb int DEFAULT NULL,disk_gb int DEFAULT NULL,bandwidth_mbps int DEFAULT NULL,"
                    + "currency varchar(8) NOT NULL DEFAULT 'CNY',monthly_cost decimal(12,2) NOT NULL DEFAULT 0,"
                    + "purchase_date bigint DEFAULT NULL,expiry_date bigint DEFAULT NULL,auto_renew tinyint NOT NULL DEFAULT 0,"
                    + "ipv4 varchar(64) DEFAULT NULL,ipv6 varchar(128) DEFAULT NULL,asn varchar(32) DEFAULT NULL,"
                    + "network_line varchar(160) DEFAULT NULL,traffic_plan varchar(160) DEFAULT NULL,tags varchar(500) DEFAULT NULL,"
                    + "notes text DEFAULT NULL,reminder_enabled tinyint NOT NULL DEFAULT 1,reminder_days varchar(64) NOT NULL DEFAULT '30,7,3,1,0',"
                    + "created_time bigint NOT NULL,updated_time bigint NOT NULL,PRIMARY KEY(id),UNIQUE KEY uk_server_asset_node(node_id),"
                    + "KEY idx_server_asset_expiry(expiry_date)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS ip_quality_provider_setting ("
                    + "id bigint unsigned NOT NULL,ipqs_api_key text DEFAULT NULL,abuseipdb_api_key text DEFAULT NULL,"
                    + "updated_time bigint NOT NULL,PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS ip_quality_scan ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,node_id bigint NOT NULL,status varchar(16) NOT NULL,"
                    + "public_ipv4 varchar(64) DEFAULT NULL,public_ipv6 varchar(128) DEFAULT NULL,country_code varchar(8) DEFAULT NULL,country varchar(80) DEFAULT NULL,"
                    + "region varchar(120) DEFAULT NULL,city varchar(120) DEFAULT NULL,asn varchar(32) DEFAULT NULL,organization varchar(255) DEFAULT NULL,network_type varchar(32) DEFAULT NULL,"
                    + "risk_score int DEFAULT NULL,risk_level varchar(16) DEFAULT NULL,confidence varchar(16) DEFAULT NULL,risk_sources_json longtext,blacklist_json longtext,"
                    + "unlock_json longtext,dns_json longtext,ports_json longtext,error varchar(500) DEFAULT NULL,started_at bigint NOT NULL,finished_at bigint DEFAULT NULL,PRIMARY KEY(id),"
                    + "KEY idx_ip_quality_node(node_id,started_at),KEY idx_ip_quality_status(status,started_at)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS quality_probe_task ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,name varchar(100) NOT NULL,source_node_id bigint NOT NULL,"
                    + "target_type varchar(16) NOT NULL DEFAULT 'custom',target_node_id bigint DEFAULT NULL,target_host varchar(253) NOT NULL,"
                    + "port int NOT NULL,protocol varchar(12) NOT NULL,path varchar(512) NOT NULL DEFAULT '/',server_name varchar(253) DEFAULT NULL,"
                    + "ip_family varchar(8) NOT NULL DEFAULT 'auto',sample_count int NOT NULL DEFAULT 5,timeout_ms int NOT NULL DEFAULT 5000,"
                    + "interval_minutes int NOT NULL DEFAULT 15,retention_days int NOT NULL DEFAULT 30,enabled tinyint NOT NULL DEFAULT 0,"
                    + "running tinyint NOT NULL DEFAULT 0,next_run_at bigint DEFAULT NULL,last_run_at bigint DEFAULT NULL,last_status varchar(16) NOT NULL DEFAULT 'pending',"
                    + "last_error varchar(500) DEFAULT NULL,created_time bigint NOT NULL,updated_time bigint NOT NULL,PRIMARY KEY(id),"
                    + "KEY idx_quality_task_due(enabled,running,next_run_at),KEY idx_quality_task_source(source_node_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS quality_probe_run ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,task_id bigint NOT NULL,status varchar(16) NOT NULL,source_node_id bigint NOT NULL,"
                    + "source_node_name varchar(120) NOT NULL,source_line varchar(160) DEFAULT NULL,target_host varchar(253) NOT NULL,resolved_address varchar(128) DEFAULT NULL,"
                    + "ip_family varchar(8) NOT NULL,protocol varchar(12) NOT NULL,dns_ms decimal(12,3) NOT NULL DEFAULT 0,tcp_avg_ms decimal(12,3) DEFAULT NULL,"
                    + "tls_avg_ms decimal(12,3) DEFAULT NULL,ttfb_avg_ms decimal(12,3) DEFAULT NULL,p50_ms decimal(12,3) DEFAULT NULL,"
                    + "p95_ms decimal(12,3) DEFAULT NULL,p99_ms decimal(12,3) DEFAULT NULL,jitter_ms decimal(12,3) NOT NULL DEFAULT 0,"
                    + "failure_rate decimal(7,3) NOT NULL DEFAULT 0,success_count int NOT NULL DEFAULT 0,sample_count int NOT NULL DEFAULT 0,"
                    + "http_status int DEFAULT NULL,error varchar(500) DEFAULT NULL,started_at bigint NOT NULL,finished_at bigint NOT NULL,PRIMARY KEY(id),"
                    + "KEY idx_quality_run_task(task_id,started_at),KEY idx_quality_run_source(source_node_id,started_at),KEY idx_quality_run_window(started_at)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS quality_probe_sample ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,run_id bigint NOT NULL,task_id bigint NOT NULL,sample_index int NOT NULL,"
                    + "success tinyint NOT NULL,tcp_ms decimal(12,3) DEFAULT NULL,tls_ms decimal(12,3) DEFAULT NULL,ttfb_ms decimal(12,3) DEFAULT NULL,"
                    + "total_ms decimal(12,3) DEFAULT NULL,http_status int DEFAULT NULL,error varchar(500) DEFAULT NULL,created_time bigint NOT NULL,"
                    + "PRIMARY KEY(id),KEY idx_quality_sample_run(run_id),KEY idx_quality_sample_task(task_id,created_time)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        } catch (DataAccessException e) {
            log.error("Legacy module storage initialization failed", e);
        }
    }

    private void ensureColumn(String table, String column, String definition) {
        SchemaSupport.ensureColumn(jdbcTemplate, table, column, definition);
    }
}
