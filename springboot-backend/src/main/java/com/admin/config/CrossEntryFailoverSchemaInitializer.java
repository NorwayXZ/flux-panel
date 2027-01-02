package com.admin.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;

@Slf4j
@Component
public class CrossEntryFailoverSchemaInitializer {
    private final JdbcTemplate jdbcTemplate;

    public CrossEntryFailoverSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initialize() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_failover_group ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT, user_id int NOT NULL, name varchar(100) NOT NULL, "
                    + "domain varchar(253) NOT NULL, zone_id varchar(64) NOT NULL, record_id varchar(64) NOT NULL, "
                    + "api_token varchar(2048) NOT NULL, record_type varchar(8) NOT NULL DEFAULT 'A', ttl int NOT NULL DEFAULT 60, "
                    + "probe_source_type varchar(16) NOT NULL DEFAULT 'panel', probe_source_id bigint DEFAULT NULL, "
                    + "probe_interval_ms int NOT NULL DEFAULT 2000, connect_timeout_ms int NOT NULL DEFAULT 1200, "
                    + "failure_threshold int NOT NULL DEFAULT 2, recovery_threshold int NOT NULL DEFAULT 3, "
                    + "cooldown_seconds int NOT NULL DEFAULT 30, auto_failback tinyint NOT NULL DEFAULT 0, enabled tinyint NOT NULL DEFAULT 1, "
                    + "expires_at bigint DEFAULT NULL, "
                    + "state varchar(24) NOT NULL DEFAULT 'unknown', active_member_id bigint DEFAULT NULL, active_since_at bigint DEFAULT NULL, "
                    + "last_error varchar(500) DEFAULT NULL, last_checked_at bigint DEFAULT NULL, last_switch_at bigint DEFAULT NULL, "
                    + "traffic_quota_enabled tinyint NOT NULL DEFAULT 0, traffic_quota_limit_bytes bigint NOT NULL DEFAULT 0, "
                    + "traffic_quota_reset_day tinyint NOT NULL DEFAULT 1, traffic_quota_used_bytes bigint NOT NULL DEFAULT 0, "
                    + "traffic_quota_period_start_at bigint DEFAULT NULL, traffic_quota_exhausted tinyint NOT NULL DEFAULT 0, "
                    + "traffic_quota_paused tinyint NOT NULL DEFAULT 0, traffic_quota_exhausted_at bigint DEFAULT NULL, "
                    + "traffic_quota_last_error varchar(500) DEFAULT NULL, created_time bigint NOT NULL, updated_time bigint NOT NULL, PRIMARY KEY (id), "
                    + "UNIQUE KEY uk_cross_entry_domain (domain, record_type), KEY idx_cross_entry_due (enabled, last_checked_at)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_failover_member ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT, group_id bigint NOT NULL, forward_id bigint NOT NULL, priority int NOT NULL, "
                    + "entry_node_id bigint NOT NULL, entry_host varchar(255) NOT NULL, entry_address varchar(128) NOT NULL, entry_port int NOT NULL, "
                    + "forward_name varchar(100) NOT NULL, node_name varchar(100) NOT NULL, status varchar(24) NOT NULL DEFAULT 'unknown', "
                    + "fail_count int NOT NULL DEFAULT 0, success_count int NOT NULL DEFAULT 0, latency_ms int DEFAULT NULL, "
                    + "last_error varchar(500) DEFAULT NULL, last_checked_at bigint DEFAULT NULL, last_healthy_at bigint DEFAULT NULL, "
                    + "last_failure_at bigint DEFAULT NULL, telemetry_ready tinyint NOT NULL DEFAULT 0, total_connections bigint NOT NULL DEFAULT 0, "
                    + "current_connections bigint NOT NULL DEFAULT 0, reported_total_connections bigint NOT NULL DEFAULT 0, "
                    + "telemetry_generation bigint NOT NULL DEFAULT 0, pending_probe_connections bigint NOT NULL DEFAULT 0, "
                    + "last_telemetry_at bigint DEFAULT NULL, activity_in_flow bigint NOT NULL DEFAULT 0, "
                    + "activity_out_flow bigint NOT NULL DEFAULT 0, last_in_flow_at bigint DEFAULT NULL, "
                    + "last_out_flow_at bigint DEFAULT NULL, last_activity_at bigint DEFAULT NULL, "
                    + "created_time bigint NOT NULL, updated_time bigint NOT NULL, PRIMARY KEY (id), "
                    + "UNIQUE KEY uk_cross_entry_member (group_id, forward_id), KEY idx_cross_entry_member_group (group_id, priority), "
                    + "KEY idx_cross_entry_activity (forward_id, entry_node_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            // Keep the quota columns independent from older optional migrations so old databases can upgrade safely.
            ensureColumn("cross_entry_failover_group", "traffic_quota_enabled", "tinyint NOT NULL DEFAULT 0");
            ensureColumn("cross_entry_failover_group", "traffic_quota_limit_bytes", "bigint NOT NULL DEFAULT 0");
            ensureColumn("cross_entry_failover_group", "traffic_quota_direction", "varchar(16) NOT NULL DEFAULT 'outbound'");
            ensureColumn("cross_entry_failover_group", "traffic_quota_reset_day", "tinyint NOT NULL DEFAULT 1");
            ensureColumn("cross_entry_failover_group", "traffic_quota_used_bytes", "bigint NOT NULL DEFAULT 0");
            ensureColumn("cross_entry_failover_group", "traffic_quota_period_start_at", "bigint DEFAULT NULL");
            ensureColumn("cross_entry_failover_group", "traffic_quota_exhausted", "tinyint NOT NULL DEFAULT 0");
            ensureColumn("cross_entry_failover_group", "traffic_quota_resume_enabled", "tinyint NOT NULL DEFAULT 1");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_quota_pause ("
                    + "group_id bigint NOT NULL,forward_id bigint NOT NULL,paused tinyint NOT NULL DEFAULT 0,"
                    + "PRIMARY KEY (group_id,forward_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            ensureColumn("cross_entry_failover_group", "traffic_quota_paused", "tinyint NOT NULL DEFAULT 0");
            ensureColumn("cross_entry_failover_group", "traffic_quota_exhausted_at", "bigint DEFAULT NULL");
            ensureColumn("cross_entry_failover_group", "traffic_quota_last_error", "varchar(500) DEFAULT NULL");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_failover_event ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT, group_id bigint NOT NULL, from_member_id bigint DEFAULT NULL, "
                    + "to_member_id bigint DEFAULT NULL, from_node_name varchar(100) DEFAULT NULL, to_node_name varchar(100) DEFAULT NULL, "
                    + "reason varchar(255) NOT NULL, status varchar(24) NOT NULL, "
                    + "detail varchar(500) DEFAULT NULL, created_time bigint NOT NULL, PRIMARY KEY (id), "
                    + "KEY idx_cross_entry_event_group (group_id, created_time)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            ensureColumn("cross_entry_failover_event", "from_node_name", "varchar(100) DEFAULT NULL AFTER to_member_id");
            ensureColumn("cross_entry_failover_event", "to_node_name", "varchar(100) DEFAULT NULL AFTER from_node_name");
            ensureColumn("cross_entry_failover_group", "dns_zone_id", "bigint DEFAULT NULL AFTER domain");
            ensureColumn("cross_entry_failover_group", "probe_source_type", "varchar(16) NOT NULL DEFAULT 'panel' AFTER ttl");
            ensureColumn("cross_entry_failover_group", "probe_source_id", "bigint DEFAULT NULL AFTER probe_source_type");
            ensureColumn("cross_entry_failover_group", "expires_at", "bigint DEFAULT NULL AFTER enabled");
            boolean activeSinceAdded = ensureColumn("cross_entry_failover_group", "active_since_at", "bigint DEFAULT NULL AFTER active_member_id");
            // Default stays failover so upgrading never changes existing DNS behaviour.
            ensureColumn("cross_entry_failover_group", "routing_mode", "varchar(24) NOT NULL DEFAULT 'failover' AFTER auto_failback");
            ensureColumn("cross_entry_failover_group", "quality_enabled", "tinyint NOT NULL DEFAULT 0 AFTER routing_mode");
            ensureColumn("cross_entry_failover_group", "quality_probe_source_type", "varchar(16) NOT NULL DEFAULT 'panel' AFTER quality_enabled");
            ensureColumn("cross_entry_failover_group", "quality_probe_source_id", "bigint DEFAULT NULL AFTER quality_probe_source_type");
            ensureColumn("cross_entry_failover_group", "quality_probe_count", "int NOT NULL DEFAULT 4 AFTER quality_probe_source_id");
            ensureColumn("cross_entry_failover_group", "quality_degrade_threshold_ms", "int NOT NULL DEFAULT 100 AFTER quality_probe_count");
            ensureColumn("cross_entry_failover_group", "quality_recover_threshold_ms", "int NOT NULL DEFAULT 60 AFTER quality_degrade_threshold_ms");
            ensureColumn("cross_entry_failover_group", "quality_degrade_factor", "decimal(8,2) NOT NULL DEFAULT 3.00 AFTER quality_recover_threshold_ms");
            ensureColumn("cross_entry_failover_group", "quality_recover_factor", "decimal(8,2) NOT NULL DEFAULT 1.80 AFTER quality_degrade_factor");
            ensureColumn("cross_entry_failover_group", "quality_degrade_samples", "int NOT NULL DEFAULT 3 AFTER quality_recover_factor");
            ensureColumn("cross_entry_failover_group", "quality_recover_samples", "int NOT NULL DEFAULT 3 AFTER quality_degrade_samples");
            ensureColumn("cross_entry_failover_group", "quality_loss_threshold_percent", "decimal(8,2) NOT NULL DEFAULT 30.00 AFTER quality_recover_samples");
            ensureColumn("cross_entry_failover_group", "quality_p95_threshold_ms", "int NOT NULL DEFAULT 100 AFTER quality_loss_threshold_percent");
            ensureColumn("cross_entry_failover_group", "quality_jitter_threshold_ms", "int NOT NULL DEFAULT 50 AFTER quality_p95_threshold_ms");
            ensureColumn("cross_entry_failover_group", "quality_fixed_target_enabled", "tinyint NOT NULL DEFAULT 0 AFTER quality_jitter_threshold_ms");
            ensureColumn("cross_entry_failover_group", "quality_fixed_target_ms", "int NOT NULL DEFAULT 20 AFTER quality_fixed_target_enabled");
            ensureColumn("cross_entry_failover_group", "quality_fixed_target_strict", "tinyint NOT NULL DEFAULT 1 AFTER quality_fixed_target_ms");
            ensureColumn("cross_entry_failover_group", "quality_flap_guard_enabled", "tinyint NOT NULL DEFAULT 1 AFTER quality_fixed_target_strict");
            ensureColumn("cross_entry_failover_group", "quality_flap_window_seconds", "int NOT NULL DEFAULT 900 AFTER quality_flap_guard_enabled");
            ensureColumn("cross_entry_failover_group", "quality_flap_threshold", "int NOT NULL DEFAULT 3 AFTER quality_flap_window_seconds");
            ensureColumn("cross_entry_failover_group", "quality_flap_suppress_seconds", "int NOT NULL DEFAULT 1800 AFTER quality_flap_threshold");
            ensureColumn("cross_entry_failover_group", "quality_penalty_enabled", "tinyint NOT NULL DEFAULT 1 AFTER quality_flap_suppress_seconds");
            ensureColumn("cross_entry_failover_group", "quality_penalty_reset_seconds", "int NOT NULL DEFAULT 86400 AFTER quality_penalty_enabled");
            ensureColumn("cross_entry_failover_group", "quality_penalty_observe_seconds", "int NOT NULL DEFAULT 900 AFTER quality_penalty_reset_seconds");
            ensureColumn("cross_entry_failover_group", "smart_selection_enabled", "tinyint NOT NULL DEFAULT 1 AFTER quality_penalty_observe_seconds");
            ensureColumn("cross_entry_failover_group", "tcp_latency_selection_enabled", "tinyint NOT NULL DEFAULT 0 AFTER smart_selection_enabled");
            ensureColumn("cross_entry_failover_group", "tcp_latency_switch_threshold_ms", "int NOT NULL DEFAULT 5 AFTER tcp_latency_selection_enabled");
            ensureColumn("cross_entry_failover_group", "tcp_primary_preference_tolerance_ms", "int NOT NULL DEFAULT 10 AFTER tcp_latency_switch_threshold_ms");
            ensureColumn("cross_entry_failover_group", "degraded_fallback_enabled", "tinyint NOT NULL DEFAULT 1 AFTER tcp_primary_preference_tolerance_ms");
            ensureColumn("cross_entry_failover_group", "same_fault_avoidance_enabled", "tinyint NOT NULL DEFAULT 1 AFTER degraded_fallback_enabled");
            ensureColumn("cross_entry_failover_group", "topology_avoidance_enabled", "tinyint NOT NULL DEFAULT 1 AFTER same_fault_avoidance_enabled");
            ensureColumn("cross_entry_failover_group", "min_residency_seconds", "int NOT NULL DEFAULT 300 AFTER topology_avoidance_enabled");
            ensureColumn("cross_entry_failover_group", "failback_gain_ms", "int NOT NULL DEFAULT 5 AFTER min_residency_seconds");
            ensureColumn("cross_entry_failover_group", "failback_gain_percent", "decimal(8,2) NOT NULL DEFAULT 15.00 AFTER failback_gain_ms");
            ensureColumn("cross_entry_failover_group", "preheat_enabled", "tinyint NOT NULL DEFAULT 1 AFTER failback_gain_percent");
            ensureColumn("cross_entry_failover_group", "preheat_backup_count", "int NOT NULL DEFAULT 3 AFTER preheat_enabled");
            ensureColumn("cross_entry_failover_group", "preheat_strict_isolation", "tinyint NOT NULL DEFAULT 1 AFTER preheat_backup_count");
            ensureColumn("cross_entry_failover_group", "post_switch_verify_enabled", "tinyint NOT NULL DEFAULT 1 AFTER preheat_strict_isolation");
            ensureColumn("cross_entry_failover_group", "post_switch_reject_suppress_seconds", "int NOT NULL DEFAULT 600 AFTER post_switch_verify_enabled");
            ensureColumn("cross_entry_failover_group", "dns_verify_enabled", "tinyint NOT NULL DEFAULT 1 AFTER post_switch_reject_suppress_seconds");
            ensureColumn("cross_entry_failover_group", "manual_control_mode", "varchar(16) NOT NULL DEFAULT 'auto' AFTER dns_verify_enabled");
            ensureColumn("cross_entry_failover_group", "locked_member_id", "bigint DEFAULT NULL AFTER manual_control_mode");
            ensureColumn("cross_entry_failover_group", "manual_lock_until", "bigint DEFAULT NULL AFTER locked_member_id");
            ensureColumn("cross_entry_failover_group", "quality_probe_status", "varchar(24) NOT NULL DEFAULT 'disabled' AFTER manual_lock_until");
            ensureColumn("cross_entry_failover_group", "quality_probe_error", "varchar(500) DEFAULT NULL AFTER quality_probe_status");
            ensureColumn("cross_entry_failover_group", "quality_probe_at", "bigint DEFAULT NULL AFTER quality_probe_error");
            ensureColumn("cross_entry_failover_member", "weight", "int NOT NULL DEFAULT 100 AFTER priority");
            ensureColumn("cross_entry_failover_member", "enabled", "tinyint NOT NULL DEFAULT 1 AFTER weight");
            ensureColumn("cross_entry_failover_member", "quality_latency_ms", "int DEFAULT NULL AFTER latency_ms");
            ensureColumn("cross_entry_failover_member", "quality_p95_ms", "int DEFAULT NULL AFTER quality_latency_ms");
            ensureColumn("cross_entry_failover_member", "quality_jitter_ms", "int DEFAULT NULL AFTER quality_p95_ms");
            ensureColumn("cross_entry_failover_member", "quality_loss_percent", "decimal(8,2) DEFAULT NULL AFTER quality_jitter_ms");
            ensureColumn("cross_entry_failover_member", "quality_baseline_ms", "int DEFAULT NULL AFTER quality_loss_percent");
            ensureColumn("cross_entry_failover_member", "quality_preheated", "tinyint NOT NULL DEFAULT 0 AFTER quality_baseline_ms");
            ensureColumn("cross_entry_failover_member", "quality_state", "varchar(24) NOT NULL DEFAULT 'unknown' AFTER quality_baseline_ms");
            ensureColumn("cross_entry_failover_member", "topology_signature", "varchar(500) DEFAULT NULL AFTER entry_address");
            ensureColumn("cross_entry_failover_member", "address_refresh_error", "varchar(500) DEFAULT NULL AFTER entry_address");
            ensureColumn("cross_entry_failover_member", "quality_bad_count", "int NOT NULL DEFAULT 0 AFTER quality_state");
            ensureColumn("cross_entry_failover_member", "quality_good_count", "int NOT NULL DEFAULT 0 AFTER quality_bad_count");
            ensureColumn("cross_entry_failover_member", "quality_flap_count", "int NOT NULL DEFAULT 0 AFTER quality_good_count");
            ensureColumn("cross_entry_failover_member", "quality_flap_window_started_at", "bigint DEFAULT NULL AFTER quality_flap_count");
            ensureColumn("cross_entry_failover_member", "quality_suppressed_until", "bigint DEFAULT NULL AFTER quality_flap_window_started_at");
            ensureColumn("cross_entry_failover_member", "quality_suppressed_reason", "varchar(255) DEFAULT NULL AFTER quality_suppressed_until");
            ensureColumn("cross_entry_failover_member", "quality_penalty_level", "int NOT NULL DEFAULT 0 AFTER quality_suppressed_reason");
            ensureColumn("cross_entry_failover_member", "quality_penalty_episode_count", "int NOT NULL DEFAULT 0 AFTER quality_penalty_level");
            ensureColumn("cross_entry_failover_member", "quality_penalty_window_started_at", "bigint DEFAULT NULL AFTER quality_penalty_episode_count");
            ensureColumn("cross_entry_failover_member", "quality_penalty_last_at", "bigint DEFAULT NULL AFTER quality_penalty_window_started_at");
            ensureColumn("cross_entry_failover_member", "quality_recovery_observe_until", "bigint DEFAULT NULL AFTER quality_penalty_last_at");
            ensureColumn("cross_entry_failover_member", "switch_rejected_until", "bigint DEFAULT NULL AFTER quality_recovery_observe_until");
            ensureColumn("cross_entry_failover_member", "switch_rejected_reason", "varchar(255) DEFAULT NULL AFTER switch_rejected_until");
            ensureColumn("cross_entry_failover_member", "switch_reject_count", "int NOT NULL DEFAULT 0 AFTER switch_rejected_reason");
            ensureColumn("cross_entry_failover_member", "quality_last_error", "varchar(500) DEFAULT NULL AFTER switch_reject_count");
            ensureColumn("cross_entry_failover_member", "quality_checked_at", "bigint DEFAULT NULL AFTER quality_last_error");
            ensureColumn("cross_entry_failover_member", "fault_episode_count", "int NOT NULL DEFAULT 0 AFTER quality_checked_at");
            ensureColumn("cross_entry_failover_member", "connect_fault_count", "int NOT NULL DEFAULT 0 AFTER fault_episode_count");
            ensureColumn("cross_entry_failover_member", "latency_fault_count", "int NOT NULL DEFAULT 0 AFTER connect_fault_count");
            ensureColumn("cross_entry_failover_member", "loss_fault_count", "int NOT NULL DEFAULT 0 AFTER latency_fault_count");
            ensureColumn("cross_entry_failover_member", "p95_fault_count", "int NOT NULL DEFAULT 0 AFTER loss_fault_count");
            ensureColumn("cross_entry_failover_member", "jitter_fault_count", "int NOT NULL DEFAULT 0 AFTER p95_fault_count");
            ensureColumn("cross_entry_failover_member", "flap_fault_count", "int NOT NULL DEFAULT 0 AFTER jitter_fault_count");
            ensureColumn("cross_entry_failover_member", "switch_trigger_count", "int NOT NULL DEFAULT 0 AFTER flap_fault_count");
            ensureColumn("cross_entry_failover_member", "last_fault_type", "varchar(32) DEFAULT NULL AFTER switch_trigger_count");
            ensureColumn("cross_entry_failover_member", "last_fault_reason", "varchar(255) DEFAULT NULL AFTER last_fault_type");
            ensureColumn("cross_entry_failover_member", "last_fault_at", "bigint DEFAULT NULL AFTER last_fault_reason");
            ensureColumn("cross_entry_failover_member", "telemetry_ready", "tinyint NOT NULL DEFAULT 0 AFTER last_failure_at");
            ensureColumn("cross_entry_failover_member", "total_connections", "bigint NOT NULL DEFAULT 0 AFTER telemetry_ready");
            ensureColumn("cross_entry_failover_member", "current_connections", "bigint NOT NULL DEFAULT 0 AFTER total_connections");
            ensureColumn("cross_entry_failover_member", "reported_total_connections", "bigint NOT NULL DEFAULT 0 AFTER current_connections");
            boolean generationAdded = ensureColumn("cross_entry_failover_member", "telemetry_generation",
                    "bigint NOT NULL DEFAULT 0 AFTER reported_total_connections");
            boolean probeTrackingAdded = ensureColumn("cross_entry_failover_member", "pending_probe_connections",
                    "bigint NOT NULL DEFAULT 0 AFTER telemetry_generation");
            ensureColumn("cross_entry_failover_member", "last_telemetry_at", "bigint DEFAULT NULL AFTER pending_probe_connections");
            ensureColumn("cross_entry_failover_member", "activity_in_flow", "bigint NOT NULL DEFAULT 0 AFTER last_telemetry_at");
            ensureColumn("cross_entry_failover_member", "activity_out_flow", "bigint NOT NULL DEFAULT 0 AFTER activity_in_flow");
            ensureColumn("cross_entry_failover_member", "last_in_flow_at", "bigint DEFAULT NULL AFTER activity_out_flow");
            ensureColumn("cross_entry_failover_member", "last_out_flow_at", "bigint DEFAULT NULL AFTER last_in_flow_at");
            ensureColumn("cross_entry_failover_member", "last_activity_at", "bigint DEFAULT NULL AFTER last_out_flow_at");
            if (generationAdded || probeTrackingAdded) {
                jdbcTemplate.update("UPDATE cross_entry_failover_member SET telemetry_ready=0,total_connections=0,"
                        + "current_connections=0,reported_total_connections=0,telemetry_generation=0,"
                        + "pending_probe_connections=0,last_telemetry_at=NULL");
            }
            ensureIndex("cross_entry_failover_member", "idx_cross_entry_activity", "forward_id,entry_node_id");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_member_daily_usage ("
                    + "group_id bigint NOT NULL,member_id bigint NOT NULL,usage_date date NOT NULL,active_millis bigint NOT NULL DEFAULT 0,"
                    + "traffic_active_millis bigint NOT NULL DEFAULT 0,updated_time bigint NOT NULL,"
                    + "PRIMARY KEY (group_id,member_id,usage_date),KEY idx_cross_entry_daily_usage (group_id,usage_date,active_millis)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            ensureColumn("cross_entry_member_daily_usage", "traffic_active_millis",
                    "bigint NOT NULL DEFAULT 0 AFTER active_millis");
            if (activeSinceAdded) {
                long now = System.currentTimeMillis();
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_since_at=? "
                                + "WHERE enabled=1 AND active_member_id IS NOT NULL AND active_since_at IS NULL",
                        now);
            }
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_dns_record ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,group_id bigint NOT NULL,member_id bigint NOT NULL,"
                    + "provider_record_id varchar(64) NOT NULL,content varchar(255) NOT NULL,created_time bigint NOT NULL,updated_time bigint NOT NULL,"
                    + "PRIMARY KEY (id),UNIQUE KEY uk_cross_entry_dns_member (group_id,member_id),"
                    + "UNIQUE KEY uk_cross_entry_dns_provider (provider_record_id),KEY idx_cross_entry_dns_group (group_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_dns_rollback_pending ("
                    + "group_id bigint NOT NULL,binding_ids text NOT NULL,drain_millis bigint NOT NULL,"
                    + "last_error varchar(500) DEFAULT NULL,attempts int NOT NULL DEFAULT 0,"
                    + "created_time bigint NOT NULL,updated_time bigint NOT NULL,PRIMARY KEY (group_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_switch_pending ("
                    + "group_id bigint NOT NULL,from_member_id bigint DEFAULT NULL,to_member_id bigint NOT NULL,"
                    + "from_address varchar(128) DEFAULT NULL,to_address varchar(128) NOT NULL,reason varchar(255) NOT NULL,"
                    + "phase varchar(24) NOT NULL DEFAULT 'applying',last_error varchar(500) DEFAULT NULL,"
                    + "attempts int NOT NULL DEFAULT 0,created_time bigint NOT NULL,updated_time bigint NOT NULL,"
                    + "PRIMARY KEY (group_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_pool_sync_state ("
                    + "group_id bigint NOT NULL,desired_signature text NOT NULL,last_verified_at bigint NOT NULL,"
                    + "PRIMARY KEY (group_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_pool_create_pending ("
                    + "group_id bigint NOT NULL,member_id bigint NOT NULL,content varchar(255) NOT NULL,"
                    + "tag varchar(128) NOT NULL,started_at bigint NOT NULL,PRIMARY KEY (group_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_managed_resource ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,group_id bigint NOT NULL,forward_id bigint NOT NULL,"
                    + "tunnel_id bigint NOT NULL,entry_node_id bigint NOT NULL,target_address varchar(255) NOT NULL,"
                    + "public_port int NOT NULL,port_mode varchar(16) NOT NULL DEFAULT 'auto',protocol_mode varchar(16) NOT NULL DEFAULT 'tcp',"
                    + "created_tunnel tinyint NOT NULL DEFAULT 0,created_time bigint NOT NULL,cleanup_state varchar(24) NOT NULL DEFAULT 'active',"
                    + "cleanup_attempts int NOT NULL DEFAULT 0,cleanup_last_error varchar(500) DEFAULT NULL,cleanup_last_at bigint DEFAULT NULL,"
                    + "PRIMARY KEY (id),UNIQUE KEY uk_cross_entry_managed_forward (group_id,forward_id),"
                    + "KEY idx_cross_entry_managed_group (group_id),KEY idx_cross_entry_managed_forward_id (forward_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_managed_cleanup ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,group_id bigint DEFAULT NULL,forward_id bigint DEFAULT NULL,"
                    + "tunnel_id bigint DEFAULT NULL,entry_node_id bigint DEFAULT NULL,target_address varchar(255) DEFAULT NULL,"
                    + "public_port int DEFAULT NULL,port_mode varchar(16) NOT NULL DEFAULT 'auto',protocol_mode varchar(16) NOT NULL DEFAULT 'tcp',"
                    + "created_tunnel tinyint NOT NULL DEFAULT 0,reason varchar(255) DEFAULT NULL,attempts int NOT NULL DEFAULT 0,"
                    + "last_error varchar(500) DEFAULT NULL,last_attempt_at bigint DEFAULT NULL,created_time bigint NOT NULL,"
                    + "PRIMARY KEY (id),KEY idx_cross_entry_cleanup_forward (forward_id),KEY idx_cross_entry_cleanup_attempt (last_attempt_at)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS cross_entry_failover_schedule ("
                    + "id bigint unsigned NOT NULL AUTO_INCREMENT,group_id bigint NOT NULL,days_mask int NOT NULL,"
                    + "start_minute int NOT NULL,end_minute int NOT NULL,preferred_forward_id bigint NOT NULL,"
                    + "enabled tinyint NOT NULL DEFAULT 1,created_time bigint NOT NULL,updated_time bigint NOT NULL,"
                    + "PRIMARY KEY (id),KEY idx_cross_entry_schedule_group (group_id,enabled),"
                    + "KEY idx_cross_entry_schedule_target (group_id,preferred_forward_id)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            ensureColumn("cross_entry_managed_resource", "port_mode",
                    "varchar(16) NOT NULL DEFAULT 'auto' AFTER public_port");
            ensureColumn("cross_entry_managed_resource", "protocol_mode",
                    "varchar(16) NOT NULL DEFAULT 'tcp' AFTER port_mode");
            ensureColumn("cross_entry_managed_resource", "cleanup_state",
                    "varchar(24) NOT NULL DEFAULT 'active' AFTER created_time");
            ensureColumn("cross_entry_managed_resource", "cleanup_attempts",
                    "int NOT NULL DEFAULT 0 AFTER cleanup_state");
            ensureColumn("cross_entry_managed_resource", "cleanup_last_error",
                    "varchar(500) DEFAULT NULL AFTER cleanup_attempts");
            ensureColumn("cross_entry_managed_resource", "cleanup_last_at",
                    "bigint DEFAULT NULL AFTER cleanup_last_error");
            normalizeFailbackToleranceDefaults();
            ensureColumn("cross_entry_failover_group", "availability_alert_signature", "varchar(255) DEFAULT NULL");
            ensureColumn("cross_entry_failover_group", "detached_active_address", "varchar(128) DEFAULT NULL");
            ensureColumn("cross_entry_failover_event", "from_forward_name", "varchar(100) DEFAULT NULL");
            ensureColumn("cross_entry_failover_event", "to_forward_name", "varchar(100) DEFAULT NULL");
            ensureColumn("cross_entry_failover_event", "from_entry_address", "varchar(128) DEFAULT NULL");
            ensureColumn("cross_entry_failover_event", "to_entry_address", "varchar(128) DEFAULT NULL");
            ensureColumn("cross_entry_failover_event", "from_entry_port", "int DEFAULT NULL");
            ensureColumn("cross_entry_failover_event", "to_entry_port", "int DEFAULT NULL");
        } catch (DataAccessException e) {
            log.error("Cross-entry failover storage initialization failed", e);
        }
    }

    private boolean ensureColumn(String table, String column, String definition) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name=? AND column_name=?",
                Integer.class, table, column);
        if (count == null || count == 0) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD COLUMN `" + column + "` " + definition);
            return true;
        }
        return false;
    }

    private void ensureIndex(String table, String index, String columns) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name=? AND index_name=?",
                Integer.class, table, index);
        if (count == null || count == 0) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD INDEX `" + index + "` (" + columns + ")");
        }
    }

    private void normalizeFailbackToleranceDefaults() {
        jdbcTemplate.update("UPDATE cross_entry_failover_group "
                + "SET failback_gain_ms=5,failback_gain_percent=15.00 "
                + "WHERE failback_gain_ms=10 AND failback_gain_percent=20.00");
    }
}
