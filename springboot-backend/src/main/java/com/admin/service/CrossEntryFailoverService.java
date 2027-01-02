package com.admin.service;

import com.admin.common.dto.CrossEntryFailoverSaveDto;
import com.admin.common.dto.CrossEntryFailoverScheduleDto;
import com.admin.common.dto.ForwardDto;
import com.admin.common.dto.PortLedgerEntryDto;
import com.admin.common.dto.GostDto;
import com.admin.common.dto.PortLedgerQueryDto;
import com.admin.common.dto.TunnelDto;
import com.admin.common.lang.R;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.AgentPortCheckUtil;
import com.admin.common.utils.AgentVersionUtil;
import com.admin.common.utils.CrossEntryFailoverPolicy;
import com.admin.common.utils.CrossEntryFailoverSchedule;
import com.admin.common.utils.CrossEntryQualityFlapGuard;
import com.admin.common.utils.CrossEntryQualityEvaluator;
import com.admin.common.utils.CrossEntryTopology;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.PortNamespaceUtil;
import com.admin.common.utils.IpLiteralUtil;
import com.admin.common.utils.WebSocketServer;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.core.Ordered;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Slf4j
@Service
public class CrossEntryFailoverService {
    private static final long TELEMETRY_LIVE_WINDOW_MS = 30_000L;
    private static final String CF_API = "https://api.cloudflare.com/client/v4";
    private static final int MAX_GROUPS_PER_TICK = 50;
    private static final String MIN_REMOTE_QUALITY_VERSION = "2.19.0";
    private static final ZoneId PANEL_ZONE = ZoneId.of("Asia/Shanghai");
    private static final long TRAFFIC_USAGE_MAX_SAMPLE_WINDOW_MS = 15_000L;
    private static final long ENTRY_DNS_REFRESH_MS = 60_000L;
    private static final long FAST_ENTRY_DNS_REFRESH_MS = 10_000L;
    private static final long CHECK_INITIAL_DELAY_MS = 15_000L;
    private static final long CHECK_INTERVAL_MS = 1_000L;
    private static final long QUALITY_SOURCE_BACKOFF_MS = 30_000L;
    private static final long RECENT_QUALITY_MAX_AGE_MS = 60_000L;
    static final long NODE_OFFLINE_GRACE_MS = 120_000L;
    static final long AVAILABILITY_ALERT_DEBOUNCE_MS = 60_000L;
    private static final long DNS_DRIFT_CHECK_MS = 300_000L;
    private static final long DNS_DRIFT_RETRY_MS = 30_000L;
    private static final String MIGRATION_PREPARE_CLEANUP_REASON = "入口迁移预部署资源";
    static final String DAILY_USAGE_SELECT_SQL = "SELECT member_id AS memberId,active_millis AS activeMillis,"
            + "traffic_active_millis AS trafficActiveMillis FROM cross_entry_member_daily_usage "
            + "WHERE group_id=? AND usage_date=?";

    private final JdbcTemplate jdbcTemplate;
    private final RestTemplate restTemplate;
    private final TelegramNotificationService telegramNotificationService;
    private final DnsProviderService dnsProviderService;
    private final SchedulingConflictService schedulingConflictService;
    private final ForwardService forwardService;
    private final TunnelService tunnelService;
    private final NodeService nodeService;
    private final PortLedgerService portLedgerService;
    private final CrossEntryManagedCleanupService managedCleanupService;
    private final ExecutorService probeExecutor = boundedExecutor(8, 64, "cross-entry-probe");
    private final ExecutorService groupExecutor = boundedExecutor(4, 100, "cross-entry-group");
    private final ExecutorService entryDnsExecutor = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "cross-entry-dns");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private final AtomicBoolean managedCleanupRunning = new AtomicBoolean(false);
    private final Map<Long, Object> groupLocks = new ConcurrentHashMap<>();
    @Resource private CrossEntryGroupMutationLocks mutationLocks;
    @Resource private AuthorizedEntrySourceMigrationService sourceMigrationService;
    @Resource private PlatformTransactionManager transactionManager;
    private final Set<Long> inFlightGroups = ConcurrentHashMap.newKeySet();
    private final Map<String, List<Long>> activityGroups = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastEntryDnsRefresh = new ConcurrentHashMap<>();
    private final Map<Long, Long> nodePublicIpUpdatedAt = new ConcurrentHashMap<>();
    private final Map<Long, Long> nodeOfflineSince = new ConcurrentHashMap<>();
    private final Map<Long, Long> qualitySourceBackoffUntil = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastDnsDriftCheck = new ConcurrentHashMap<>();
    private final Map<Long, DnsDriftState> dnsDriftStates = new ConcurrentHashMap<>();
    /** Failover ticks do not share Spring's single-threaded @Scheduled pool with the panel's other jobs. */
    private final ScheduledExecutorService checkScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "cross-entry-check");
        thread.setDaemon(true);
        return thread;
    });

    @Value("${jwt-secret}")
    private String encryptionSecret;

    public CrossEntryFailoverService(JdbcTemplate jdbcTemplate, RestTemplate restTemplate,
                                     TelegramNotificationService telegramNotificationService,
                                     DnsProviderService dnsProviderService,
                                     SchedulingConflictService schedulingConflictService,
                                     ForwardService forwardService,
                                     TunnelService tunnelService,
                                     NodeService nodeService,
                                     PortLedgerService portLedgerService,
                                     CrossEntryManagedCleanupService managedCleanupService) {
        this.jdbcTemplate = jdbcTemplate;
        this.restTemplate = restTemplate;
        this.telegramNotificationService = telegramNotificationService;
        this.dnsProviderService = dnsProviderService;
        this.schedulingConflictService = schedulingConflictService;
        this.forwardService = forwardService;
        this.tunnelService = tunnelService;
        this.nodeService = nodeService;
        this.portLedgerService = portLedgerService;
        this.managedCleanupService = managedCleanupService;
    }

    private static final class ManagedResourceDraft {
        private Long forwardId;
        private boolean deferCleanup;
        private boolean provisional;
        private final Long tunnelId;
        private final Long entryNodeId;
        private final boolean createdTunnel;
        private final String targetAddress;
        private final int publicPort;
        private final String portMode;
        private final String protocolMode;

        private ManagedResourceDraft(Long tunnelId, Long entryNodeId,
                                     boolean createdTunnel, String targetAddress, int publicPort,
                                     String portMode, String protocolMode) {
            this.tunnelId = tunnelId;
            this.entryNodeId = entryNodeId;
            this.createdTunnel = createdTunnel;
            this.targetAddress = targetAddress;
            this.publicPort = publicPort;
            this.portMode = portMode;
            this.protocolMode = protocolMode;
        }
    }

    public R listEligibleForwards() {
        return R.ok(jdbcTemplate.queryForList("SELECT f.id, f.name, f.in_port AS inPort, f.protocol_mode AS protocolMode, "
                + "f.status, t.in_node_id AS inNodeId, COALESCE(n.name, CONCAT('节点', t.in_node_id)) AS nodeName, "
                + "COALESCE(NULLIF(n.server_ip,''), n.ip, t.in_ip) AS entryHost, t.name AS tunnelName "
                + "FROM forward f JOIN tunnel t ON t.id=f.tunnel_id LEFT JOIN node n ON n.id=t.in_node_id "
                + "WHERE f.status=1 AND COALESCE(f.protocol_mode,'tcp') IN ('tcp','tcp_udp') "
                + "ORDER BY f.created_time DESC"));
    }

    public R listProbeSources() {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = jdbcTemplate.queryForList(
                "SELECT id,name,COALESCE(NULLIF(server_ip,''),ip) AS address,ip,server_ip AS serverIp,status,version "
                        + "FROM node ORDER BY status DESC,name,id");
        Map<Long, Map<String, Object>> ddnsBindings = loadNodeDdnsBindings(null);
        for (Map<String, Object> node : nodes) {
            attachNodeDdnsBinding(node, nullableLong(node.get("id")), ddnsBindings);
        }
        result.put("nodes", nodes);
        result.put("connectors", jdbcTemplate.queryForList(
                "SELECT id,name,platform,version,remote_ip AS remoteIp,last_seen AS lastSeen,status "
                        + "FROM internal_connector WHERE status=1 AND connector_role='service' ORDER BY last_seen DESC,name,id"));
        result.put("minimumRemoteVersion", MIN_REMOTE_QUALITY_VERSION);
        return R.ok(result);
    }

    public void notifyNodePublicIp(long nodeId, String recordName, String recordType, String ip) {
        if (nodeId <= 0) return;
        nodePublicIpUpdatedAt.put(nodeId, System.currentTimeMillis());
    }

    public void recordActivity(Long forwardId, Long reportingNodeId, Long reportedTotalConnections,
                               Long reportedCurrentConnections, Long reportedGeneration) {
        recordActivity(forwardId, reportingNodeId, reportedTotalConnections, reportedCurrentConnections,
                reportedGeneration, null, null);
    }

    public void recordActivity(Long forwardId, Long reportingNodeId, Long reportedTotalConnections,
                               Long reportedCurrentConnections, Long reportedGeneration,
                               Long inboundBytes, Long outboundBytes) {
        if (forwardId == null || reportingNodeId == null
                || reportedTotalConnections == null || reportedCurrentConnections == null) return;
        String routeKey = forwardId + ":" + reportingNodeId;
        List<Long> matches = activityGroups.computeIfAbsent(routeKey, ignored -> List.copyOf(jdbcTemplate.queryForList(
                "SELECT DISTINCT group_id FROM cross_entry_failover_member WHERE forward_id=? AND entry_node_id=?",
                Long.class, forwardId, reportingNodeId)));
        for (Long groupId : matches) {
            synchronized (groupLocks.computeIfAbsent(groupId, ignored -> new Object())) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT id,telemetry_ready AS telemetryReady,reported_total_connections AS reportedTotalConnections,"
                                + "telemetry_generation AS telemetryGeneration,pending_probe_connections AS pendingProbeConnections,"
                                + "last_telemetry_at AS lastTelemetryAt "
                                + "FROM cross_entry_failover_member WHERE group_id=? AND forward_id=? AND entry_node_id=? LIMIT 1",
                        groupId, forwardId, reportingNodeId);
                if (rows.isEmpty()) continue;
                Map<String, Object> state = rows.get(0);
                boolean baselineReady = bool(state.get("telemetryReady"));
                long previous = number(state.get("reportedTotalConnections")).longValue();
                long reported = Math.max(0L, reportedTotalConnections);
                long previousGeneration = number(state.get("telemetryGeneration")).longValue();
                long generation = Math.max(0L, reportedGeneration == null ? 0L : reportedGeneration);
                ConnectionCounterUpdate counter = connectionCounterUpdate(
                        previous, previousGeneration, reported, generation, baselineReady);
                if (!counter.accepted()) continue;
                long pendingProbes = number(state.get("pendingProbeConnections")).longValue();
                long consumedProbes = consumableProbeConnections(counter.delta(), pendingProbes, baselineReady);
                long businessDelta = businessConnectionDelta(counter.delta(), consumedProbes);
                long inbound = Math.max(0L, inboundBytes == null ? 0L : inboundBytes);
                long outbound = Math.max(0L, outboundBytes == null ? 0L : outboundBytes);
                long now = System.currentTimeMillis();
                // A returned byte confirms the path reached beyond the entry listener.
                if (outbound > 0) {
                    recordTrafficUsage(groupId, number(state.get("id")).longValue(),
                            trafficUsageWindowStart(nullableLong(state.get("lastTelemetryAt")), now), now);
                }
                jdbcTemplate.update("UPDATE cross_entry_failover_member SET telemetry_ready=1,"
                                + "total_connections=total_connections+?,current_connections=?,reported_total_connections=?,"
                                + "telemetry_generation=?,pending_probe_connections=GREATEST(pending_probe_connections-?,0),"
                                + "last_telemetry_at=?,activity_in_flow=activity_in_flow+?,activity_out_flow=activity_out_flow+?,"
                                + "last_in_flow_at=CASE WHEN ? > 0 THEN ? ELSE last_in_flow_at END,"
                                + "last_out_flow_at=CASE WHEN ? > 0 THEN ? ELSE last_out_flow_at END,"
                                + "last_activity_at=CASE WHEN ? > 0 OR ? > 0 THEN ? ELSE last_activity_at END,updated_time=? WHERE id=?",
                        businessDelta, Math.max(0L, reportedCurrentConnections), counter.baseline(), counter.generation(), consumedProbes,
                        now, inbound, outbound, inbound, now, outbound, now, inbound, outbound, now, now, state.get("id"));
                Map<String, Object> quotaState = prepareTrafficQuotaPeriod(groupId, now);
                enforceTrafficQuota(groupId, quotaState, inbound, outbound, now);
            }
        }
    }

    static long trafficQuotaUsageDelta(String direction, long inbound, long outbound) {
        long safeInbound = Math.max(0L, inbound);
        long safeOutbound = Math.max(0L, outbound);
        return switch (StringUtils.lowerCase(StringUtils.defaultIfBlank(direction, "outbound"), Locale.ROOT)) {
            case "inbound" -> safeInbound;
            case "total" -> safeInbound > Long.MAX_VALUE - safeOutbound
                    ? Long.MAX_VALUE : safeInbound + safeOutbound;
            default -> safeOutbound;
        };
    }

    /** Byte accounting is independent of TCP connection telemetry (including UDP reports). */
    public void recordTraffic(Long forwardId, Long reportingNodeId, long inbound, long outbound) {
        if (forwardId == null || reportingNodeId == null) return;
        List<Long> groups = jdbcTemplate.queryForList(
                "SELECT DISTINCT group_id FROM cross_entry_failover_member WHERE forward_id=? AND entry_node_id=?",
                Long.class, forwardId, reportingNodeId);
        for (Long groupId : groups) {
            synchronized (groupLocks.computeIfAbsent(groupId, ignored -> new Object())) {
                long now = System.currentTimeMillis();
                enforceTrafficQuota(groupId, prepareTrafficQuotaPeriod(groupId, now), inbound, outbound, now);
            }
        }
    }

    private void enforceTrafficQuota(long groupId, Map<String, Object> state,
                                     long inbound, long outbound, long now) {
        if (state == null || !bool(state.get("trafficQuotaEnabled")) || bool(state.get("trafficQuotaExhausted"))) return;
        long limit = number(state.get("trafficQuotaLimitBytes")).longValue();
        if (limit <= 0L) return;
        long delta = trafficQuotaUsageDelta(Objects.toString(state.get("trafficQuotaDirection"), "outbound"), inbound, outbound);
        if (delta <= 0L) return;
        long used = Math.max(0L, number(state.get("trafficQuotaUsedBytes")).longValue());
        long next = used >= limit || delta >= limit - used ? limit : used + delta;
        boolean exhausted = next >= limit;
        int updated = jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_used_bytes=?,"
                        + "traffic_quota_exhausted=?,traffic_quota_exhausted_at=CASE WHEN ? THEN ? ELSE traffic_quota_exhausted_at END,"
                        + "updated_time=? WHERE id=? AND traffic_quota_enabled=1 AND traffic_quota_exhausted=0",
                next, exhausted, exhausted, now, now, groupId);
        if (updated != 1 || !exhausted) return;

        String pauseError = pauseGroupForTrafficQuota(groupId, now);
        if (pauseError != null) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_last_error=?,updated_time=? WHERE id=?",
                    shorten("流量已到上限，但暂停转发失败：" + pauseError, 500), now, groupId);
        }
        addEvent(groupId, null, null, "容灾组流量达到限额", pauseError == null ? "success" : "warning",
                pauseError == null ? "已达到本周期流量上限，整组入口和对应转发已自动暂停"
                        : "已达到本周期流量上限，但部分底层转发暂停失败：" + pauseError);
    }

    private Map<String, Object> prepareTrafficQuotaPeriod(long groupId, long now) {
        Map<String, Object> state = loadQuotaGroup(groupId);
        if (state == null || !bool(state.get("trafficQuotaEnabled"))) return state;
        long periodStart = trafficQuotaPeriodStartAt(number(state.get("trafficQuotaResetDay")).intValue(), now);
        Long storedPeriod = nullableLong(state.get("trafficQuotaPeriodStartAt"));
        if (storedPeriod == null || storedPeriod != periodStart) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_used_bytes=0,traffic_quota_exhausted=0,"
                            + "traffic_quota_period_start_at=?,traffic_quota_exhausted_at=NULL,updated_time=? WHERE id=?",
                    periodStart, now, groupId);
            state = loadQuotaGroup(groupId);
        }
        if (bool(state.get("trafficQuotaPaused")) && !bool(state.get("trafficQuotaExhausted"))
                && quotaMayResume(state, now)) {
            restoreQuotaPausedGroup(groupId, now);
        }
        return loadQuotaGroup(groupId);
    }

    static boolean quotaMayResume(Map<String, Object> group, long now) {
        Object expires = group.get("expiresAt");
        Object resume = group.get("trafficQuotaResumeEnabled");
        return !Objects.equals(resume, false) && (!(resume instanceof Number) || ((Number) resume).intValue() != 0)
                && (expires == null || ((Number) expires).longValue() > now);
    }

    private String restoreQuotaPausedGroup(long groupId, long now) {
        Map<String, Object> state = loadQuotaGroup(groupId);
        if (state == null || !quotaMayResume(state, now)) return "链接已到期或被管理员停用";
        String error = resumeQuotaPausedForwards(groupId);
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_last_error=?,updated_time=? WHERE id=?",
                error == null ? null : shorten("恢复转发失败，将自动重试：" + error, 500), now, groupId);
        if (error == null) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_paused=0,enabled=1,updated_time=? WHERE id=?",
                    now, groupId);
        }
        return error;
    }

    static long trafficQuotaPeriodStartAt(int resetDay, long now) {
        int day = Math.max(1, Math.min(28, resetDay <= 0 ? 1 : resetDay));
        ZonedDateTime current = Instant.ofEpochMilli(now).atZone(PANEL_ZONE);
        LocalDate date = current.toLocalDate();
        if (date.getDayOfMonth() < day) date = date.minusMonths(1);
        return date.withDayOfMonth(day).atStartOfDay(PANEL_ZONE).toInstant().toEpochMilli();
    }

    private String pauseGroupForTrafficQuota(long groupId, long now) {
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_resume_enabled=enabled WHERE id=? AND traffic_quota_paused=0",
                groupId);
        // Only forwards that were running belong to this quota pause/resume operation.
        jdbcTemplate.update("INSERT IGNORE INTO cross_entry_quota_pause(group_id,forward_id) "
                + "SELECT m.group_id,m.forward_id FROM cross_entry_failover_member m JOIN forward f ON f.id=m.forward_id "
                + "WHERE m.group_id=? AND f.status=1", groupId);
        jdbcTemplate.update("UPDATE cross_entry_quota_pause p JOIN forward f ON f.id=p.forward_id "
                + "SET p.paused=0 WHERE p.group_id=? AND f.status=1", groupId);
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET enabled=0,traffic_quota_paused=1,updated_time=? WHERE id=?",
                now, groupId);
        List<Long> forwardIds = jdbcTemplate.queryForList(
                "SELECT forward_id FROM cross_entry_quota_pause WHERE group_id=? AND paused=0", Long.class, groupId);
        List<String> errors = new ArrayList<>();
        for (Long forwardId : forwardIds) {
            try {
                R result = forwardService.pauseManagedForward(forwardId);
                if (result.getCode() != 0) errors.add(result.getMsg());
                else jdbcTemplate.update("UPDATE cross_entry_quota_pause SET paused=1 WHERE group_id=? AND forward_id=?", groupId, forwardId);
            } catch (RuntimeException e) {
                errors.add(e.getMessage());
            }
        }
        return errors.isEmpty() ? null : String.join("；", errors);
    }

    private String resumeQuotaPausedForwards(long groupId) {
        jdbcTemplate.update("DELETE p FROM cross_entry_quota_pause p LEFT JOIN forward f ON f.id=p.forward_id "
                + "WHERE p.group_id=? AND f.id IS NULL", groupId);
        List<Long> forwardIds = jdbcTemplate.queryForList(
                "SELECT forward_id FROM cross_entry_quota_pause WHERE group_id=?", Long.class, groupId);
        if (forwardIds.isEmpty()) {
            Integer paused = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_member m "
                    + "JOIN forward f ON f.id=m.forward_id WHERE m.group_id=? AND f.status=0", Integer.class, groupId);
            if (paused != null && paused > 0) {
                return "没有可确认的额度暂停快照；请在转发管理中确认原有停用状态并恢复需要启用的线路";
            }
        }
        List<String> errors = new ArrayList<>();
        for (Long forwardId : forwardIds) {
            try {
                R result = forwardService.resumeManagedForward(forwardId);
                if (result.getCode() != 0) errors.add(result.getMsg());
                else jdbcTemplate.update("DELETE FROM cross_entry_quota_pause WHERE group_id=? AND forward_id=?", groupId, forwardId);
            } catch (RuntimeException e) {
                errors.add(e.getMessage());
            }
        }
        return errors.isEmpty() ? null : String.join("；", errors);
    }

    private Map<String, Object> loadQuotaGroup(long groupId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id,enabled,expires_at AS expiresAt,traffic_quota_resume_enabled AS trafficQuotaResumeEnabled,"
                        + "traffic_quota_enabled AS trafficQuotaEnabled,traffic_quota_limit_bytes AS trafficQuotaLimitBytes,"
                        + "traffic_quota_direction AS trafficQuotaDirection,traffic_quota_reset_day AS trafficQuotaResetDay,"
                        + "traffic_quota_used_bytes AS trafficQuotaUsedBytes,traffic_quota_period_start_at AS trafficQuotaPeriodStartAt,"
                        + "traffic_quota_exhausted AS trafficQuotaExhausted,traffic_quota_paused AS trafficQuotaPaused "
                        + "FROM cross_entry_failover_group WHERE id=?", groupId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static ConnectionCounterUpdate connectionCounterUpdate(long previous, long previousGeneration,
                                                            long reported, long generation,
                                                            boolean baselineReady) {
        if (!baselineReady) return new ConnectionCounterUpdate(0L, reported, generation, true);
        if (generation > 0L) {
            if (previousGeneration == 0L || generation > previousGeneration) {
                return new ConnectionCounterUpdate(0L, reported, generation, true);
            }
            if (generation < previousGeneration || reported < previous) {
                return new ConnectionCounterUpdate(0L, previous, previousGeneration, false);
            }
            return new ConnectionCounterUpdate(reported - previous, reported, generation, true);
        }
        if (previousGeneration > 0L) {
            return new ConnectionCounterUpdate(0L, previous, previousGeneration, false);
        }
        if (reported < previous) {
            return new ConnectionCounterUpdate(0L, previous, 0L, true);
        }
        return new ConnectionCounterUpdate(reported - previous, reported, 0L, true);
    }

    record ConnectionCounterUpdate(long delta, long baseline, long generation, boolean accepted) {
    }

    static long businessConnectionDelta(long rawConnections, long probeConnections) {
        return Math.max(0L, rawConnections - Math.max(0L, probeConnections));
    }

    static long consumableProbeConnections(long rawConnections, long pendingProbes, boolean baselineReady) {
        if (!baselineReady) return 0L;
        return Math.min(Math.max(0L, rawConnections), Math.max(0L, pendingProbes));
    }

    static int successfulProbeCount(int requested, int samples, boolean success, double lossPercent) {
        if (requested <= 0) return 0;
        if (samples > 0) return Math.min(requested, samples);
        double loss = Double.isFinite(lossPercent) ? Math.max(0.0, Math.min(100.0, lossPercent)) : 100.0;
        int inferred = requested - (int) Math.round(requested * loss / 100.0);
        if (success && inferred == 0) inferred = 1;
        return Math.max(0, Math.min(requested, inferred));
    }

    public R listGroups() {
        List<Map<String, Object>> groups = jdbcTemplate.queryForList(
                "SELECT g.id,g.name,g.domain,g.dns_zone_id AS dnsZoneId,g.zone_id AS zoneId,z.zone_name AS zoneName,g.record_id AS recordId,g.record_type AS recordType,g.ttl,"
                        + "COALESCE(g.probe_source_type,'panel') AS probeSourceType,g.probe_source_id AS probeSourceId,"
                        + "probe_interval_ms AS probeIntervalMs,connect_timeout_ms AS connectTimeoutMs,"
                        + "failure_threshold AS failureThreshold,recovery_threshold AS recoveryThreshold,"
                        + "cooldown_seconds AS cooldownSeconds,auto_failback AS autoFailback,expires_at AS expiresAt,routing_mode AS routingMode,enabled,state,active_member_id AS activeMemberId,"
                        + "quality_enabled AS qualityEnabled,quality_probe_source_type AS qualityProbeSourceType,quality_probe_source_id AS qualityProbeSourceId,"
                        + "quality_probe_count AS qualityProbeCount,quality_degrade_threshold_ms AS qualityDegradeThresholdMs,"
                        + "quality_recover_threshold_ms AS qualityRecoverThresholdMs,quality_degrade_factor AS qualityDegradeFactor,quality_recover_factor AS qualityRecoverFactor,"
                        + "quality_degrade_samples AS qualityDegradeSamples,quality_recover_samples AS qualityRecoverSamples,"
                        + "quality_loss_threshold_percent AS qualityLossThresholdPercent,quality_p95_threshold_ms AS qualityP95ThresholdMs,"
                        + "quality_jitter_threshold_ms AS qualityJitterThresholdMs,quality_fixed_target_enabled AS qualityFixedTargetEnabled,"
                        + "quality_fixed_target_ms AS qualityFixedTargetMs,quality_fixed_target_strict AS qualityFixedTargetStrict,"
                        + "quality_flap_guard_enabled AS qualityFlapGuardEnabled,quality_flap_window_seconds AS qualityFlapWindowSeconds,"
                        + "quality_flap_threshold AS qualityFlapThreshold,quality_flap_suppress_seconds AS qualityFlapSuppressSeconds,"
                        + "quality_penalty_enabled AS qualityPenaltyEnabled,quality_penalty_reset_seconds AS qualityPenaltyResetSeconds,"
                        + "quality_penalty_observe_seconds AS qualityPenaltyObserveSeconds,"
                        + "smart_selection_enabled AS smartSelectionEnabled,tcp_latency_selection_enabled AS tcpLatencySelectionEnabled,"
                        + "tcp_latency_switch_threshold_ms AS tcpLatencySwitchThresholdMs,"
                        + "tcp_primary_preference_tolerance_ms AS tcpPrimaryPreferenceToleranceMs,degraded_fallback_enabled AS degradedFallbackEnabled,"
                        + "same_fault_avoidance_enabled AS sameFaultAvoidanceEnabled,topology_avoidance_enabled AS topologyAvoidanceEnabled,"
                        + "min_residency_seconds AS minResidencySeconds,failback_gain_ms AS failbackGainMs,"
                        + "failback_gain_percent AS failbackGainPercent,preheat_enabled AS preheatEnabled,preheat_backup_count AS preheatBackupCount,"
                        + "preheat_strict_isolation AS preheatStrictIsolation,"
                        + "post_switch_verify_enabled AS postSwitchVerifyEnabled,post_switch_reject_suppress_seconds AS postSwitchRejectSuppressSeconds,"
                        + "dns_verify_enabled AS dnsVerifyEnabled,"
                        + "manual_control_mode AS manualControlMode,locked_member_id AS lockedMemberId,manual_lock_until AS manualLockUntil,"
                        + "quality_probe_status AS qualityProbeStatus,"
                        + "quality_probe_error AS qualityProbeError,quality_probe_at AS qualityProbeAt,"
                        + "traffic_quota_enabled AS trafficQuotaEnabled,traffic_quota_limit_bytes AS trafficQuotaLimitBytes,"
                        + "traffic_quota_direction AS trafficQuotaDirection,traffic_quota_reset_day AS trafficQuotaResetDay,"
                        + "traffic_quota_used_bytes AS trafficQuotaUsedBytes,traffic_quota_period_start_at AS trafficQuotaPeriodStartAt,"
                        + "traffic_quota_exhausted AS trafficQuotaExhausted,traffic_quota_paused AS trafficQuotaPaused,"
                        + "traffic_quota_exhausted_at AS trafficQuotaExhaustedAt,traffic_quota_last_error AS trafficQuotaLastError,"
                        + "CASE WHEN EXISTS (SELECT 1 FROM cross_entry_dns_rollback_pending p WHERE p.group_id=g.id) THEN 1 ELSE 0 END AS migrationPending,"
                        + "CASE WHEN EXISTS (SELECT 1 FROM cross_entry_switch_pending p WHERE p.group_id=g.id) THEN 1 ELSE 0 END AS switchPending,"
                        + "CASE WHEN EXISTS (SELECT 1 FROM cross_entry_pool_create_pending p WHERE p.group_id=g.id) THEN 1 ELSE 0 END AS poolCreatePending,"
                        + "(SELECT p.tag FROM cross_entry_pool_create_pending p WHERE p.group_id=g.id) AS poolCreateTag,"
                        + "last_error AS lastError,last_checked_at AS lastCheckedAt,last_switch_at AS lastSwitchAt,active_since_at AS activeSinceAt,g.created_time AS createdTime,"
                        + "CASE WHEN EXISTS (SELECT 1 FROM cross_entry_managed_resource mr WHERE mr.group_id=g.id AND mr.cleanup_state='active') "
                        + "THEN 'managed_forward' ELSE 'existing_forward' END AS creationMode,"
                        + "(SELECT mr.target_address FROM cross_entry_managed_resource mr WHERE mr.group_id=g.id AND mr.cleanup_state='active' LIMIT 1) AS managedTargetAddress,"
                        + "(SELECT mr.public_port FROM cross_entry_managed_resource mr WHERE mr.group_id=g.id AND mr.cleanup_state='active' LIMIT 1) AS managedPublicPort,"
                        + "(SELECT mr.port_mode FROM cross_entry_managed_resource mr WHERE mr.group_id=g.id AND mr.cleanup_state='active' LIMIT 1) AS managedPortMode,"
                        + "(SELECT mr.protocol_mode FROM cross_entry_managed_resource mr WHERE mr.group_id=g.id AND mr.cleanup_state='active' LIMIT 1) AS managedProtocolMode,"
                        + "CASE WHEN g.api_token IS NULL OR g.api_token='' THEN 0 ELSE 1 END AS apiTokenConfigured "
                        + "FROM cross_entry_failover_group g LEFT JOIN dns_zone z ON z.id=g.dns_zone_id ORDER BY g.created_time DESC");
        for (Map<String, Object> group : groups) {
            long id = number(group.get("id")).longValue();
            List<Map<String, Object>> members = loadMembers(id);
            applyTodayUsage(group, members, System.currentTimeMillis());
            group.put("members", members);
            group.put("schedules", loadSchedules(id));
            List<Map<String, Object>> latestSwitch = jdbcTemplate.queryForList(
                    "SELECT e.id,e.reason,e.status,e.detail,e.created_time AS createdTime,"
                            + "COALESCE(e.from_node_name,fm.node_name) AS fromNodeName,"
                            + "COALESCE(e.to_node_name,tm.node_name) AS toNodeName,"
                            + "COALESCE(e.from_forward_name,fm.forward_name) AS fromForwardName,COALESCE(e.from_entry_address,fm.entry_address) AS fromEntryAddress,COALESCE(e.from_entry_port,fm.entry_port) AS fromEntryPort,"
                            + "COALESCE(e.to_forward_name,tm.forward_name) AS toForwardName,COALESCE(e.to_entry_address,tm.entry_address) AS toEntryAddress,COALESCE(e.to_entry_port,tm.entry_port) AS toEntryPort "
                            + "FROM cross_entry_failover_event e "
                            + "LEFT JOIN cross_entry_failover_member fm ON fm.id=e.from_member_id "
                            + "LEFT JOIN cross_entry_failover_member tm ON tm.id=e.to_member_id "
                            + "WHERE e.group_id=? AND e.reason<>? ORDER BY e.created_time DESC,e.id DESC LIMIT 1",
                    id, "初始化主入口");
            group.put("lastSwitchEvent", latestSwitch.isEmpty() ? null : latestSwitch.get(0));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("groups", groups);
        result.put("summary", summary(groups));
        return R.ok(result);
    }

    @Transactional(rollbackFor = Exception.class)
    public R save(CrossEntryFailoverSaveDto dto) {
        synchronized (groupLocks.computeIfAbsent(dto.getId() == null ? 0L : dto.getId(), ignored -> new Object())) {
            return dto.getId() == null || mutationLocks == null
                    ? saveLocked(dto)
                    : mutationLocks.withLock(dto.getId(), () -> saveLocked(dto));
        }
    }

    private R saveLocked(CrossEntryFailoverSaveDto dto) {
        List<ManagedResourceDraft> createdManagedResources = new ArrayList<>();
        List<ManagedResourceDraft> removedManagedResources = new ArrayList<>();
        Long createdGroupId = null;
        AuthorizedEntrySourceMigrationService.Stage sourceStage = null;
        AtomicBoolean sourceDnsTouched = new AtomicBoolean(false);
        String saveStage = "validation";
        try {
            if (dto.getId() != null && hasPendingSourceDnsRollback(dto.getId())) {
                throw new IllegalStateException("该容灾组的 DNS 回退仍在重试，请等待恢复后再调整入口");
            }
            if (dto.getId() != null && hasPendingSwitch(dto.getId())) {
                throw new IllegalStateException("上次入口切换的 DNS 结果仍在核对，请等待确认后再修改配置");
            }
            if (dto.getId() != null && dnsProviderService != null && dnsProviderService.hasPendingPoolCreate(dto.getId())) {
                throw new IllegalStateException("多入口 DNS 创建结果仍在核对，请等待确认后再修改配置");
            }
            if (dto.getId() != null && !dto.isExpiresAtProvided()) {
                List<Long> existingExpiry = jdbcTemplate.queryForList(
                        "SELECT expires_at FROM cross_entry_failover_group WHERE id=?", Long.class, dto.getId());
                if (!existingExpiry.isEmpty()) dto.setExpiresAt(existingExpiry.get(0));
            }
            boolean existingManaged = dto.getId() != null && hasManagedResources(dto.getId());
            normalizeAndValidate(dto, existingManaged);
            if (isManagedCreate(dto)) {
                saveStage = "managed_members";
                prepareManagedMembers(dto, createdManagedResources);
            } else if (existingManaged) {
                saveStage = "managed_members";
                prepareManagedMemberEdit(dto, createdManagedResources, removedManagedResources);
            } else if (dto.getId() != null && "managed_forward".equals(dto.getCreationMode())) {
                throw new IllegalArgumentException("已有入口容灾组不能切换为托管落地模式，请新建托管组");
            }
            saveStage = "database_validation";
            Integer duplicate = dto.getId() == null
                    ? jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_group WHERE domain=? AND record_type=?",
                    Integer.class, dto.getDomain(), dto.getRecordType())
                    : jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_group WHERE domain=? AND record_type=? AND id<>?",
                    Integer.class, dto.getDomain(), dto.getRecordType(), dto.getId());
            if (duplicate != null && duplicate > 0) throw new IllegalArgumentException("该域名已配置跨入口容灾");
            saveStage = "forward_validation";
            List<Map<String, Object>> forwards = loadAndValidateForwards(dto.getMemberForwardIds(), dto.getRecordType());
            assertAuthorizedSourceChangeAllowed(dto, forwards);
            validateSchedules(dto, forwards);
            saveStage = "conflict_validation";
            schedulingConflictService.assertDnsRecordAvailable("cross_entry", dto.getId(), dto.getDomain(), dto.getRecordType());
            schedulingConflictService.assertForwardSetAvailable("cross_entry", dto.getId(), dto.getMemberForwardIds());
            schedulingConflictService.assertForwardBackedTunnelSetAvailable("cross_entry", dto.getId(), dto.getMemberForwardIds());
            long now = System.currentTimeMillis();
            boolean managedDns = dto.getDnsZoneId() != null;
            saveStage = "dns_configuration";
            DnsProviderService.ZoneAccess zoneAccess = managedDns ? dnsProviderService.loadZoneAccess(dto.getDnsZoneId()) : null;
            String encryptedToken = "";
            String providerZoneId = managedDns ? zoneAccess.providerZoneId() : StringUtils.trimToEmpty(dto.getZoneId());
            Long id = dto.getId();
            Long previousActiveForwardId = null;
            Long previousActiveMemberId = null;
            Long previousActiveSinceAt = null;
            boolean previousGroupEnabled = false;
            String previousActiveName = null;
            Long requestedLockedForwardId = null;
            String requestedRecordId = dto.getRecordId();
            Map<Long, Map<String, Object>> previousMemberFaultStats = new LinkedHashMap<>();
            if (id == null) {
                if (!managedDns) return saveFailureResponse("dns_configuration",
                        "请选择已在 DNS 与域名中登记的 Cloudflare Zone", dto, 0);
            } else {
                List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                        "SELECT g.api_token,g.domain,g.dns_zone_id,g.zone_id,g.record_type,g.record_id,g.active_member_id AS activeMemberId,"
                                + "g.active_since_at AS activeSinceAt,g.enabled AS groupEnabled,m.forward_id AS activeForwardId,m.node_name AS activeName "
                                + "FROM cross_entry_failover_group g LEFT JOIN cross_entry_failover_member m ON m.id=g.active_member_id WHERE g.id=?", id);
                if (existing.isEmpty()) return saveFailureResponse("database_validation",
                        "容灾组不存在", dto, 0);
                Map<String, Object> old = existing.get(0);
                jdbcTemplate.queryForList(
                        "SELECT id,enabled,forward_id AS forwardId FROM cross_entry_failover_member WHERE group_id=?", id)
                        .forEach(row -> previousMemberFaultStats.put(number(row.get("forwardId")).longValue(), row));
                previousActiveForwardId = nullableLong(old.get("activeForwardId"));
                previousActiveMemberId = nullableLong(old.get("activeMemberId"));
                previousActiveSinceAt = nullableLong(old.get("activeSinceAt"));
                previousGroupEnabled = bool(old.get("groupEnabled"));
                previousActiveName = Objects.toString(old.get("activeName"), null);
                if (!managedDns) {
                    Long oldZoneRef = nullableLong(old.get("dns_zone_id"));
                    if (oldZoneRef != null) {
                        dto.setDnsZoneId(oldZoneRef);
                        managedDns = true;
                        zoneAccess = dnsProviderService.loadZoneAccess(oldZoneRef);
                        providerZoneId = zoneAccess.providerZoneId();
                    } else {
                        encryptedToken = StringUtils.isBlank(dto.getApiToken())
                                ? Objects.toString(old.get("api_token"), "")
                                : crypto().encrypt(dto.getApiToken().trim());
                        providerZoneId = Objects.toString(old.get("zone_id"), "");
                    }
                }
                boolean recordIdentityChanged = !dto.getDomain().equalsIgnoreCase(Objects.toString(old.get("domain"), ""))
                        || !Objects.equals(dto.getDnsZoneId(), nullableLong(old.get("dns_zone_id")))
                        || !dto.getRecordType().equalsIgnoreCase(Objects.toString(old.get("record_type"), ""));
                requestedRecordId = recordIdentityChanged ? null : Objects.toString(old.get("record_id"), null);
                if ("lock".equals(dto.getManualControlMode())) {
                    List<Map<String, Object>> lockedRows = jdbcTemplate.queryForList(
                            "SELECT forward_id AS forwardId FROM cross_entry_failover_member WHERE group_id=? AND id=?",
                            id, dto.getLockedMemberId());
                    if (lockedRows.isEmpty()) throw new IllegalArgumentException("锁定入口不存在或已被移除");
                    requestedLockedForwardId = number(lockedRows.get(0).get("forwardId")).longValue();
                }
            }
            String recordId = StringUtils.defaultString(requestedRecordId);

            if (id != null && hasAuthorizedSourceDependents(id)) {
                Set<Long> requestedForwards = forwards.stream().map(row -> number(row.get("id")).longValue()).collect(Collectors.toSet());
                if (!previousMemberFaultStats.keySet().equals(requestedForwards)) {
                    saveStage = "authorized_members";
                    List<AuthorizedEntrySourceMigrationService.SourceNode> desired = forwards.stream()
                            .filter(row -> previousMemberFaultStats.get(number(row.get("id")).longValue()) == null
                                    || bool(previousMemberFaultStats.get(number(row.get("id")).longValue()).get("enabled")))
                            .map(row -> new AuthorizedEntrySourceMigrationService.SourceNode(
                                    number(row.get("inNodeId")).longValue(), number(row.get("tunnelId")).intValue(),
                                    Objects.toString(row.get("entryAddress")))).toList();
                    sourceStage = sourceMigrationService.prepare(id, desired, dto.getTtl());
                    registerMigrationRollback(sourceStage, sourceDnsTouched);
                }
            }

            saveStage = "database_write";
            if (id == null) {
                jdbcTemplate.update("INSERT INTO cross_entry_failover_group "
                                + "(user_id,name,domain,dns_zone_id,zone_id,record_id,api_token,record_type,ttl,probe_interval_ms,connect_timeout_ms,"
                                + "failure_threshold,recovery_threshold,cooldown_seconds,auto_failback,routing_mode,quality_enabled,quality_probe_source_type,"
                                + "quality_probe_source_id,quality_probe_count,quality_degrade_threshold_ms,quality_recover_threshold_ms,quality_degrade_factor,"
                                + "quality_recover_factor,quality_degrade_samples,quality_recover_samples,quality_loss_threshold_percent,"
                                + "quality_p95_threshold_ms,quality_jitter_threshold_ms,quality_fixed_target_enabled,"
                                + "quality_fixed_target_ms,quality_fixed_target_strict,quality_flap_guard_enabled,quality_flap_window_seconds,"
                                + "quality_flap_threshold,quality_flap_suppress_seconds,quality_penalty_enabled,quality_penalty_reset_seconds,"
                                + "quality_penalty_observe_seconds,smart_selection_enabled,tcp_latency_selection_enabled,"
                                + "tcp_latency_switch_threshold_ms,degraded_fallback_enabled,"
                                + "same_fault_avoidance_enabled,topology_avoidance_enabled,min_residency_seconds,failback_gain_ms,"
                                + "failback_gain_percent,preheat_enabled,preheat_backup_count,preheat_strict_isolation,post_switch_verify_enabled,"
                                + "post_switch_reject_suppress_seconds,dns_verify_enabled,"
                                + "manual_control_mode,locked_member_id,manual_lock_until,quality_probe_status,enabled,state,created_time,updated_time) "
                                + "VALUES ("
                                + "?,?,?,?,?,?,?,?,?,?,"
                                + "?,?,?,?,?,?,?,?,?,?,"
                                + "?,?,?,?,?,?,?,?,?,?,"
                                + "?,?,?,?,?,?,?,?,?,?,"
                                + "?,?,?,?,?,?,?,?,?,?,"
                                + "?,?,?,?,?,?,?,?,?,?,"
                                + "?,?"
                                + ")",
                        JwtUtil.getUserIdFromToken(), dto.getName().trim(), dto.getDomain(), dto.getDnsZoneId(), providerZoneId, recordId,
                        encryptedToken, dto.getRecordType(), dto.getTtl(), dto.getProbeIntervalMs(), dto.getConnectTimeoutMs(),
                        dto.getFailureThreshold(), dto.getRecoveryThreshold(), dto.getCooldownSeconds(), dto.getAutoFailback(), dto.getRoutingMode(),
                        dto.getQualityEnabled(), dto.getQualityProbeSourceType(), dto.getQualityProbeSourceId(), dto.getQualityProbeCount(),
                        dto.getQualityDegradeThresholdMs(), dto.getQualityRecoverThresholdMs(), dto.getQualityDegradeFactor(), dto.getQualityRecoverFactor(),
                        dto.getQualityDegradeSamples(), dto.getQualityRecoverSamples(), dto.getQualityLossThresholdPercent(),
                        dto.getQualityP95ThresholdMs(), dto.getQualityJitterThresholdMs(),
                        dto.getQualityFixedTargetEnabled(), dto.getQualityFixedTargetMs(), dto.getQualityFixedTargetStrict(),
                        dto.getQualityFlapGuardEnabled(), dto.getQualityFlapWindowSeconds(), dto.getQualityFlapThreshold(),
                        dto.getQualityFlapSuppressSeconds(), dto.getQualityPenaltyEnabled(), dto.getQualityPenaltyResetSeconds(),
                        dto.getQualityPenaltyObserveSeconds(), dto.getSmartSelectionEnabled(), dto.getTcpLatencySelectionEnabled(),
                        dto.getTcpLatencySwitchThresholdMs(), dto.getDegradedFallbackEnabled(),
                        dto.getSameFaultAvoidanceEnabled(), dto.getTopologyAvoidanceEnabled(), dto.getMinResidencySeconds(),
                        dto.getFailbackGainMs(), dto.getFailbackGainPercent(), dto.getPreheatEnabled(), dto.getPreheatBackupCount(),
                        dto.getPreheatStrictIsolation(), dto.getPostSwitchVerifyEnabled(), dto.getPostSwitchRejectSuppressSeconds(),
                        dto.getDnsVerifyEnabled(), dto.getManualControlMode(), dto.getLockedMemberId(), dto.getManualLockUntil(),
                        dto.getQualityEnabled() ? "pending" : "disabled", dto.getEnabled(), "unknown", now, now);
                id = jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                createdGroupId = id;
            } else {
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET name=?,domain=?,dns_zone_id=?,zone_id=?,record_id=?,api_token=?,record_type=?,ttl=?,"
                                + "probe_interval_ms=?,connect_timeout_ms=?,failure_threshold=?,recovery_threshold=?,cooldown_seconds=?,"
                                + "auto_failback=?,routing_mode=?,quality_enabled=?,quality_probe_source_type=?,quality_probe_source_id=?,"
                        + "quality_probe_count=?,quality_degrade_threshold_ms=?,quality_recover_threshold_ms=?,quality_degrade_factor=?,"
                                + "quality_recover_factor=?,quality_degrade_samples=?,quality_recover_samples=?,quality_loss_threshold_percent=?,"
                                + "quality_p95_threshold_ms=?,quality_jitter_threshold_ms=?,quality_fixed_target_enabled=?,quality_fixed_target_ms=?,quality_fixed_target_strict=?,"
                                + "quality_flap_guard_enabled=?,quality_flap_window_seconds=?,quality_flap_threshold=?,quality_flap_suppress_seconds=?,"
                                + "quality_penalty_enabled=?,quality_penalty_reset_seconds=?,quality_penalty_observe_seconds=?,"
                                + "smart_selection_enabled=?,tcp_latency_selection_enabled=?,tcp_latency_switch_threshold_ms=?,"
                                + "degraded_fallback_enabled=?,same_fault_avoidance_enabled=?,topology_avoidance_enabled=?,"
                                + "min_residency_seconds=?,failback_gain_ms=?,failback_gain_percent=?,preheat_enabled=?,preheat_backup_count=?,preheat_strict_isolation=?,"
                                + "post_switch_verify_enabled=?,post_switch_reject_suppress_seconds=?,dns_verify_enabled=?,manual_control_mode=?,locked_member_id=?,manual_lock_until=?,"
                                + "quality_probe_status=?,quality_probe_error=NULL,enabled=?,state='unknown',last_error=NULL,updated_time=? WHERE id=?",
                        dto.getName().trim(), dto.getDomain(), dto.getDnsZoneId(), providerZoneId, recordId, encryptedToken, dto.getRecordType(), dto.getTtl(),
                        dto.getProbeIntervalMs(), dto.getConnectTimeoutMs(), dto.getFailureThreshold(), dto.getRecoveryThreshold(),
                        dto.getCooldownSeconds(), dto.getAutoFailback(), dto.getRoutingMode(), dto.getQualityEnabled(), dto.getQualityProbeSourceType(),
                        dto.getQualityProbeSourceId(), dto.getQualityProbeCount(), dto.getQualityDegradeThresholdMs(), dto.getQualityRecoverThresholdMs(),
                        dto.getQualityDegradeFactor(), dto.getQualityRecoverFactor(), dto.getQualityDegradeSamples(), dto.getQualityRecoverSamples(),
                        dto.getQualityLossThresholdPercent(), dto.getQualityP95ThresholdMs(), dto.getQualityJitterThresholdMs(),
                        dto.getQualityFixedTargetEnabled(), dto.getQualityFixedTargetMs(), dto.getQualityFixedTargetStrict(),
                        dto.getQualityFlapGuardEnabled(), dto.getQualityFlapWindowSeconds(), dto.getQualityFlapThreshold(),
                        dto.getQualityFlapSuppressSeconds(), dto.getQualityPenaltyEnabled(), dto.getQualityPenaltyResetSeconds(),
                        dto.getQualityPenaltyObserveSeconds(), dto.getSmartSelectionEnabled(), dto.getTcpLatencySelectionEnabled(),
                        dto.getTcpLatencySwitchThresholdMs(), dto.getDegradedFallbackEnabled(),
                        dto.getSameFaultAvoidanceEnabled(), dto.getTopologyAvoidanceEnabled(), dto.getMinResidencySeconds(),
                        dto.getFailbackGainMs(), dto.getFailbackGainPercent(), dto.getPreheatEnabled(), dto.getPreheatBackupCount(),
                        dto.getPreheatStrictIsolation(), dto.getPostSwitchVerifyEnabled(), dto.getPostSwitchRejectSuppressSeconds(),
                        dto.getDnsVerifyEnabled(), dto.getManualControlMode(), dto.getLockedMemberId(), dto.getManualLockUntil(),
                        dto.getQualityEnabled() ? "pending" : "disabled", dto.getEnabled(), now, id);
                dnsProviderService.clearCrossEntryActiveRecords(dto.getDnsZoneId(), id);
                if (previousGroupEnabled) {
                    settleActiveUsage(id, previousActiveMemberId, previousActiveSinceAt, now);
                }
                snapshotEventEndpoints(id);
                String retained = forwards.stream().map(row -> "?").collect(Collectors.joining(","));
                List<Object> retainedArgs = new ArrayList<>();
                retainedArgs.add(id);
                forwards.forEach(row -> retainedArgs.add(row.get("id")));
                jdbcTemplate.update("DELETE FROM cross_entry_failover_member WHERE group_id=? AND forward_id NOT IN (" + retained + ")",
                        retainedArgs.toArray());
                jdbcTemplate.update("DELETE p FROM cross_entry_quota_pause p LEFT JOIN cross_entry_failover_member m "
                        + "ON m.group_id=p.group_id AND m.forward_id=p.forward_id WHERE p.group_id=? AND m.id IS NULL", id);
            }
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET expires_at=? WHERE id=?", dto.getExpiresAt(), id);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET probe_source_type=?,probe_source_id=?,"
                            + "tcp_primary_preference_tolerance_ms=?,quality_probe_status=? WHERE id=?",
                    dto.getProbeSourceType(), dto.getProbeSourceId(),
                    dto.getTcpPrimaryPreferenceToleranceMs(),
                    dto.getQualityEnabled() || dto.getTcpLatencySelectionEnabled() ? "pending" : "disabled", id);

            Long primaryMemberId = null;
            Long retainedActiveMemberId = null;
            Long retainedLockedMemberId = null;
            for (int priority = 0; priority < forwards.size(); priority++) {
                Map<String, Object> forward = forwards.get(priority);
                long forwardId = number(forward.get("id")).longValue();
                Map<String, Object> oldFaultStats = previousMemberFaultStats.get(forwardId);
                Long memberId;
                if (oldFaultStats != null) {
                    memberId = nullableLong(oldFaultStats.get("id"));
                    jdbcTemplate.update("UPDATE cross_entry_failover_member SET priority=?,weight=?,entry_host=?,entry_address=?,"
                                    + "topology_signature=?,entry_port=?,forward_name=?,node_name=?,updated_time=? WHERE id=? AND group_id=?",
                            priority, memberWeight(dto, priority), forward.get("entryHost"), forward.get("entryAddress"),
                            forward.get("topologySignature"), forward.get("inPort"), forward.get("name"), forward.get("nodeName"), now, memberId, id);
                } else {
                    jdbcTemplate.update("INSERT INTO cross_entry_failover_member "
                        + "(group_id,forward_id,priority,weight,enabled,entry_node_id,entry_host,entry_address,topology_signature,entry_port,forward_name,node_name,status,created_time,updated_time) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?, 'unknown',?,?)",
                        id, forwardId, priority, memberWeight(dto, priority), true,
                        number(forward.get("inNodeId")).longValue(), forward.get("entryHost"), forward.get("entryAddress"), forward.get("topologySignature"),
                        number(forward.get("inPort")).intValue(),
                        forward.get("name"), forward.get("nodeName"), now, now);
                    memberId = jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                }
                if (primaryMemberId == null && (oldFaultStats == null || bool(oldFaultStats.get("enabled")))) primaryMemberId = memberId;
                if (previousActiveForwardId != null && previousActiveForwardId == forwardId
                        && (oldFaultStats == null || bool(oldFaultStats.get("enabled")))) {
                    retainedActiveMemberId = memberId;
                }
                if (requestedLockedForwardId != null && requestedLockedForwardId == forwardId) {
                    retainedLockedMemberId = memberId;
                }
            }
            if (primaryMemberId == null) throw new IllegalArgumentException("至少保留一条启用入口");
            Long activeMemberId = "active_active".equals(dto.getRoutingMode())
                    ? primaryMemberId
                    : (retainedActiveMemberId == null ? primaryMemberId : retainedActiveMemberId);
            if ("lock".equals(dto.getManualControlMode()) && retainedLockedMemberId == null) {
                throw new IllegalArgumentException("锁定入口未包含在当前入口顺序中");
            }
            Long lockedMemberId = "lock".equals(dto.getManualControlMode()) ? retainedLockedMemberId : null;
            boolean configuredEntryChanged = previousActiveForwardId != null && retainedActiveMemberId == null;
            boolean resetActiveSince = dto.getId() == null || previousActiveMemberId != null;
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_member_id=?,locked_member_id=?,manual_lock_until=?,"
                            + "last_switch_at=CASE WHEN ? THEN ? ELSE last_switch_at END,"
                            + "active_since_at=CASE WHEN ? THEN ? ELSE active_since_at END WHERE id=?",
                    activeMemberId, lockedMemberId, "lock".equals(dto.getManualControlMode()) ? dto.getManualLockUntil() : null,
                    configuredEntryChanged, now, resetActiveSince, now, id);
            replaceSchedules(id, dto.getSchedules(), now);

            Map<String, Object> selectedEntry = loadMember(activeMemberId);
            if (sourceStage != null) sourceDnsTouched.set(true);
            if (managedDns) {
                dnsProviderService.releaseRecord(id);
                recordId = dnsProviderService.ensureManagedRecord(dto.getDnsZoneId(), requestedRecordId, dto.getDomain(), dto.getRecordType(),
                        Objects.toString(selectedEntry.get("entryAddress")), dto.getTtl(), id);
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET record_id=? WHERE id=?", recordId, id);
            } else {
                String token;
                try {
                    token = crypto().decryptString(encryptedToken);
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("Cloudflare Token 无法解密，请重新填写 Token");
                }
                recordId = discoverRecord(token, providerZoneId, requestedRecordId, dto.getDomain(), dto.getRecordType());
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET record_id=? WHERE id=?", recordId, id);
            }
            if (dto.getId() == null) {
                addEvent(id, null, activeMemberId, "初始化主入口", "success", "DNS 已指向 " + selectedEntry.get("entryAddress"));
            } else if (configuredEntryChanged) {
                addEvent(id, null, activeMemberId, "配置移除了当前入口", "success",
                        Objects.toString(previousActiveName, "原入口") + " -> " + selectedEntry.get("nodeName"));
            }
            Map<String, Object> savedGroup = loadGroup(id);
            if (!createdManagedResources.isEmpty()) {
                persistManagedResources(id, createdManagedResources);
            }
            saveStage = "dns_publish";
            if (dto.getEnabled() && !bool(savedGroup.get("trafficQuotaExhausted")) && "active_active".equals(dto.getRoutingMode())) {
                // The save transaction may have inserted the group or removed old
                // pool rows. Publish additional records only after it commits,
                // when the regular scheduler can see durable ownership state.
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET last_checked_at=NULL WHERE id=?", id);
            } else if (dto.getEnabled() && !bool(savedGroup.get("trafficQuotaExhausted"))) {
                updateCloudflareDns(savedGroup, selectedEntry);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            if (dto.getEnabled() && !bool(savedGroup.get("trafficQuotaExhausted")) && "active_active".equals(dto.getRoutingMode())) {
                result.put("message", "配置已保存，面板将检测入口并同步多入口 DNS");
            }
            if (sourceStage != null && !sourceStage.removedBindings().isEmpty()) {
                result.put("message", Objects.toString(result.get("message"), "容灾组已更新")
                        + "；旧入口将保留至 DNS 缓存退役窗口结束，随后自动清理客户隐藏转发");
            }
            if (!removedManagedResources.isEmpty()) {
                int cleanupFailed = cleanupRemovedManagedResources(id, removedManagedResources);
                if (cleanupFailed > 0) {
                    result.put("cleanupFailed", cleanupFailed);
                    result.put("message", "容灾组已更新，但有 " + cleanupFailed + " 个已移除入口的托管资源清理失败，节点恢复后请在转发管理中检查");
                }
            }
            if (sourceStage != null) sourceMigrationService.complete(sourceStage);
            for (ManagedResourceDraft resource : createdManagedResources) {
                if (resource.provisional) {
                    jdbcTemplate.update("DELETE FROM cross_entry_managed_cleanup WHERE group_id=? AND forward_id=? AND reason=?",
                            id, resource.forwardId, MIGRATION_PREPARE_CLEANUP_REASON);
                }
            }
            activityGroups.clear();
            return R.ok(result);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return handleSaveFailure(dto, createdManagedResources, createdGroupId, saveStage, e);
        } catch (RuntimeException e) {
            return handleSaveFailure(dto, createdManagedResources, createdGroupId, saveStage, e);
        }
    }

    private void registerMigrationRollback(AuthorizedEntrySourceMigrationService.Stage stage,
                                           AtomicBoolean dnsTouched) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            sourceMigrationService.abort(stage);
            throw new IllegalStateException("客户入口迁移必须在事务中保存");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }

            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) return;
                try {
                    if (dnsTouched.get()) {
                        try { restoreCommittedSourceDns(stage.groupId()); }
                        catch (RuntimeException dnsError) {
                            recordPendingSourceDnsRollback(stage, dnsError);
                            return;
                        }
                    }
                    sourceMigrationService.abort(stage);
                } catch (RuntimeException e) {
                    log.error("客户入口迁移回滚清理失败 groupId={}", stage.groupId(), e);
                }
            }
        });
    }

    private boolean hasPendingSourceDnsRollback(long groupId) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_dns_rollback_pending WHERE group_id=?",
                Integer.class, groupId);
        return count != null && count > 0;
    }

    private boolean hasPendingSwitch(long groupId) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_switch_pending WHERE group_id=?",
                Integer.class, groupId);
        return count != null && count > 0;
    }

    private void restoreCommittedSourceDns(long groupId) {
        Map<String, Object> group = loadGroup(groupId);
        Long expiresAt = nullableLong(group.get("expiresAt"));
        if (expiresAt != null && expiresAt <= System.currentTimeMillis()) {
            Long zoneId = nullableLong(group.get("dnsZoneId"));
            dnsProviderService.clearCrossEntryActiveRecords(zoneId, groupId);
            if (zoneId != null) dnsProviderService.deleteCrossEntryManagedRecords(groupId);
            else deleteLegacyCloudflareRecord(group);
            return;
        }
        if ("active_active".equals(group.get("routingMode"))) {
            syncActiveEntries(group, loadMembers(groupId), "客户入口迁移回滚");
        } else {
            Map<String, Object> original = loadMember(nullableLong(group.get("activeMemberId")));
            if (original == null) throw new IllegalStateException("原承载入口不存在，无法恢复 DNS");
            updateCloudflareDns(group, original);
        }
    }

    private void recordPendingSourceDnsRollback(AuthorizedEntrySourceMigrationService.Stage stage, RuntimeException error) {
        long now = System.currentTimeMillis();
        String detail = shorten("客户入口 DNS 回退失败：" + error.getMessage(), 500);
        jdbcTemplate.update("INSERT INTO cross_entry_dns_rollback_pending "
                        + "(group_id,binding_ids,drain_millis,last_error,created_time,updated_time) VALUES (?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE binding_ids=VALUES(binding_ids),drain_millis=VALUES(drain_millis),"
                        + "last_error=VALUES(last_error),updated_time=VALUES(updated_time)",
                stage.groupId(), JSON.toJSONString(stage.createdBindings()),
                Math.max(300_000L, stage.drainUntil() - now), detail, now, now);
        sourceMigrationService.preserveCreatedBindings(stage);
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='degraded',last_error=?,updated_time=? WHERE id=?",
                detail, now, stage.groupId());
        log.error("客户入口 DNS 回退失败，保留新入口并继续重试 groupId={}", stage.groupId(), error);
    }

    private R handleSaveFailure(CrossEntryFailoverSaveDto dto,
                                List<ManagedResourceDraft> createdManagedResources,
                                Long createdGroupId,
                                String stage,
                                RuntimeException error) {
        if (dto.getId() != null && sourceMigrationService != null) {
            for (ManagedResourceDraft resource : createdManagedResources) {
                resource.deferCleanup = resource.provisional
                        || sourceMigrationService.hasBindingsOnNode(dto.getId(), resource.entryNodeId);
            }
        }
        int cleanupFailed = cleanupManagedResources(createdManagedResources);
        if (cleanupFailed > 0) {
            try {
                managedCleanupService.enqueue(createdManagedResources.stream()
                                .filter(resource -> !resource.provisional)
                                .map(resource -> new CrossEntryManagedCleanupService.Item(
                                        dto.getId(), resource.forwardId, resource.tunnelId, resource.entryNodeId,
                                        resource.targetAddress, resource.publicPort, resource.portMode,
                                        resource.protocolMode, resource.createdTunnel))
                                .collect(Collectors.toList()),
                        "保存失败后的托管资源清理重试");
            } catch (RuntimeException enqueueError) {
                log.error("托管资源清理任务入队失败 groupId={}", dto.getId(), enqueueError);
            }
        }
        if (dto.getId() == null && isManagedCreate(dto)) {
            if (createdGroupId != null) {
                jdbcTemplate.update("DELETE FROM cross_entry_managed_resource WHERE group_id=?", createdGroupId);
                jdbcTemplate.update("DELETE FROM cross_entry_failover_event WHERE group_id=?", createdGroupId);
                jdbcTemplate.update("DELETE FROM cross_entry_failover_member WHERE group_id=?", createdGroupId);
                jdbcTemplate.update("DELETE FROM cross_entry_failover_group WHERE id=?", createdGroupId);
            }
            return saveFailureResponse(stage,
                    StringUtils.defaultIfBlank(error.getMessage(), "托管入口容灾创建失败"), dto, cleanupFailed);
        }
        TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        return saveFailureResponse(stage,
                StringUtils.defaultIfBlank(error.getMessage(), "入口容灾保存失败"), dto, cleanupFailed);
    }

    private R saveFailureResponse(String stage, String message, CrossEntryFailoverSaveDto dto, int cleanupFailed) {
        String reason = StringUtils.defaultIfBlank(message, "入口容灾保存失败");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("operation", "cross_entry_failover_save");
        details.put("stage", stage);
        details.put("stageLabel", saveStageLabel(stage));
        details.put("reason", reason);
        details.put("fieldErrors", saveFieldErrors(stage, reason));
        if (cleanupFailed > 0) details.put("cleanupFailed", cleanupFailed);
        R response = R.err(reason);
        response.setData(details);
        return response;
    }

    static Map<String, String> saveFieldErrors(String stage, String reason) {
        Map<String, String> errors = new LinkedHashMap<>();
        String message = StringUtils.defaultString(reason);
        if (message.contains("业务域名") || message.contains("域名格式") || message.contains("域名已配置")) {
            errors.put("domain", message);
        }
        if (message.contains("Zone") || message.contains("DNS") || message.contains("Cloudflare") || message.contains("记录")) {
            errors.put("dnsZoneId", message);
        }
        if (message.contains("已有转发") || message.contains("候选转发")
                || (message.contains("转发") && "forward_validation".equals(stage))) {
            errors.put("memberForwardIds", message);
        }
        if (message.contains("入口节点")
                || (message.contains("节点") && ("managed_members".equals(stage) || message.contains("公共端口")))) {
            errors.put("managedEntryNodeIds", message);
        }
        if (message.contains("落地")) errors.put("managedTargetAddress", message);
        if (message.contains("公共端口") || message.contains("端口范围") || message.contains("端口模式")) {
            errors.put("managedPublicPort", message);
        }
        if (message.contains("连通性探测")) errors.put("probeSourceId", message);
        if (message.contains("质量探测")) errors.put("qualityProbeSourceId", message);
        if (message.contains("锁定入口")) errors.put("lockedMemberId", message);
        if (message.contains("到期时间") || message.contains("永久使用")) errors.put("expiresAt", message);
        if (errors.isEmpty() && "managed_members".equals(stage)) {
            errors.put("managedEntryNodeIds", message);
        }
        return errors;
    }

    private static String saveStageLabel(String stage) {
        return switch (stage) {
            case "managed_members" -> "准备入口节点与托管转发";
            case "database_validation" -> "检查容灾组与数据库记录";
            case "forward_validation" -> "检查候选转发";
            case "authorized_members" -> "部署客户隐藏入口";
            case "conflict_validation" -> "检查调度冲突";
            case "dns_configuration" -> "读取 DNS 配置";
            case "database_write" -> "写入容灾配置";
            case "dns_publish" -> "发布 DNS 记录";
            default -> "校验表单参数";
        };
    }

    @Transactional
    public R delete(Long id) {
        if (!exists(id)) return R.err("容灾组不存在");
        if (hasPendingSourceDnsRollback(id)) return R.err("客户入口 DNS 回退仍在重试，请恢复后再删除容灾组");
        if (hasPendingSwitch(id)) return R.err("入口切换的 DNS 结果仍在核对，请等待确认后再删除容灾组");
        if (dnsProviderService != null && dnsProviderService.hasPendingPoolCreate(id)) return R.err("多入口 DNS 创建结果仍在核对，请等待确认后再删除容灾组");
        if (hasAuthorizedSourceDependents(id)) return R.err("该容灾组仍有客户入口授权，请先撤销授权后再删除，避免客户链路中断");
        List<Map<String, Object>> managedResources = jdbcTemplate.queryForList(
                "SELECT forward_id AS forwardId,tunnel_id AS tunnelId,created_tunnel AS createdTunnel,"
                        + "port_mode AS portMode,protocol_mode AS protocolMode "
                        + "FROM cross_entry_managed_resource WHERE group_id=?", id);
        Map<String, Object> group = loadGroup(id);
        dnsProviderService.clearCrossEntryActiveRecords(nullableLong(group.get("dnsZoneId")), id);
        if (nullableLong(group.get("dnsZoneId")) != null) {
            dnsProviderService.deleteCrossEntryManagedRecords(id);
        } else {
            deleteLegacyCloudflareRecord(group);
        }
        jdbcTemplate.update("DELETE FROM cross_entry_failover_event WHERE group_id=?", id);
        jdbcTemplate.update("DELETE FROM cross_entry_failover_schedule WHERE group_id=?", id);
        jdbcTemplate.update("DELETE FROM cross_entry_failover_member WHERE group_id=?", id);
        jdbcTemplate.update("DELETE FROM cross_entry_failover_group WHERE id=?", id);
        jdbcTemplate.update("DELETE FROM cross_entry_quota_pause WHERE group_id=?", id);
        jdbcTemplate.update("UPDATE authorized_entry_template SET status=0,updated_time=? WHERE source_group_id=?", System.currentTimeMillis(), id);
        int cleanupFailed = cleanupPersistedManagedResources(id, managedResources);
        activityGroups.clear();
        if (cleanupFailed > 0) {
            return R.ok(Map.of("cleanupFailed", cleanupFailed,
                    "message", "容灾组已删除，但有 " + cleanupFailed + " 个托管资源清理失败，节点恢复后请在转发管理中检查"));
        }
        return R.ok();
    }

    /**
     * Removes members that use a deleted node or forward. Their DNS records become stale and are released on the
     * next sync; a group left without members is deleted together with its DNS records.
     */
    public int detachNodeResources(Long nodeId, Collection<Long> forwardIds) {
        List<Object> arguments = new ArrayList<>();
        arguments.add(nodeId);
        arguments.addAll(forwardIds);
        String predicate = "(entry_node_id=?" + (forwardIds.isEmpty() ? "" : " OR forward_id IN ("
                + String.join(",", Collections.nCopies(forwardIds.size(), "?")) + ")") + ")";
        List<Long> groupIds = jdbcTemplate.queryForList(
                "SELECT DISTINCT group_id FROM cross_entry_failover_member WHERE " + predicate, Long.class, arguments.toArray());
        int removed = 0;
        for (Long groupId : groupIds) {
            synchronized (groupLocks.computeIfAbsent(groupId, ignored -> new Object())) {
                Integer count = mutationLocks == null ? detachGroupMembers(groupId, predicate, arguments)
                        : mutationLocks.withLock(groupId, () -> detachGroupMembers(groupId, predicate, arguments));
                removed += count == null ? 0 : count;
            }
        }
        activityGroups.clear();
        return removed;
    }

    private int detachGroupMembers(Long groupId, String predicate, List<Object> arguments) {
        List<Object> scoped = new ArrayList<>(arguments);
        scoped.add(0, groupId);
        List<Long> memberIds = jdbcTemplate.queryForList(
                "SELECT id FROM cross_entry_failover_member WHERE group_id=? AND " + predicate, Long.class, scoped.toArray());
        Integer total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_member WHERE group_id=?", Integer.class, groupId);
        if (memberIds.isEmpty()) return 0;
        if (total != null && total <= memberIds.size()) {
            try {
                if (delete(groupId).getCode() == 0) return memberIds.size();
            } catch (RuntimeException e) {
                log.warn("Cross-entry group {} could not be deleted with its node: {}", groupId, e.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        String removedIds = memberIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        // The DNS record still points here; keep it so the next probe can move the record off the deleted entry.
        List<String> removedActiveAddress = jdbcTemplate.queryForList("SELECT m.entry_address FROM cross_entry_failover_member m "
                + "JOIN cross_entry_failover_group g ON g.active_member_id=m.id WHERE g.id=? AND m.id IN (" + removedIds + ")",
                String.class, groupId);
        jdbcTemplate.update("DELETE FROM cross_entry_failover_member WHERE group_id=? AND " + predicate, scoped.toArray());
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET manual_control_mode='auto',locked_member_id=NULL,manual_lock_until=NULL,"
                + "updated_time=? WHERE id=? AND locked_member_id IN (" + removedIds + ")", now, groupId);
        if (!removedActiveAddress.isEmpty()) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET manual_control_mode='auto' WHERE id=? AND manual_control_mode='pause'", groupId);
        }
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_member_id=NULL,state='unknown',detached_active_address=?,updated_time=? "
                + "WHERE id=? AND active_member_id IN (" + removedIds + ")",
                removedActiveAddress.isEmpty() ? null : removedActiveAddress.get(0), now, groupId);
        addEvent(groupId, null, null, "node_deleted", "pending", "关联节点已删除，已移除 " + memberIds.size() + " 条入口线路，等待重新检测");
        return memberIds.size();
    }

    private void deleteLegacyCloudflareRecord(Map<String, Object> group) {
        String recordId = StringUtils.trimToNull(Objects.toString(group.get("recordId"), null));
        String zoneId = StringUtils.trimToNull(Objects.toString(group.get("zoneId"), null));
        if (recordId == null || zoneId == null) return;
        String token = crypto().decryptString(Objects.toString(group.get("apiToken"), ""));
        try {
            ResponseEntity<String> response = restTemplate.exchange(
                    CF_API + "/zones/" + zoneId + "/dns_records/" + recordId,
                    HttpMethod.DELETE, new HttpEntity<>(cloudflareHeaders(token)), String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            if (json == null || !json.getBooleanValue("success")) {
                throw new IllegalStateException(cloudflareError(json));
            }
        } catch (RestClientException e) {
            throw new IllegalStateException("删除旧版入口容灾 DNS 记录失败，请确认 Cloudflare Token 和网络");
        }
    }

    public R checkNow(Long id) {
        if (!exists(id)) return R.err("容灾组不存在");
        if (hasPendingSourceDnsRollback(id)) return R.err("客户入口 DNS 回退仍在重试，暂不能手动切换线路");
        try {
            Object lock = groupLocks.computeIfAbsent(id, ignored -> new Object());
            synchronized (lock) {
                Map<String, Object> group = loadGroup(id);
                if (!bool(group.get("enabled")) && hasPendingSwitch(id)) {
                    if (mutationLocks == null) reconcilePendingSwitch(group);
                    else mutationLocks.withLock(id, () -> reconcilePendingSwitch(group));
                    return listGroups();
                }
            }
            probeGroup(id, true);
            return listGroups();
        } catch (RuntimeException e) {
            return R.err("检测失败：" + e.getMessage());
        }
    }

    public R resolvePendingPoolCreate(Long id, String expectedTag, boolean confirmed) {
        if (id == null) return R.err("请指定容灾组");
        if (!confirmed || StringUtils.isBlank(expectedTag)) return R.err("请先核对 Cloudflare 中的操作标签并确认");
        Object lock = groupLocks.computeIfAbsent(id, ignored -> new Object());
        synchronized (lock) {
            try {
                Map<String, Object> group = loadGroup(id);
                if (bool(group.get("enabled"))) return R.err("请先关闭该组自动调度，再核对 DNS 创建结果");
                boolean recovered = dnsProviderService.resolvePendingPoolCreate(nullableLong(group.get("dnsZoneId")),
                        Objects.toString(group.get("domain")), Objects.toString(group.get("recordType")), id, expectedTag, true);
                addEvent(id, null, null, "管理员核对多入口 DNS", "success",
                        recovered ? "已按操作标签恢复记录归属" : "未找到操作标签，管理员确认后解除待核对状态");
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET last_checked_at=NULL,last_error=NULL,updated_time=? WHERE id=?",
                        System.currentTimeMillis(), id);
                return listGroups();
            } catch (RuntimeException e) {
                return R.err("核对失败：" + e.getMessage());
            }
        }
    }

    public R setGroupEnabled(Long groupId, boolean enabled) {
        if (groupId == null) return R.err("请指定容灾组");
        if (enabled && hasPendingSourceDnsRollback(groupId)) return R.err("客户入口 DNS 回退仍在重试，暂不能开启自动调度");
        Object lock = groupLocks.computeIfAbsent(groupId, ignored -> new Object());
        synchronized (lock) {
            if (enabled && hasPendingSwitch(groupId)) return R.err("入口切换的 DNS 结果仍在核对，请先手动检测完成核对");
            if (enabled && dnsProviderService != null && dnsProviderService.hasPendingPoolCreate(groupId)) return R.err("多入口 DNS 创建结果仍在核对，请先手动检测完成核对");
            Map<String, Object> group;
            try {
                group = loadGroup(groupId);
            } catch (IllegalArgumentException e) {
                return R.err("容灾组不存在");
            }
            long now = System.currentTimeMillis();
            if (expireGroupIfDue(group, now)) return R.err("链接已到期，续期后才能重新启用容灾组");
            if (!enabled && bool(group.get("trafficQuotaPaused"))) {
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_resume_enabled=0,enabled=0,updated_time=? WHERE id=?", now, groupId);
                return listGroups();
            }
            if (bool(group.get("enabled")) == enabled) return listGroups();
            if (enabled && bool(group.get("trafficQuotaExhausted"))) {
                return R.err("该容灾链接已达到本周期流量限额，请先重置流量");
            }
            if (!enabled) {
                settleActiveUsage(groupId, nullableLong(group.get("activeMemberId")), nullableLong(group.get("activeSinceAt")), now);
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET enabled=0,state='unknown',last_error=NULL,active_since_at=NULL,updated_time=? WHERE id=?",
                        now, groupId);
                addEvent(groupId, nullableLong(group.get("activeMemberId")), null, "管理员关闭容灾组", "success",
                        "已暂停该组全部入口的探测、自动切换和 DNS 调度；既有转发与连接未被删除或强制断开");
            } else {
                if (bool(group.get("trafficQuotaPaused"))) {
                    jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_resume_enabled=1 WHERE id=?", groupId);
                    String resumeError = restoreQuotaPausedGroup(groupId, now);
                    if (resumeError != null) return R.err(resumeError);
                }
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET enabled=1,state='unknown',last_error=NULL,active_since_at=?,updated_time=? WHERE id=?",
                        now, now, groupId);
                addEvent(groupId, null, nullableLong(group.get("activeMemberId")), "管理员开启容灾组", "success",
                        "将立即重新探测所有启用入口，并按现有规则恢复调度");
                probeGroup(groupId, true);
            }
            return listGroups();
        }
    }

    public R setMemberEnabled(Long groupId, Long memberId, boolean enabled) {
        if (groupId == null || memberId == null) return R.err("请指定容灾组和入口线路");
        Object lock = groupLocks.computeIfAbsent(groupId, ignored -> new Object());
        synchronized (lock) {
            return mutationLocks == null
                    ? setMemberEnabledLocked(groupId, memberId, enabled)
                    : mutationLocks.withLock(groupId, () -> setMemberEnabledLocked(groupId, memberId, enabled));
        }
    }

    private R setMemberEnabledLocked(Long groupId, Long memberId, boolean enabled) {
        if (hasPendingSourceDnsRollback(groupId)) return R.err("客户入口 DNS 回退仍在重试，请恢复后再调整入口线路");
        if (hasPendingSwitch(groupId)) return R.err("入口切换的 DNS 结果仍在核对，请等待确认后再调整入口线路");
        if (dnsProviderService != null && dnsProviderService.hasPendingPoolCreate(groupId)) return R.err("多入口 DNS 创建结果仍在核对，请等待确认后再调整入口线路");
        Map<String, Object> group;
        try {
            group = loadGroup(groupId);
        } catch (IllegalArgumentException e) {
            return R.err("容灾组不存在");
        }
        long now = System.currentTimeMillis();
        if (expireGroupIfDue(group, now)) return R.err("链接已到期，续期后才能调整入口线路");
        List<Map<String, Object>> members = loadMembers(groupId);
        Map<String, Object> member = memberById(members, memberId);
        if (member == null) return R.err("入口线路不属于该容灾组");
        boolean currentlyEnabled = bool(member.get("enabled"));
        if (currentlyEnabled == enabled) return listGroups();
        boolean active = Objects.equals(memberId, nullableLong(group.get("activeMemberId")));
        boolean activeActive = "active_active".equals(Objects.toString(group.get("routingMode"), "failover"));
        boolean groupEnabled = bool(group.get("enabled"));
        if (!enabled) {
            long remaining = members.stream()
                    .filter(candidate -> !Objects.equals(memberId, nullableLong(candidate.get("id"))))
                    .filter(candidate -> bool(candidate.get("enabled")))
                    .count();
            if (remaining == 0) return R.err("至少保留一条启用入口，不能停用最后一条线路");
            if (active && "lock".equals(Objects.toString(group.get("manualControlMode"), "auto"))
                    && Objects.equals(memberId, nullableLong(group.get("lockedMemberId")))) {
                return R.err("当前线路正被手动锁定，请先解除锁定后再停用");
            }
            if (active && !activeActive) {
                boolean healthyBackup = members.stream()
                        .filter(candidate -> !Objects.equals(memberId, nullableLong(candidate.get("id"))))
                        .anyMatch(candidate -> bool(candidate.get("enabled")) && "healthy".equals(candidate.get("status")));
                if (!healthyBackup) {
                    return R.err("当前承载入口没有健康备用线路，不能停用，避免链接立即断网");
                }
            }
            AuthorizedEntrySourceMigrationService.Stage stage;
            try { stage = prepareMemberMigration(groupId, memberId, false, number(group.get("ttl")).intValue()); }
            catch (RuntimeException e) { return R.err("客户隐藏入口同步失败：" + e.getMessage()); }
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET enabled=0,updated_time=? WHERE id=? AND group_id=?",
                    now, memberId, groupId);
            if (stage != null) {
                try { sourceMigrationService.completeInNewTransaction(stage); }
                catch (RuntimeException e) {
                    jdbcTemplate.update("UPDATE cross_entry_failover_member SET enabled=1,updated_time=? WHERE id=? AND group_id=?",
                            System.currentTimeMillis(), memberId, groupId);
                    sourceMigrationService.abort(stage);
                    return R.err("客户旧入口退役配置失败，已恢复原线路：" + e.getMessage());
                }
            }
            addEvent(groupId, memberId, active ? null : nullableLong(group.get("activeMemberId")), "管理员停用入口", "success",
                    "该线路已从探测、自动切换和 DNS 调度中摘除");
            if (groupEnabled && (active || activeActive)) {
                probeGroup(groupId, true);
                Map<String, Object> refreshed = loadGroup(groupId);
                if (!activeActive && Objects.equals(memberId, nullableLong(refreshed.get("activeMemberId")))) {
                    jdbcTemplate.update("UPDATE cross_entry_failover_member SET enabled=1,updated_time=? WHERE id=? AND group_id=?",
                            System.currentTimeMillis(), memberId, groupId);
                    if (stage != null) sourceMigrationService.abort(stage);
                    return R.err("停用当前入口后未能切换到备用线路，已自动恢复该入口启用状态："
                            + StringUtils.defaultIfBlank(Objects.toString(refreshed.get("lastError"), ""), "请检查备用线路"));
                }
            }
        } else {
            AuthorizedEntrySourceMigrationService.Stage stage;
            try { stage = prepareMemberMigration(groupId, memberId, true, number(group.get("ttl")).intValue()); }
            catch (RuntimeException e) { return R.err("客户隐藏入口预部署失败：" + e.getMessage()); }
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET enabled=1,status='unknown',fail_count=0,success_count=0,"
                            + "last_error=NULL,last_checked_at=NULL,updated_time=? WHERE id=? AND group_id=?",
                    now, memberId, groupId);
            if (stage != null) {
                try { sourceMigrationService.completeInNewTransaction(stage); }
                catch (RuntimeException e) {
                    jdbcTemplate.update("UPDATE cross_entry_failover_member SET enabled=0,updated_time=? WHERE id=? AND group_id=?",
                            System.currentTimeMillis(), memberId, groupId);
                    sourceMigrationService.abort(stage);
                    return R.err("客户新入口激活失败，已恢复原线路：" + e.getMessage());
                }
            }
            addEvent(groupId, nullableLong(group.get("activeMemberId")), memberId, "管理员启用入口", "success",
                    "该线路将重新探测，健康后参与自动切换和 DNS 调度");
            if (groupEnabled) probeGroup(groupId, true);
        }
        return listGroups();
    }

    public R setTrafficQuota(Long groupId, boolean enabled, String direction,
                             long limitBytes, int resetDay) {
        if (groupId == null) return R.err("请指定容灾组");
        String normalizedDirection = StringUtils.lowerCase(StringUtils.defaultIfBlank(direction, "outbound"), Locale.ROOT);
        if (!Set.of("inbound", "outbound", "total").contains(normalizedDirection)) return R.err("流量统计方向不正确");
        if (enabled && limitBytes <= 0L) return R.err("流量限额必须大于 0");
        if (resetDay < 1 || resetDay > 28) return R.err("每月重置日期必须为 1 到 28 号");
        Object lock = groupLocks.computeIfAbsent(groupId, ignored -> new Object());
        synchronized (lock) {
            Map<String, Object> group = loadQuotaGroup(groupId);
            if (group == null) return R.err("容灾组不存在");
            if (!enabled && bool(group.get("trafficQuotaPaused")) && quotaMayResume(group, System.currentTimeMillis())) {
                String resumeError = restoreQuotaPausedGroup(groupId, System.currentTimeMillis());
                if (resumeError != null) return R.err("恢复流量限额暂停的转发失败：" + resumeError);
            }
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_enabled=?,traffic_quota_limit_bytes=?,"
                            + "traffic_quota_direction=?,traffic_quota_reset_day=?,traffic_quota_exhausted=CASE WHEN ? THEN traffic_quota_exhausted ELSE 0 END,"
                            + "traffic_quota_last_error=NULL,updated_time=? WHERE id=?",
                    enabled, Math.max(0L, limitBytes), normalizedDirection, resetDay,
                    enabled, System.currentTimeMillis(), groupId);
            return listGroups();
        }
    }

    public R resetTrafficQuota(Long groupId) {
        if (groupId == null) return R.err("请指定容灾组");
        Object lock = groupLocks.computeIfAbsent(groupId, ignored -> new Object());
        synchronized (lock) {
            Map<String, Object> group = loadQuotaGroup(groupId);
            if (group == null) return R.err("容灾组不存在");
            long now = System.currentTimeMillis();
            if (nullableLong(group.get("expiresAt")) != null && nullableLong(group.get("expiresAt")) <= now) {
                return R.err("链接已到期，请先续期再重置流量");
            }
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_used_bytes=0,traffic_quota_exhausted=0,"
                            + "traffic_quota_period_start_at=?,traffic_quota_exhausted_at=NULL,"
                            + "traffic_quota_last_error=NULL,updated_time=? WHERE id=?",
                    trafficQuotaPeriodStartAt(number(group.get("trafficQuotaResetDay")).intValue(), now), now, groupId);
            if (bool(group.get("trafficQuotaPaused")) && quotaMayResume(group, now)) {
                String resumeError = restoreQuotaPausedGroup(groupId, now);
                if (resumeError != null) return R.err("流量已重置，恢复转发失败，将自动重试：" + resumeError);
            }
            if (!hasPendingSourceDnsRollback(groupId) && bool(loadGroup(groupId).get("enabled"))) probeGroup(groupId, true);
            return listGroups();
        }
    }

    public R listEvents(Long id) {
        return R.ok(jdbcTemplate.queryForList("SELECT e.id,e.reason,e.status,e.detail,e.created_time AS createdTime,"
                + "COALESCE(e.from_node_name,fm.node_name) AS fromNodeName,COALESCE(e.to_node_name,tm.node_name) AS toNodeName,"
                + "COALESCE(e.from_forward_name,fm.forward_name) AS fromForwardName,COALESCE(e.from_entry_address,fm.entry_address) AS fromEntryAddress,COALESCE(e.from_entry_port,fm.entry_port) AS fromEntryPort,"
                + "COALESCE(e.to_forward_name,tm.forward_name) AS toForwardName,COALESCE(e.to_entry_address,tm.entry_address) AS toEntryAddress,COALESCE(e.to_entry_port,tm.entry_port) AS toEntryPort FROM cross_entry_failover_event e "
                + "LEFT JOIN cross_entry_failover_member fm ON fm.id=e.from_member_id "
                + "LEFT JOIN cross_entry_failover_member tm ON tm.id=e.to_member_id "
                + "WHERE e.group_id=? ORDER BY e.created_time DESC LIMIT 100", id));
    }

    @PostConstruct
    void startCheckScheduler() {
        checkScheduler.scheduleWithFixedDelay(() -> {
            try {
                scheduledCheck();
            } catch (RuntimeException e) {
                log.warn("Cross-entry scheduler tick failed: {}", e.getMessage());
            }
        }, CHECK_INITIAL_DELAY_MS, CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public void scheduledCheck() {
        if (!checking.compareAndSet(false, true)) return;
        try {
            long now = System.currentTimeMillis();
            expireDueGroups(now);
            List<Map<String, Object>> dueGroups = jdbcTemplate.queryForList(
                    "SELECT id FROM cross_entry_failover_group WHERE enabled=1 "
                        + "AND (expires_at IS NULL OR expires_at > ?) "
                        + "AND NOT EXISTS (SELECT 1 FROM cross_entry_dns_rollback_pending p WHERE p.group_id=cross_entry_failover_group.id) "
                        + "AND (last_checked_at IS NULL OR last_checked_at + probe_interval_ms <= ?) "
                            + "ORDER BY COALESCE(last_checked_at,0) ASC LIMIT " + MAX_GROUPS_PER_TICK, now, now);
            for (Map<String, Object> row : dueGroups) {
                long groupId = number(row.get("id")).longValue();
                if (!inFlightGroups.add(groupId)) continue;
                groupExecutor.execute(() -> {
                    try {
                        probeGroup(groupId, false);
                    } catch (RuntimeException e) {
                        log.warn("Cross-entry probe failed for group {}: {}", groupId, e.getMessage());
                    } finally {
                        inFlightGroups.remove(groupId);
                    }
                });
            }
        } catch (DataAccessException e) {
            log.debug("Cross-entry failover scheduler waiting for schema: {}", e.getMessage());
        } finally {
            checking.set(false);
        }
    }

    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void retrySourceDnsRollbacks() {
        try {
            List<Map<String, Object>> pending = jdbcTemplate.queryForList(
                    "SELECT group_id AS groupId,binding_ids AS bindingIds,drain_millis AS drainMillis "
                            + "FROM cross_entry_dns_rollback_pending ORDER BY updated_time,group_id LIMIT 20");
            for (Map<String, Object> row : pending) {
                long groupId = number(row.get("groupId")).longValue();
                synchronized (groupLocks.computeIfAbsent(groupId, ignored -> new Object())) {
                    mutationLocks.withLock(groupId, () -> {
                        try {
                            restoreCommittedSourceDns(groupId);
                            List<Long> bindingIds = JSON.parseArray(Objects.toString(row.get("bindingIds"), "[]"), Long.class);
                            sourceMigrationService.retirePreservedBindings(bindingIds == null ? List.of() : bindingIds,
                                    Math.max(300_000L, number(row.get("drainMillis")).longValue()));
                            jdbcTemplate.update("DELETE FROM cross_entry_dns_rollback_pending WHERE group_id=?", groupId);
                            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='unknown',last_error=NULL,updated_time=? "
                                            + "WHERE id=? AND last_error LIKE '客户入口 DNS 回退失败：%'",
                                    System.currentTimeMillis(), groupId);
                            activityGroups.clear();
                        } catch (RuntimeException e) {
                            String detail = shorten("客户入口 DNS 回退失败：" + e.getMessage(), 500);
                            jdbcTemplate.update("UPDATE cross_entry_dns_rollback_pending SET attempts=attempts+1,"
                                            + "last_error=?,updated_time=? WHERE group_id=?",
                                    detail, System.currentTimeMillis(), groupId);
                            log.warn("客户入口 DNS 回退重试失败 groupId={}: {}", groupId, e.getMessage());
                        }
                        return null;
                    });
                }
            }
        } catch (DataAccessException e) {
            log.debug("客户入口 DNS 回退等待数据库：{}", e.getMessage());
        }
    }

    @Scheduled(initialDelay = 30000, fixedDelay = 60000)
    public void scheduledTrafficQuotaReset() {
        try {
            long now = System.currentTimeMillis();
            List<Long> groupIds = jdbcTemplate.queryForList(
                    "SELECT id FROM cross_entry_failover_group WHERE traffic_quota_enabled=1 OR traffic_quota_paused=1",
                    Long.class);
            for (Long groupId : groupIds) {
                Object lock = groupLocks.computeIfAbsent(groupId, ignored -> new Object());
                synchronized (lock) {
                    try {
                        Map<String, Object> state = prepareTrafficQuotaPeriod(groupId, now);
                        if (state == null) continue;
                        if (bool(state.get("trafficQuotaExhausted"))
                                || (bool(state.get("trafficQuotaPaused")) && !quotaMayResume(state, now))) {
                            String error = pauseGroupForTrafficQuota(groupId, now);
                            jdbcTemplate.update("UPDATE cross_entry_failover_group SET traffic_quota_last_error=? WHERE id=?",
                                    error == null ? null : shorten(error, 500), groupId);
                        } else if (!bool(state.get("trafficQuotaEnabled")) && bool(state.get("trafficQuotaPaused")) && quotaMayResume(state, now)) {
                            restoreQuotaPausedGroup(groupId, now);
                        }
                    } catch (RuntimeException e) {
                        log.warn("Traffic quota reconciliation failed for {}: {}", groupId, e.getMessage());
                    }
                }
            }
        } catch (DataAccessException e) {
            log.debug("Traffic quota scheduler waiting for schema: {}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("Traffic quota reset failed: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelay = 30000, fixedDelay = 30000)
    public void scheduledManagedResourceCleanup() {
        if (!managedCleanupRunning.compareAndSet(false, true)) return;
        try {
            List<Map<String, Object>> pending = jdbcTemplate.queryForList(
                    "SELECT mr.group_id AS groupId,mr.forward_id AS forwardId,mr.tunnel_id AS tunnelId,"
                            + "mr.entry_node_id AS entryNodeId,mr.target_address AS targetAddress,mr.public_port AS publicPort,"
                            + "mr.port_mode AS portMode,mr.protocol_mode AS protocolMode,mr.created_tunnel AS createdTunnel "
                            + "FROM cross_entry_managed_resource mr "
                            + "WHERE mr.cleanup_state='cleanup_pending' "
                            + "OR NOT EXISTS (SELECT 1 FROM cross_entry_failover_group g WHERE g.id=mr.group_id) "
                            + "OR NOT EXISTS (SELECT 1 FROM cross_entry_failover_member m WHERE m.group_id=mr.group_id AND m.forward_id=mr.forward_id) "
                            + "OR NOT EXISTS (SELECT 1 FROM forward f WHERE f.id=mr.forward_id) "
                            + "ORDER BY COALESCE(mr.cleanup_last_at,0),mr.id LIMIT 20");
            for (Map<String, Object> row : pending) {
                ManagedResourceDraft resource = managedResourceDraft(row);
                cleanupManagedResourceRow(number(row.get("groupId")).longValue(), resource,
                        "检测到托管资源已失去容灾成员归属");
            }

            for (Map<String, Object> row : managedCleanupService.listPending(20)) {
                Long groupId = nullableLong(row.get("groupId"));
                if (groupId != null && mutationLocks != null) {
                    Boolean handled = mutationLocks.tryWithLock(groupId, () -> {
                        retryManagedCleanup(row);
                        return true;
                    });
                    if (handled == null) managedCleanupService.markAttempt(number(row.get("id")).longValue());
                } else {
                    retryManagedCleanup(row);
                }
            }
        } catch (DataAccessException e) {
            log.debug("Managed cross-entry cleanup waiting for schema: {}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("Managed cross-entry cleanup failed: {}", e.getMessage());
        } finally {
            managedCleanupRunning.set(false);
        }
    }

    private void retryManagedCleanup(Map<String, Object> row) {
        long cleanupId = number(row.get("id")).longValue();
        Long groupId = nullableLong(row.get("groupId"));
        Long forwardId = nullableLong(row.get("forwardId"));
        if (MIGRATION_PREPARE_CLEANUP_REASON.equals(row.get("reason")) && groupId != null && forwardId != null) {
            Integer active = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_member "
                    + "WHERE group_id=? AND forward_id=?", Integer.class, groupId, forwardId);
            if (active != null && active > 0) {
                managedCleanupService.markDone(cleanupId);
                return;
            }
        }
        if (sourceMigrationService != null && groupId != null && row.get("entryNodeId") != null
                && !Objects.toString(row.get("reason"), "").startsWith("客户隐藏入口")
                && sourceMigrationService.hasBindingsOnNode(groupId, number(row.get("entryNodeId")).longValue())) {
            managedCleanupService.markAttempt(cleanupId);
            return;
        }
        managedCleanupService.markAttempt(cleanupId);
        int failures = cleanupManagedResources(List.of(managedResourceDraft(row)));
        if (failures == 0) managedCleanupService.markDone(cleanupId);
        else managedCleanupService.markFailed(cleanupId, "托管转发或隧道仍未清理成功");
    }

    /**
     * Expires links independently from the probe interval so a long interval cannot
     * leave an expired DNS answer active for an extra probe cycle.
     */
    private void expireDueGroups(long now) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id FROM cross_entry_failover_group WHERE expires_at IS NOT NULL AND expires_at <= ? "
                        + "AND (enabled=1 OR (state='expired' AND last_error LIKE '链接已到期，但 DNS 记录清理失败%' AND updated_time <= ?)) "
                        + "ORDER BY expires_at ASC LIMIT 50", now, now - 30_000L);
        for (Map<String, Object> row : rows) {
            try {
                long groupId = number(row.get("id")).longValue();
                synchronized (groupLocks.computeIfAbsent(groupId, ignored -> new Object())) {
                    Map<String, Object> group = loadGroup(groupId);
                    expireGroupIfDue(group, now);
                }
            } catch (RuntimeException e) {
                log.warn("Failed to expire cross-entry group {}: {}", row.get("id"), e.getMessage());
            }
        }
    }

    private boolean expireGroupIfDue(Map<String, Object> group, long now) {
        Long expiresAt = nullableLong(group.get("expiresAt"));
        if (expiresAt == null || expiresAt > now) return false;
        long groupId = number(group.get("id")).longValue();
        if (bool(group.get("enabled"))) {
            settleActiveUsage(groupId, nullableLong(group.get("activeMemberId")), nullableLong(group.get("activeSinceAt")), now);
        }
        int updated = jdbcTemplate.update("UPDATE cross_entry_failover_group SET enabled=0,state='expired',"
                        + "last_error=?,active_since_at=NULL,updated_time=? WHERE id=? AND enabled=1 AND expires_at IS NOT NULL AND expires_at <= ?",
                "链接已到期，自动检测与 DNS 调度已停止", now, groupId, now);
        boolean retryCleanup = updated == 0
                && "expired".equals(Objects.toString(group.get("state")))
                && Objects.toString(group.get("lastError"), "").startsWith("链接已到期，但 DNS 记录清理失败");
        if (updated == 0 && !retryCleanup) return true;
        try {
            Long zoneId = nullableLong(group.get("dnsZoneId"));
            dnsProviderService.clearCrossEntryActiveRecords(zoneId, groupId);
            if (zoneId != null) {
                dnsProviderService.deleteCrossEntryManagedRecords(groupId);
            } else {
                deleteLegacyCloudflareRecord(group);
            }
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET last_error=?,updated_time=? WHERE id=?",
                    "链接已到期，DNS 记录已清理", System.currentTimeMillis(), groupId);
            jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
        } catch (RuntimeException e) {
            String error = shorten("链接已到期，但 DNS 记录清理失败：" + e.getMessage(), 500);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET last_error=?,updated_time=? WHERE id=?",
                    error, System.currentTimeMillis(), groupId);
            log.warn("Failed to clear expired cross-entry DNS group {}: {}", groupId, e.getMessage());
        }
        activityGroups.clear();
        return true;
    }

    private void probeGroup(long groupId, boolean manual) {
        Object lock = groupLocks.computeIfAbsent(groupId, ignored -> new Object());
        synchronized (lock) {
            if (mutationLocks == null) doProbeGroup(groupId, manual);
            else mutationLocks.withLock(groupId, () -> {
                doProbeGroup(groupId, manual);
                return null;
            });
        }
    }

    private void doProbeGroup(long groupId, boolean manual) {
        Map<String, Object> group = loadGroup(groupId);
        if (expireGroupIfDue(group, System.currentTimeMillis())) return;
        if (bool(group.get("trafficQuotaExhausted"))) return;
        if (!manual && !bool(group.get("enabled"))) return;
        if (reconcilePendingSwitch(group)) return;
        List<Map<String, Object>> members = loadMembers(groupId);
        if (refreshMemberAddresses(group, members, System.currentTimeMillis())) return;
        members = loadMembers(groupId);
        int timeout = number(group.get("connectTimeoutMs")).intValue();
        List<CompletableFuture<ProbeResult>> futures = members.stream()
                .filter(member -> bool(member.get("enabled")))
                .map(member -> CompletableFuture.supplyAsync(() -> probe(group, member, timeout), probeExecutor))
                .collect(Collectors.toList());
        List<ProbeResult> results = futures.stream().map(CompletableFuture::join).collect(Collectors.toList());
        long now = System.currentTimeMillis();
        List<ProbeResult> validResults = results.stream().filter(result -> !result.sourceFailure()).collect(Collectors.toList());
        ProbeResult sourceFailure = results.stream().filter(ProbeResult::sourceFailure).findFirst().orElse(null);
        if (!results.isEmpty() && validResults.isEmpty() && sourceFailure != null) {
            String warning = shorten("连通性探测源暂不可用，暂停自动切换并保持当前 DNS："
                    + StringUtils.defaultIfBlank(sourceFailure.error(), "探测源无响应"), 500);
            String pausedState = "error".equals(group.get("state")) ? "error" : "degraded";
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state=?,last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    pausedState, warning, now, now, groupId);
            return;
        }
        int failureThreshold = number(group.get("failureThreshold")).intValue();
        int recoveryThreshold = number(group.get("recoveryThreshold")).intValue();
        for (ProbeResult result : validResults) updateMemberHealth(result, failureThreshold, recoveryThreshold, now);

        members = loadMembers(groupId);
        ScheduleContext schedule = scheduleContext(groupId, members, now);
        boolean tcpLatencySelection = bool(group.get("tcpLatencySelectionEnabled"));
        boolean qualityDecisionEnabled = false;
        boolean detailedLatencyMeasured = false;
        boolean activeAwaitingFailover = !"active_active".equals(Objects.toString(group.get("routingMode"), "failover"))
                && needsFastFailoverDecision(memberById(members, nullableLong(group.get("activeMemberId"))));
        if (tcpLatencySelection) {
            if (activeAwaitingFailover) {
                detailedLatencyMeasured = recentQualityUsable(group, now);
            } else {
                detailedLatencyMeasured = updateTcpLatencyMeasurements(group, members, timeout, now);
                members = loadMembers(groupId);
            }
        } else if (qualityEnabledForFailover(group)) {
            if (activeAwaitingFailover) {
                qualityDecisionEnabled = recentQualityUsable(group, now);
            } else {
                qualityDecisionEnabled = updateQuality(group, members, timeout, now);
                members = loadMembers(groupId);
            }
            detailedLatencyMeasured = qualityDecisionEnabled;
        } else {
            markQualityDisabledIfNeeded(group, now);
        }
        // Without fresh quality data, a primary last seen as degraded must not win failback on TCP alone.
        boolean primaryLastSeenDegraded = !tcpLatencySelection && qualityEnabledForFailover(group) && !qualityDecisionEnabled
                && !members.isEmpty() && isQualityDegraded(members.get(0));
        Map<String, Object> active = memberById(members, nullableLong(group.get("activeMemberId")));
        expireManualLockIfNeeded(group, active, now);
        if ("active_active".equals(Objects.toString(group.get("routingMode"), "failover"))) {
            updateActiveActiveGroup(group, members, now);
            evaluateAvailabilityAlert(group, members, now);
            return;
        }
        boolean activeFailed = active == null || !bool(active.get("enabled"))
                || Set.of("unhealthy", "recovering").contains(Objects.toString(active.get("status"), "unknown"));
        DnsDriftOutcome dnsDrift = checkDnsDrift(group, members, active, activeFailed, now);
        if (dnsDrift == DnsDriftOutcome.ADOPTED) return;
        final boolean useQualityDecision = qualityDecisionEnabled;
        final boolean useDetailedLatency = detailedLatencyMeasured;
        boolean activeQualityDegraded = useQualityDecision && active != null && isQualityDegraded(active);
        List<CrossEntryFailoverPolicy.Member> snapshots = members.stream()
                .map(member -> policyMember(group, member, useQualityDecision, useDetailedLatency, now))
                .collect(Collectors.toList());
        boolean smartSelection = useQualityDecision && bool(group.get("smartSelectionEnabled"));
        boolean adaptiveSelection = smartSelection || tcpLatencySelection;
        CrossEntryFailoverPolicy.Settings policySettings = new CrossEntryFailoverPolicy.Settings(
                bool(group.get("autoFailback")) && !primaryLastSeenDegraded, number(group.get("recoveryThreshold")).intValue(),
                cooldownElapsed(group, now),
                (!adaptiveSelection && !schedule.configured()) || minResidencyElapsed(group, now),
                smartSelection && bool(group.get("degradedFallbackEnabled")),
                smartSelection && bool(group.get("sameFaultAvoidanceEnabled")),
                smartSelection && bool(group.get("topologyAvoidanceEnabled")),
                smartSelection && bool(group.get("preheatEnabled")),
                tcpLatencySelection, number(group.get("tcpLatencySwitchThresholdMs")).intValue(),
                number(group.get("tcpPrimaryPreferenceToleranceMs")).intValue(),
                smartSelection ? number(group.get("failbackGainMs")).intValue() : 0,
                smartSelection ? doubleNumber(group.get("failbackGainPercent")) : 0.0,
                Objects.toString(group.get("manualControlMode"), "auto"), nullableLong(group.get("lockedMemberId")),
                schedule.preferredMemberId(), schedule.activeWindow() != null, schedule.configured());
        CrossEntryFailoverPolicy.Decision decision = CrossEntryFailoverPolicy.select(
                snapshots, active == null ? null : number(active.get("id")).longValue(), policySettings);
        if (activeFailed && !decision.switchRequired()
                && snapshots.stream().noneMatch(CrossEntryFailoverPolicy.Member::healthy)) {
            Long activeMemberId = active == null ? null : nullableLong(active.get("id"));
            List<CrossEntryFailoverPolicy.Member> emergencySnapshots = members.stream()
                    .map(member -> policyMember(group, member, useQualityDecision, useDetailedLatency, now,
                            !Objects.equals(nullableLong(member.get("id")), activeMemberId)))
                    .collect(Collectors.toList());
            CrossEntryFailoverPolicy.Decision emergency = CrossEntryFailoverPolicy.select(
                    emergencySnapshots, active == null ? null : number(active.get("id")).longValue(), policySettings);
            if (emergency.switchRequired()) {
                decision = new CrossEntryFailoverPolicy.Decision(emergency.targetId(), true,
                        emergency.reason() + "；紧急使用恢复观察中的入口");
            }
        }
        Map<String, Object> target = decision.switchRequired() ? memberById(members, decision.targetId()) : null;

        if (target != null && dnsDrift != DnsDriftOutcome.BLOCKED) {
            switchEntry(group, active, target, decision.reason(), now);
        } else {
            long enabledCount = members.stream().filter(member -> bool(member.get("enabled"))).count();
            long healthy = members.stream()
                    .filter(member -> bool(member.get("enabled")) && "healthy".equals(member.get("status")))
                    .count();
            boolean activeRecovering = active != null && bool(active.get("enabled"))
                    && "recovering".equals(active.get("status"));
            GroupHealth health = groupHealth(activeFailed, activeRecovering, activeQualityDegraded,
                    healthy, enabledCount, decision.reason());
            String state = health.state();
            String error = health.error();
            String addressWarning = members.stream().map(member -> Objects.toString(member.get("addressRefreshError"), ""))
                    .filter(StringUtils::isNotBlank).findFirst().orElse(null);
            if (addressWarning != null && error == null) {
                state = "healthy".equals(state) ? "degraded" : state;
                error = addressWarning;
            }
            DnsDriftState drift = dnsDrift == DnsDriftOutcome.BLOCKED ? dnsDriftStates.get(groupId) : null;
            if (drift != null) {
                state = target != null ? "error" : "degraded";
                error = drift.message();
            }
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state=?,last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    state, error, now, now, groupId);
        }
        evaluateAvailabilityAlert(group, members, now);
    }

    private boolean needsFastFailoverDecision(Map<String, Object> active) {
        return active == null || !bool(active.get("enabled")) || number(active.get("failCount")).intValue() > 0
                || Set.of("unhealthy", "recovering").contains(Objects.toString(active.get("status"), "unknown"));
    }

    private boolean recentQualityUsable(Map<String, Object> group, long now) {
        Long checkedAt = nullableLong(group.get("qualityProbeAt"));
        return checkedAt != null && now - checkedAt <= RECENT_QUALITY_MAX_AGE_MS
                && Set.of("ok", "warning").contains(Objects.toString(group.get("qualityProbeStatus"), ""));
    }

    /** A probe round with no entry reachable cannot tell entries apart, so it says nothing about which is better. */
    static boolean qualityRoundInconclusive(int total, int failed) {
        return total > 0 && failed >= total;
    }

    private enum DnsDriftOutcome { CLEAR, BLOCKED, ADOPTED }

    private record DnsDriftState(String actual, String message) {}

    private static final class DnsDriftException extends RuntimeException {
        private final String actual;

        private DnsDriftException(String actual) {
            super("DNS 当前记录与原入口不一致：" + actual);
            this.actual = actual;
        }
    }

    /** Compares the provider record with the panel while nothing is failing, so drift is not first found mid-outage. */
    private DnsDriftOutcome checkDnsDrift(Map<String, Object> group, List<Map<String, Object>> members,
                                          Map<String, Object> active, boolean activeFailed, long now) {
        long groupId = number(group.get("id")).longValue();
        DnsDriftOutcome current = dnsDriftStates.containsKey(groupId) ? DnsDriftOutcome.BLOCKED : DnsDriftOutcome.CLEAR;
        if (current == DnsDriftOutcome.CLEAR && active != null && activeFailed) return current;
        Long lastCheck = lastDnsDriftCheck.get(groupId);
        long interval = current == DnsDriftOutcome.BLOCKED || active == null ? DNS_DRIFT_RETRY_MS : DNS_DRIFT_CHECK_MS;
        if (lastCheck != null && now - lastCheck < interval) return current;
        lastDnsDriftCheck.put(groupId, now);
        String actual;
        try {
            actual = readProviderRecordContent(group);
        } catch (RuntimeException e) {
            log.debug("Cross-entry DNS drift check failed for group {}: {}", groupId, e.getMessage());
            return current;
        }
        String expected = active != null ? Objects.toString(active.get("entryAddress"), "")
                : Objects.toString(group.get("detachedActiveAddress"), "");
        if (StringUtils.isNotBlank(expected) && dnsAddressMatches(expected, actual)) {
            clearDnsDrift(group, active, actual);
            return DnsDriftOutcome.CLEAR;
        }
        return handleDnsDrift(group, members, active, actual, now);
    }

    private void clearDnsDrift(Map<String, Object> group, Map<String, Object> active, String actual) {
        long groupId = number(group.get("id")).longValue();
        if (dnsDriftStates.remove(groupId) == null) return;
        Long activeId = active == null ? null : nullableLong(active.get("id"));
        addEvent(groupId, activeId, activeId, "DNS 记录已恢复", "notice", "服务商记录已回到 " + actual + "，自动切换恢复");
        sendAlert(group, "DNS 记录已恢复，自动切换恢复", "服务商记录：" + actual, true, System.currentTimeMillis());
    }

    /** A record moved to a known entry is adopted; an unknown value is never overwritten but no longer freezes probing. */
    private DnsDriftOutcome handleDnsDrift(Map<String, Object> group, List<Map<String, Object>> members,
                                           Map<String, Object> active, String actual, long now) {
        long groupId = number(group.get("id")).longValue();
        lastDnsDriftCheck.put(groupId, now);
        Long activeId = active == null ? null : nullableLong(active.get("id"));
        Map<String, Object> known = members.stream()
                .filter(member -> dnsAddressMatches(Objects.toString(member.get("entryAddress"), ""), actual))
                .findFirst().orElse(null);
        if (known != null) {
            Long knownId = nullableLong(known.get("id"));
            settleActiveUsage(groupId, activeId, nullableLong(group.get("activeSinceAt")), now);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_member_id=?,active_since_at=?,detached_active_address=NULL,"
                            + "state='degraded',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    knownId, now, "DNS 记录已被改到其他入口，面板已同步，等待重新检测", now, now, groupId);
            group.put("activeMemberId", knownId);
            group.put("activeSinceAt", now);
            group.put("detachedActiveAddress", null);
            dnsDriftStates.remove(groupId);
            String detail = "服务商记录指向 " + entryLabel(known) + "，面板当前入口已同步";
            addEvent(groupId, activeId, knownId, "DNS 记录被外部修改", "notice", detail);
            sendAlert(group, "DNS 记录被外部修改，面板已同步到对应入口", detail, false, now);
            return DnsDriftOutcome.ADOPTED;
        }
        String message = shorten("DNS 记录已被外部改成 " + StringUtils.defaultIfBlank(actual, "空值")
                + "，不是任何入口的地址，已暂停自动切换；把记录改回任一入口地址后自动恢复", 500);
        DnsDriftState previous = dnsDriftStates.put(groupId, new DnsDriftState(actual, message));
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                message, now, now, groupId);
        if (previous == null || !dnsAddressMatches(previous.actual(), actual)) {
            addEvent(groupId, activeId, activeId, "DNS 记录被外部修改", "alert", message);
            sendAlert(group, "DNS 记录被外部修改，自动切换已暂停", message, false, now);
        }
        return DnsDriftOutcome.BLOCKED;
    }

    private void sendAlert(Map<String, Object> group, String title, String detail, boolean recovery, long now) {
        if (telegramNotificationService == null) return;
        telegramNotificationService.notifyCrossEntryAlert(number(group.get("id")).longValue(), Objects.toString(group.get("name")),
                Objects.toString(group.get("domain")), title, detail, recovery, now);
    }

    /** Reports each change in which entries are down; flapping shorter than the debounce window stays quiet. */
    private void evaluateAvailabilityAlert(Map<String, Object> group, List<Map<String, Object>> members, long now) {
        long groupId = number(group.get("id")).longValue();
        List<Map<String, Object>> enabled = members.stream().filter(member -> bool(member.get("enabled"))).collect(Collectors.toList());
        if (enabled.isEmpty()) return;
        List<Map<String, Object>> offline = enabled.stream()
                .filter(member -> "unhealthy".equals(member.get("status")))
                .filter(member -> {
                    Long lastHealthy = nullableLong(member.get("lastHealthyAt"));
                    return lastHealthy == null || now - lastHealthy >= AVAILABILITY_ALERT_DEBOUNCE_MS;
                })
                .collect(Collectors.toList());
        String level = offline.isEmpty() ? null
                : offline.size() == enabled.size() ? "all_offline"
                : enabled.size() - offline.size() == 1 ? "no_backup" : "partial";
        String signature = level == null ? "" : level + ":" + offline.stream()
                .map(member -> String.valueOf(number(member.get("id")).longValue()))
                .sorted().collect(Collectors.joining(","));
        String previous = Objects.toString(group.get("availabilityAlertSignature"), "");
        if (signature.equals(previous)) return;
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET availability_alert_signature=? WHERE id=?",
                signature.isEmpty() ? null : signature, groupId);
        group.put("availabilityAlertSignature", signature);
        if (level == null) {
            addEvent(groupId, null, null, "入口已全部恢复", "notice", "所有启用入口恢复在线");
            sendAlert(group, "入口已全部恢复", "所有启用入口恢复在线", true, now);
            return;
        }
        String title = switch (level) {
            case "all_offline" -> "所有入口都已离线";
            case "no_backup" -> "只剩一条可用入口，已没有备用";
            default -> "部分入口离线";
        };
        String detail = shorten(offline.stream()
                .map(member -> Objects.toString(member.get("nodeName"), "入口") + "（"
                        + StringUtils.defaultIfBlank(Objects.toString(member.get("lastError"), ""), "连接失败") + "）")
                .collect(Collectors.joining("；")), 500);
        addEvent(groupId, null, null, title, "alert", detail);
        sendAlert(group, title, detail, false, now);
    }

    record GroupHealth(String state, String error) { }

    static GroupHealth groupHealth(boolean activeFailed, boolean activeRecovering, boolean qualityDegraded,
                                   long healthy, long enabledCount, String reason) {
        String state = activeFailed ? (healthy > 0 || activeRecovering ? "degraded" : "offline")
                : (qualityDegraded || healthy != enabledCount ? "degraded" : "healthy");
        String error = activeFailed && healthy == 0
                ? (activeRecovering ? "当前入口已恢复连接，正在连续观察稳定性" : "所有入口均不可用")
                : (qualityDegraded ? reason : null);
        return new GroupHealth(state, error);
    }

    /** Resolves upstream entry domains or Agent-synced DDNS addresses; failures retain the last confirmed IP. */
    private boolean refreshMemberAddresses(Map<String, Object> group, List<Map<String, Object>> members, long now) {
        long groupId = number(group.get("id")).longValue();
        Long previous = lastEntryDnsRefresh.get(groupId);
        boolean hasNodeIpSignal = members.stream()
                .filter(member -> bool(member.get("enabled")))
                .map(member -> nullableLong(member.get("entryNodeId")))
                .filter(Objects::nonNull)
                .anyMatch(nodeId -> previous == null || nodePublicIpUpdatedAt.getOrDefault(nodeId, 0L) > previous);
        boolean needsFastRefresh = members.stream()
                .filter(member -> bool(member.get("enabled")))
                .anyMatch(member -> Set.of("unhealthy", "recovering").contains(Objects.toString(member.get("status"), ""))
                        || StringUtils.isNotBlank(Objects.toString(member.get("addressRefreshError"), "")));
        long refreshInterval = hasNodeIpSignal ? 0L : (needsFastRefresh ? FAST_ENTRY_DNS_REFRESH_MS : ENTRY_DNS_REFRESH_MS);
        if (previous != null && now - previous < refreshInterval) return false;
        lastEntryDnsRefresh.put(groupId, now);
        String type = Objects.toString(group.get("recordType"), "A");
        String serviceDomain = StringUtils.removeEnd(Objects.toString(group.get("domain"), ""), ".");
        for (Map<String, Object> member : members) {
            if (!bool(member.get("enabled"))) continue;
            String host = StringUtils.trimToEmpty(Objects.toString(member.get("entryHost"), ""));
            String nodeHost = StringUtils.trimToEmpty(currentEntryHost(member, now));
            if (!nodeHost.isEmpty() && !nodeHost.equalsIgnoreCase(host)) host = nodeHost;
            List<String> syncedDdnsAddresses = findSyncedNodeDdnsAddresses(nullableLong(member.get("entryNodeId")), type);
            if (host.isEmpty() && syncedDdnsAddresses.isEmpty()) continue;
            if (syncedDdnsAddresses.isEmpty()
                    && IpLiteralUtil.isLiteral(host)
                    && dnsAddressMatches(host, Objects.toString(member.get("entryAddress"), ""))) {
                clearAddressRefreshError(member, now);
                continue;
            }
            if (syncedDdnsAddresses.isEmpty() && StringUtils.removeEnd(host, ".").equalsIgnoreCase(serviceDomain)) {
                setAddressRefreshError(member, "入口域名与容灾业务域名相同，已停止自动解析以避免循环", now);
                continue;
            }
            try {
                String oldAddress = Objects.toString(member.get("entryAddress"), "");
                List<String> resolved = !syncedDdnsAddresses.isEmpty() ? syncedDdnsAddresses : resolveAddresses(host, type);
                if (resolved.stream().anyMatch(candidate -> dnsAddressMatches(candidate, oldAddress))) {
                    clearAddressRefreshError(member, now);
                    continue;
                }
                String address = resolved.get(0);
                boolean duplicate = members.stream().anyMatch(other -> other != member
                        && dnsAddressMatches(address, Objects.toString(other.get("entryAddress"), "")));
                if (duplicate) throw new IllegalStateException("新 IP 与其他入口重复");
                if (hasAuthorizedAddressLoop(groupId, address)) {
                    throw new IllegalStateException("新 IP 与客户授权的落地地址相同，可能产生循环转发");
                }
                Map<String, Object> candidate = copyMemberMap(member);
                candidate.put("entryAddress", address);
                ProbeResult probe = probe(group, candidate, number(group.get("connectTimeoutMs")).intValue());
                if (probe.sourceFailure()) {
                    throw new IllegalStateException("连通性探测源暂不可用，稍后重试验证新 IP " + address + "：" + probe.error());
                }
                if (!probe.healthy()) throw new IllegalStateException("新 IP 尚未通过入口 TCP 检测：" + probe.error());
                List<String> rechecked = resolveCandidateAddresses(member, host, type);
                if (!rechecked.stream().anyMatch(current -> dnsAddressMatches(address, current))) {
                    throw new IllegalStateException("域名解析已再次变化，等待下一轮确认");
                }
                boolean current = Objects.equals(nullableLong(group.get("activeMemberId")), nullableLong(member.get("id")));
                if (current && !"active_active".equals(group.get("routingMode"))) {
                    updateActiveEntryAddress(group, member, address, now);
                    return true;
                }
                jdbcTemplate.update("UPDATE cross_entry_failover_member SET entry_address=?,address_refresh_error=NULL,"
                                + "fail_count=0,last_error=NULL,switch_rejected_until=NULL,switch_rejected_reason=NULL,"
                                + "quality_suppressed_until=NULL,quality_suppressed_reason=NULL,quality_recovery_observe_until=NULL,"
                                + "quality_baseline_ms=NULL,quality_state='unknown',quality_bad_count=0,quality_good_count=0,"
                                + "updated_time=? WHERE id=? AND entry_address=?",
                        address, now, member.get("id"), oldAddress);
                member.put("entryAddress", address);
                member.put("addressRefreshError", null);
                clearMemberPenaltiesInMemory(member);
                addEvent(groupId, nullableLong(member.get("id")), nullableLong(member.get("id")), "入口域名地址变化", "success",
                        "已验证新地址 " + address + "，旧地址 " + oldAddress);
            } catch (RuntimeException error) {
                String label = StringUtils.defaultIfBlank(host, Objects.toString(member.get("nodeName"), "节点"));
                setAddressRefreshError(member, "入口域名 " + label + " 更新失败，保留旧地址：" + error.getMessage(), now);
            }
        }
        return false;
    }

    List<String> resolveCandidateAddresses(Map<String, Object> member, String host, String recordType) {
        List<String> synced = member == null ? List.of()
                : findSyncedNodeDdnsAddresses(nullableLong(member.get("entryNodeId")), recordType);
        if (!synced.isEmpty()) return synced;
        return resolveAddresses(host, recordType);
    }

    List<String> findSyncedNodeDdnsAddresses(Long nodeId, String recordType) {
        if (nodeId == null || nodeId <= 0) return List.of();
        String normalizedType = StringUtils.defaultIfBlank(recordType, "A").toUpperCase(Locale.ROOT);
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT enabled,sync_node_ip AS syncNodeIp,source_type AS sourceType,"
                            + "last_detected_ip AS lastDetectedIp,last_applied_ip AS lastAppliedIp "
                            + "FROM dynamic_dns_rule WHERE node_id=? AND UPPER(record_type)=? "
                            + "ORDER BY COALESCE(last_checked_at,0) DESC,updated_time DESC",
                    nodeId, normalizedType);
            List<String> addresses = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (!bool(row.get("enabled"))) continue;
                String rowSource = StringUtils.defaultIfBlank(Objects.toString(row.get("sourceType"), "node"), "node");
                if (!"node".equalsIgnoreCase(rowSource)) continue;
                if (row.get("syncNodeIp") != null && !bool(row.get("syncNodeIp"))) continue;
                String candidate = StringUtils.trimToEmpty(Objects.toString(row.get("lastDetectedIp"), ""));
                if (candidate.isEmpty()) {
                    candidate = StringUtils.trimToEmpty(Objects.toString(row.get("lastAppliedIp"), ""));
                }
                if (isMatchingIpLiteral(candidate, normalizedType) && !addresses.contains(candidate)) {
                    addresses.add(candidate);
                }
            }
            return addresses;
        } catch (DataAccessException e) {
            return List.of();
        }
    }

    private boolean isMatchingIpLiteral(String value, String recordType) {
        if (!IpLiteralUtil.isLiteral(value)) return false;
        try {
            InetAddress parsed = InetAddress.getByName(value);
            return ("A".equalsIgnoreCase(recordType) && parsed instanceof Inet4Address)
                    || ("AAAA".equalsIgnoreCase(recordType) && parsed instanceof Inet6Address);
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, Object> copyMemberMap(Map<String, Object> source) {
        Map<String, Object> copy = new org.springframework.util.LinkedCaseInsensitiveMap<>();
        if (source != null) copy.putAll(source);
        return copy;
    }

    private void clearMemberPenaltiesInMemory(Map<String, Object> member) {
        if (member == null) return;
        member.put("failCount", 0);
        member.put("lastError", null);
        member.put("switchRejectedUntil", null);
        member.put("switchRejectedReason", null);
        member.put("qualitySuppressedUntil", null);
        member.put("qualitySuppressedReason", null);
        member.put("qualityRecoveryObserveUntil", null);
        member.put("qualityBaselineMs", null);
        member.put("qualityState", "unknown");
        member.put("qualityBadCount", 0);
        member.put("qualityGoodCount", 0);
    }

    /** Follows node address edits; returns null when the forward can no longer be traced to a node. */
    String currentEntryHost(Map<String, Object> member, long now) {
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList("SELECT COALESCE(NULLIF(n.server_ip,''),n.ip,t.in_ip) AS entryHost,"
                    + "COALESCE(n.name,CONCAT('节点',t.in_node_id)) AS nodeName,f.name AS forwardName,"
                    + "a.provider AS assetProvider,a.asn AS assetAsn FROM forward f JOIN tunnel t ON t.id=f.tunnel_id "
                    + "LEFT JOIN node n ON n.id=t.in_node_id LEFT JOIN server_asset a ON a.node_id=t.in_node_id WHERE f.id=?",
                    member.get("forwardId"));
        } catch (DataAccessException e) {
            log.debug("Cross-entry node address lookup failed: {}", e.getMessage());
            return null;
        }
        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.get(0);
        String host = StringUtils.trimToEmpty(Objects.toString(row.get("entryHost"), ""));
        if (host.isEmpty() || host.equalsIgnoreCase(StringUtils.trimToEmpty(Objects.toString(member.get("entryHost"), "")))) return host;
        String signature = IpLiteralUtil.isLiteral(host)
                ? CrossEntryTopology.signature(host, Objects.toString(row.get("assetProvider"), ""),
                        Objects.toString(row.get("assetAsn"), ""),
                        Objects.toString(row.get("nodeName"), "") + " " + Objects.toString(row.get("forwardName"), ""))
                : Objects.toString(member.get("topologySignature"), "");
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET entry_host=?,topology_signature=?,updated_time=? WHERE id=?",
                host, signature, now, member.get("id"));
        member.put("entryHost", host);
        member.put("topologySignature", signature);
        return host;
    }

    private boolean hasAuthorizedAddressLoop(long groupId, String address) {
        List<Map<String, Object>> targets = jdbcTemplate.queryForList("SELECT p.target_host AS targetHost FROM authorized_entry_port p "
                + "JOIN authorized_entry_grant g ON g.id=p.grant_id JOIN authorized_entry_template t ON t.id=g.template_id "
                + "WHERE t.source_group_id=? AND g.state<>'deleted' AND p.state<>'deleted'", groupId);
        return targets.stream().map(row -> Objects.toString(row.get("targetHost"), ""))
                .anyMatch(target -> dnsAddressMatches(target, address));
    }

    List<String> resolveAddresses(String host, String recordType) {
        Future<InetAddress[]> lookup;
        try {
            lookup = entryDnsExecutor.submit(() -> lookupEntryHost(host));
        } catch (RejectedExecutionException e) {
            throw new IllegalArgumentException("入口域名解析繁忙，请稍后重试：" + host);
        }
        try {
            List<String> addresses = new ArrayList<>();
            for (InetAddress address : lookup.get(4, TimeUnit.SECONDS)) {
                if (("A".equals(recordType) && address instanceof Inet4Address)
                        || ("AAAA".equals(recordType) && address instanceof Inet6Address)) {
                    addresses.add(address.getHostAddress());
                }
            }
            if (!addresses.isEmpty()) return addresses;
        } catch (TimeoutException e) {
            lookup.cancel(true);
            throw new IllegalArgumentException("入口域名解析超时：" + host);
        } catch (InterruptedException e) {
            lookup.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("入口域名解析被中断", e);
        } catch (ExecutionException ignored) {
        }
        throw new IllegalArgumentException("入口地址无法解析为 " + recordType + " 记录：" + host);
    }

    InetAddress[] lookupEntryHost(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    private void setAddressRefreshError(Map<String, Object> member, String error, long now) {
        String detail = shorten(error, 500);
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET address_refresh_error=?,updated_time=? WHERE id=?",
                detail, now, member.get("id"));
        member.put("addressRefreshError", detail);
    }

    private void clearAddressRefreshError(Map<String, Object> member, long now) {
        if (StringUtils.isBlank(Objects.toString(member.get("addressRefreshError"), ""))) return;
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET address_refresh_error=NULL,updated_time=? WHERE id=?", now, member.get("id"));
        member.put("addressRefreshError", null);
    }

    private void updateActiveEntryAddress(Map<String, Object> group, Map<String, Object> member, String address, long now) {
        long groupId = number(group.get("id")).longValue();
        Long memberId = nullableLong(member.get("id"));
        String oldAddress = Objects.toString(member.get("entryAddress"), "");
        jdbcTemplate.update("INSERT INTO cross_entry_switch_pending "
                        + "(group_id,from_member_id,to_member_id,from_address,to_address,reason,phase,created_time,updated_time) "
                        + "VALUES (?,?,?,?,?,?,'applying',?,?)",
                groupId, memberId, memberId, oldAddress, address, "入口域名地址变化", now, now);
        try {
            Map<String, Object> replacement = copyMemberMap(member);
            replacement.put("entryAddress", address);
            requireExpectedDnsBeforeSwitch(group, oldAddress, groupId);
            updateCloudflareDns(group, replacement);
            if (!dnsAddressMatches(address, readProviderRecordContent(group))) {
                throw new IllegalStateException("服务商记录尚未确认新地址");
            }
            confirmActiveEntryAddress(groupId, member, address, now);
        } catch (DnsDriftException drift) {
            jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
            handleDnsDrift(group, loadMembers(groupId), member, drift.actual, now);
        } catch (RuntimeException error) {
            String detail = shorten("入口域名变更的 DNS 结果待核对：" + error.getMessage(), 500);
            jdbcTemplate.update("UPDATE cross_entry_switch_pending SET last_error=?,updated_time=? WHERE group_id=?", detail, now, groupId);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    detail, now, now, groupId);
        }
    }

    private void confirmActiveEntryAddress(long groupId, Map<String, Object> member, String address, long now) {
        String old = Objects.toString(member.get("entryAddress"), "");
        if (!dnsAddressMatches(old, address)) {
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET entry_address=?,address_refresh_error=NULL,"
                            + "fail_count=0,last_error=NULL,switch_rejected_until=NULL,switch_rejected_reason=NULL,"
                            + "quality_suppressed_until=NULL,quality_suppressed_reason=NULL,quality_recovery_observe_until=NULL,"
                            + "quality_baseline_ms=NULL,quality_state='unknown',quality_bad_count=0,quality_good_count=0,"
                            + "updated_time=? WHERE id=? AND entry_address=?",
                    address, now, member.get("id"), old);
            clearMemberPenaltiesInMemory(member);
            addEvent(groupId, nullableLong(member.get("id")), nullableLong(member.get("id")), "入口域名地址变化", "success",
                    "DNS 已确认指向 " + address + "，原地址 " + old);
        }
        jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
    }

    private boolean updateTcpLatencyMeasurements(Map<String, Object> group, List<Map<String, Object>> members,
                                                 int timeoutMs, long now) {
        long groupId = number(group.get("id")).longValue();
        if (qualitySourceBackingOff(groupId, now)) return false;
        String sourceError = qualitySourceError(group);
        if (sourceError != null) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status='failed',quality_probe_error=?,quality_probe_at=?,updated_time=? WHERE id=?",
                    shorten(sourceError, 500), now, now, groupId);
            return false;
        }
        int count = number(group.get("qualityProbeCount")).intValue();
        List<CompletableFuture<QualityProbeResult>> futures = members.stream()
                .filter(member -> bool(member.get("enabled")))
                .map(member -> CompletableFuture.supplyAsync(() -> probeQuality(group, member, count, timeoutMs), probeExecutor))
                .collect(Collectors.toList());
        List<QualityProbeResult> results = futures.stream().map(CompletableFuture::join).collect(Collectors.toList());
        if (results.stream().anyMatch(QualityProbeResult::sourceFailure)) {
            recordSourceFailure(group, results, now);
            return false;
        }
        List<String> errors = new ArrayList<>();
        for (QualityProbeResult result : results) {
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET quality_latency_ms=?,quality_p95_ms=?,quality_jitter_ms=?,"
                            + "quality_loss_percent=?,quality_last_error=?,quality_checked_at=?,updated_time=? WHERE id=?",
                    result.latencyMs(), result.p95Ms(), result.jitterMs(), result.lossPercent(),
                    shorten(result.error(), 500), now, now, result.member().get("id"));
            if (StringUtils.isNotBlank(result.error())) {
                errors.add(Objects.toString(result.member().get("nodeName"), "入口") + "：" + result.error());
            }
        }
        long successful = results.stream().filter(result -> result.success() && result.latencyMs() != null).count();
        String status = successful == 0 ? "failed" : (errors.isEmpty() ? "ok" : "warning");
        String error = errors.isEmpty() ? null : shorten(errors.get(0) + (errors.size() > 1 ? " 等 " + errors.size() + " 条" : ""), 500);
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status=?,quality_probe_error=?,quality_probe_at=?,updated_time=? WHERE id=?",
                status, error, now, now, groupId);
        return successful > 0;
    }

    private boolean qualitySourceBackingOff(long groupId, long now) {
        Long until = qualitySourceBackoffUntil.get(groupId);
        if (until == null) return false;
        if (now < until) return true;
        qualitySourceBackoffUntil.remove(groupId, until);
        return false;
    }

    private void recordSourceFailure(Map<String, Object> group, List<QualityProbeResult> results, long now) {
        long groupId = number(group.get("id")).longValue();
        boolean allFromSource = results.stream().allMatch(QualityProbeResult::sourceFailure);
        if (allFromSource) qualitySourceBackoffUntil.put(groupId, now + QUALITY_SOURCE_BACKOFF_MS);
        String firstError = results.stream().map(QualityProbeResult::error).filter(StringUtils::isNotBlank).findFirst().orElse("探测无结果");
        String message = shorten("本轮探测未取得可比较的结果，已暂停质量切换：" + firstError, 500);
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status='failed',quality_probe_error=?,quality_probe_at=?,updated_time=? WHERE id=?",
                message, now, now, groupId);
    }

    private boolean updateQuality(Map<String, Object> group, List<Map<String, Object>> members, int timeoutMs, long now) {
        long groupId = number(group.get("id")).longValue();
        if (qualitySourceBackingOff(groupId, now)) return false;
        String sourceError = qualitySourceError(group);
        if (sourceError != null) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status='failed',quality_probe_error=?,quality_probe_at=?,updated_time=? WHERE id=?",
                    shorten(sourceError, 500), now, now, groupId);
            return false;
        }
        List<Map<String, Object>> enabledMembers = members.stream().filter(member -> bool(member.get("enabled"))).collect(Collectors.toList());
        if (enabledMembers.isEmpty()) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status='failed',quality_probe_error='没有可探测的入口成员',quality_probe_at=?,updated_time=? WHERE id=?",
                    now, now, groupId);
            return false;
        }
        int count = number(group.get("qualityProbeCount")).intValue();
        List<CompletableFuture<QualityProbeResult>> futures = enabledMembers.stream()
                .map(member -> CompletableFuture.supplyAsync(() -> probeQuality(group, member, count, timeoutMs), probeExecutor))
                .collect(Collectors.toList());
        List<QualityProbeResult> results = futures.stream().map(CompletableFuture::join).collect(Collectors.toList());
        if (qualityRoundInconclusive(results.size(), (int) results.stream().filter(result -> !result.success()).count())) {
            recordSourceFailure(group, results, now);
            return false;
        }

        int degraded = 0;
        int failures = 0;
        List<String> errors = new ArrayList<>();
        for (QualityProbeResult result : results) {
            if (result.sourceFailure()) {
                // No sample for this entry: its previous quality stands.
                jdbcTemplate.update("UPDATE cross_entry_failover_member SET quality_last_error=?,updated_time=? WHERE id=?",
                        shorten(result.error(), 500), now, result.member().get("id"));
                errors.add(Objects.toString(result.member().get("nodeName"), "入口") + "：" + result.error());
                continue;
            }
            String state = updateMemberQuality(group, result, now);
            if ("degraded".equals(state)) degraded++;
            if (!result.success()) failures++;
            if (StringUtils.isNotBlank(result.error())) {
                errors.add(Objects.toString(result.member().get("nodeName"), "入口") + "：" + result.error());
            }
        }
        markPreheatedBackups(group, now);
        String status = degraded > 0 || failures > 0 ? "warning" : "ok";
        String error = errors.isEmpty() ? null : shorten(errors.get(0) + (errors.size() > 1 ? " 等 " + errors.size() + " 条" : ""), 500);
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status=?,quality_probe_error=?,quality_probe_at=?,updated_time=? WHERE id=?",
                status, error, now, now, groupId);
        return true;
    }

    QualityProbeResult probeQuality(Map<String, Object> group, Map<String, Object> member, int count, int timeoutMs) {
        String address = Objects.toString(member.get("entryAddress"));
        int port = number(member.get("entryPort")).intValue();
        String sourceType = Objects.toString(group.get("qualityProbeSourceType"), "panel");
        if ("panel".equals(sourceType)) return tcpPingLocal(member, address, port, count, timeoutMs);

        JSONObject request = new JSONObject();
        request.put("ip", address);
        request.put("port", port);
        request.put("count", count);
        request.put("timeout", timeoutMs);
        long timeoutSeconds = Math.max(5L, (long) Math.ceil((count * (timeoutMs + 150.0)) / 1000.0) + 3L);
        GostDto response = "node".equals(sourceType)
                ? WebSocketServer.send_msg(nullableLong(group.get("qualityProbeSourceId")), request, "TcpPing", timeoutSeconds)
                : WebSocketServer.sendConnectorMsg(nullableLong(group.get("qualityProbeSourceId")), request, "TcpPing", timeoutSeconds);
        if (response == null || !"OK".equals(response.getMsg())) {
            return QualityProbeResult.sourceFailed(member, response == null ? "探测源无响应" : response.getMsg());
        }
        JSONObject data = responseData(response.getData());
        if (data == null) return QualityProbeResult.sourceFailed(member, "探测源返回为空");
        boolean success = data.getBooleanValue("success");
        double loss = data.containsKey("packetLoss") ? data.getDoubleValue("packetLoss") : (success ? 0.0 : 100.0);
        List<Integer> samples = numericSamples(data.getJSONArray("samples"));
        recordSuccessfulProbes(member, successfulProbeCount(count, samples.size(), success, loss));
        Integer latency = success ? roundedMetric(data, "averageTime", 1) : null;
        if (latency == null) latency = average(samples);
        Integer p95 = roundedMetric(data, "p95Time", 1);
        if (p95 == null) p95 = percentile(samples, 0.95);
        Integer jitter = roundedMetric(data, "jitter", 0);
        if (jitter == null) jitter = jitter(samples);
        if (success && latency == null) {
            return QualityProbeResult.sourceFailed(member, "探测源没有返回有效延迟样本");
        }
        String error = success ? null : StringUtils.defaultIfBlank(data.getString("errorMessage"), "TCP 探测失败");
        return new QualityProbeResult(member, success, latency, p95, jitter, loss, error);
    }

    private QualityProbeResult tcpPingLocal(Map<String, Object> member, String address, int port, int count, int timeoutMs) {
        List<Integer> samples = new ArrayList<>();
        String lastError = null;
        for (int i = 0; i < count; i++) {
            long started = System.nanoTime();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, port), timeoutMs);
                samples.add(Math.max(1, (int) ((System.nanoTime() - started) / 1_000_000L)));
            } catch (Exception e) {
                lastError = "TCP 探测失败";
            }
            if (i < count - 1) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    lastError = "质量探测被中断";
                    break;
                }
            }
        }
        int success = samples.size();
        recordSuccessfulProbes(member, success);
        double loss = count <= 0 ? 100.0 : (count - success) * 100.0 / count;
        if (success == 0) return new QualityProbeResult(member, false, null, null, null, 100.0,
                StringUtils.defaultIfBlank(lastError, "所有 TCP 探测失败"));
        return new QualityProbeResult(member, true, average(samples), percentile(samples, 0.95), jitter(samples), loss, null);
    }

    private String updateMemberQuality(Map<String, Object> group, QualityProbeResult result, long now) {
        Map<String, Object> member = result.member();
        String oldState = Objects.toString(member.get("qualityState"), "unknown");
        Integer latency = result.latencyMs();
        Integer p95 = result.p95Ms();
        Integer jitter = result.jitterMs();
        Double loss = result.lossPercent();
        CrossEntryQualityEvaluator.Decision decision = CrossEntryQualityEvaluator.evaluate(
                new CrossEntryQualityEvaluator.Snapshot(oldState, nullableInt(member.get("qualityBaselineMs")), latency, p95, jitter, loss,
                        result.success(), number(member.get("qualityBadCount")).intValue(), number(member.get("qualityGoodCount")).intValue()),
                new CrossEntryQualityEvaluator.Settings(number(group.get("qualityDegradeThresholdMs")).intValue(),
                        number(group.get("qualityRecoverThresholdMs")).intValue(), doubleNumber(group.get("qualityDegradeFactor")),
                        doubleNumber(group.get("qualityRecoverFactor")), number(group.get("qualityDegradeSamples")).intValue(),
                        number(group.get("qualityRecoverSamples")).intValue(), doubleNumber(group.get("qualityLossThresholdPercent")),
                        number(group.get("qualityP95ThresholdMs")).intValue(), number(group.get("qualityJitterThresholdMs")).intValue(),
                        bool(group.get("qualityFixedTargetEnabled")), number(group.get("qualityFixedTargetMs")).intValue()));
        CrossEntryQualityFlapGuard.Decision flapDecision = CrossEntryQualityFlapGuard.evaluate(
                new CrossEntryQualityFlapGuard.Snapshot(oldState, decision.state(),
                        number(member.get("qualityFlapCount")).intValue(), nullableLong(member.get("qualityFlapWindowStartedAt")),
                        nullableLong(member.get("qualitySuppressedUntil")), Objects.toString(member.get("qualitySuppressedReason"), null),
                        number(member.get("qualityPenaltyLevel")).intValue(), number(member.get("qualityPenaltyEpisodeCount")).intValue(),
                        nullableLong(member.get("qualityPenaltyWindowStartedAt")), nullableLong(member.get("qualityPenaltyLastAt")),
                        nullableLong(member.get("qualityRecoveryObserveUntil")), decision.goodCount(), now),
                new CrossEntryQualityFlapGuard.Settings(bool(group.get("qualityFlapGuardEnabled")),
                        number(group.get("qualityFlapWindowSeconds")).intValue(), number(group.get("qualityFlapThreshold")).intValue(),
                        number(group.get("qualityFlapSuppressSeconds")).intValue(), bool(group.get("qualityPenaltyEnabled")),
                        number(group.get("qualityPenaltyResetSeconds")).intValue(), number(group.get("qualityPenaltyObserveSeconds")).intValue(),
                        number(group.get("qualityRecoverSamples")).intValue()));
        if (loss == null) loss = result.success() ? 0.0 : 100.0;
        FaultStatsUpdate faultStats = qualityFaultStatsUpdate(decision, result.success(), result.error(), oldState,
                "unhealthy".equals(member.get("status")), flapDecision, now);
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET quality_latency_ms=?,quality_p95_ms=?,quality_jitter_ms=?,quality_loss_percent=?,quality_baseline_ms=?,"
                        + "quality_state=?,quality_bad_count=?,quality_good_count=?,quality_flap_count=?,quality_flap_window_started_at=?,"
                        + "quality_suppressed_until=?,quality_suppressed_reason=?,quality_penalty_level=?,quality_penalty_episode_count=?,"
                        + "quality_penalty_window_started_at=?,quality_penalty_last_at=?,quality_recovery_observe_until=?,quality_last_error=?,quality_checked_at=?,"
                        + "fault_episode_count=fault_episode_count+?,connect_fault_count=connect_fault_count+?,latency_fault_count=latency_fault_count+?,loss_fault_count=loss_fault_count+?,"
                        + "p95_fault_count=p95_fault_count+?,jitter_fault_count=jitter_fault_count+?,flap_fault_count=flap_fault_count+?,"
                        + "last_fault_type=COALESCE(?,last_fault_type),last_fault_reason=COALESCE(?,last_fault_reason),"
                        + "last_fault_at=COALESCE(?,last_fault_at),updated_time=? WHERE id=?",
                latency, p95, jitter, loss, decision.baselineMs(), decision.state(), decision.badCount(), decision.goodCount(),
                flapDecision.flapCount(), flapDecision.windowStartedAt(), flapDecision.suppressedUntil(),
                flapDecision.suppressedReason(), flapDecision.penaltyLevel(), flapDecision.penaltyEpisodeCount(),
                flapDecision.penaltyWindowStartedAt(), flapDecision.penaltyLastAt(), flapDecision.recoveryObserveUntil(),
                shorten(result.error(), 500), now,
                faultStats.episodeDelta(), faultStats.connectDelta(), faultStats.latencyDelta(), faultStats.lossDelta(),
                faultStats.p95Delta(), faultStats.jitterDelta(), faultStats.flapDelta(),
                faultStats.type(), faultStats.reason(), faultStats.at(), now, member.get("id"));
        return decision.state();
    }

    static FaultStatsUpdate qualityFaultStatsUpdate(CrossEntryQualityEvaluator.Decision decision,
                                                    boolean probeSuccess, String probeError,
                                                    String oldState, boolean healthFaultAlreadyCounted,
                                                    CrossEntryQualityFlapGuard.Decision flapDecision,
                                                    long now) {
        boolean newlyDegraded = decision != null
                && "degraded".equals(decision.state())
                && !"degraded".equals(oldState);
        int connect = newlyDegraded && !probeSuccess && !healthFaultAlreadyCounted ? 1 : 0;
        int latency = newlyDegraded && decision.latencyBad() ? 1 : 0;
        int loss = newlyDegraded && probeSuccess && decision.lossBad() ? 1 : 0;
        int p95 = newlyDegraded && decision.p95Bad() ? 1 : 0;
        int jitter = newlyDegraded && decision.jitterBad() ? 1 : 0;
        int flap = flapDecision != null && flapDecision.newlySuppressed() ? 1 : 0;
        String type = null;
        if (connect > 0) type = "connect";
        else if (loss > 0) type = "loss";
        else if (p95 > 0) type = "p95";
        else if (jitter > 0) type = "jitter";
        else if (latency > 0) type = "latency";
        else if (flap > 0) type = "flap";
        String reason = type == null ? null : qualityFaultReason(type, decision, probeError);
        int episode = newlyDegraded && !(connect == 0 && !probeSuccess && healthFaultAlreadyCounted) ? 1 : 0;
        return new FaultStatsUpdate(episode, connect, latency, loss, p95, jitter, flap, type, reason,
                type == null ? null : now);
    }

    private static String qualityFaultReason(String type, CrossEntryQualityEvaluator.Decision decision, String probeError) {
        if ("connect".equals(type)) return StringUtils.defaultIfBlank(probeError, "质量探测连接失败");
        if ("loss".equals(type)) return "丢包超过质量阈值";
        if ("p95".equals(type)) return "P95 延迟超过质量阈值";
        if ("jitter".equals(type)) return "抖动超过质量阈值";
        if ("latency".equals(type)) return "延迟超过质量阈值";
        if ("flap".equals(type)) return "质量抖动保护触发";
        return StringUtils.defaultIfBlank(probeError, "质量探测异常");
    }

    private void markPreheatedBackups(Map<String, Object> group, long now) {
        long groupId = number(group.get("id")).longValue();
        if (!bool(group.get("preheatEnabled"))) {
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET quality_preheated=0 WHERE group_id=?", groupId);
            return;
        }
        int limit = Math.max(1, number(group.get("preheatBackupCount")).intValue());
        Long activeId = nullableLong(group.get("activeMemberId"));
        List<Map<String, Object>> currentMembers = loadMembers(groupId);
        Set<Long> selected = new HashSet<>();
        Set<Long> nodeIds = new HashSet<>();
        Set<String> topologyKeys = new HashSet<>();
        Map<String, Object> active = memberById(currentMembers, activeId);
        if (active != null) {
            nodeIds.add(number(active.get("entryNodeId")).longValue());
            topologyKeys.addAll(topologyKeys(active));
        }
        List<Map<String, Object>> candidates = currentMembers.stream()
                .filter(member -> bool(member.get("enabled")))
                .filter(member -> activeId == null || number(member.get("id")).longValue() != activeId)
                .filter(member -> "healthy".equals(member.get("status")))
                .filter(member -> "healthy".equals(member.get("qualityState")))
                .filter(member -> nullableInt(member.get("qualityLatencyMs")) != null)
                .filter(member -> !isQualitySuppressed(group, member, now))
                .collect(Collectors.toList());
        for (Map<String, Object> member : candidates) {
            long nodeId = number(member.get("entryNodeId")).longValue();
            Set<String> currentKeys = topologyKeys(member);
            if (nodeIds.contains(nodeId) || CrossEntryTopology.overlaps(topologyKeys, currentKeys)) {
                continue;
            }
            selected.add(number(member.get("id")).longValue());
            nodeIds.add(nodeId);
            topologyKeys.addAll(currentKeys);
            if (selected.size() >= limit) break;
        }
        if (!bool(group.get("preheatStrictIsolation")) && selected.size() < limit) {
            for (Map<String, Object> member : candidates) {
                long id = number(member.get("id")).longValue();
                if (selected.add(id) && selected.size() >= limit) break;
            }
        }
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET quality_preheated=0 WHERE group_id=?", groupId);
        for (Long id : selected) {
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET quality_preheated=1,updated_time=? WHERE id=?", now, id);
        }
    }

    private String qualitySourceError(Map<String, Object> group) {
        String sourceType = Objects.toString(group.get("qualityProbeSourceType"), "panel");
        Long sourceId = nullableLong(group.get("qualityProbeSourceId"));
        if ("panel".equals(sourceType)) return null;
        if (sourceId == null) return "质量探测源未配置";
        if ("node".equals(sourceType)) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT name,version FROM node WHERE id=?", sourceId);
            if (rows.isEmpty()) return "质量探测节点不存在";
            if (!WebSocketServer.isNodeOnline(sourceId)) return "质量探测节点离线";
            String version = Objects.toString(rows.get(0).get("version"), "");
            if (!AgentVersionUtil.isAtLeast(version, MIN_REMOTE_QUALITY_VERSION)) {
                return "质量探测节点 Agent 需要升级到 " + MIN_REMOTE_QUALITY_VERSION;
            }
            return null;
        }
        if ("connector".equals(sourceType)) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT name,version FROM internal_connector WHERE id=? AND status=1 AND connector_role='service'", sourceId);
            if (rows.isEmpty()) return "质量探测 Connector 不存在";
            if (!WebSocketServer.isConnectorOnline(sourceId)) return "质量探测 Connector 离线";
            String version = Objects.toString(rows.get(0).get("version"), "");
            if (!AgentVersionUtil.isAtLeast(version, MIN_REMOTE_QUALITY_VERSION)) {
                return "质量探测 Connector 需要升级到 " + MIN_REMOTE_QUALITY_VERSION;
            }
            return null;
        }
        return "质量探测源类型不正确";
    }

    private void markQualityDisabledIfNeeded(Map<String, Object> group, long now) {
        if ("disabled".equals(Objects.toString(group.get("qualityProbeStatus"), "disabled"))) return;
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET quality_probe_status='disabled',quality_probe_error=NULL,quality_probe_at=?,updated_time=? WHERE id=?",
                now, now, group.get("id"));
    }

    private String connectivitySourceError(Map<String, Object> group) {
        if (group == null) return null;
        String sourceType = StringUtils.defaultIfBlank(Objects.toString(group.get("probeSourceType"), "panel"), "panel");
        Long sourceId = nullableLong(group.get("probeSourceId"));
        if ("panel".equals(sourceType)) return null;
        if (sourceId == null) return "连通性探测源未配置";
        if ("node".equals(sourceType)) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT name,version FROM node WHERE id=?", sourceId);
            if (rows.isEmpty()) return "连通性探测节点不存在";
            if (!isProbeNodeOnline(sourceId)) return "连通性探测节点离线";
            String version = Objects.toString(rows.get(0).get("version"), "");
            if (!AgentVersionUtil.isAtLeast(version, MIN_REMOTE_QUALITY_VERSION)) {
                return "连通性探测节点 Agent 需要升级到 " + MIN_REMOTE_QUALITY_VERSION;
            }
            return null;
        }
        if ("connector".equals(sourceType)) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT name,version FROM internal_connector WHERE id=? AND status=1 AND connector_role='service'", sourceId);
            if (rows.isEmpty()) return "连通性探测 Connector 不存在";
            if (!isProbeConnectorOnline(sourceId)) return "连通性探测 Connector 离线";
            String version = Objects.toString(rows.get(0).get("version"), "");
            if (!AgentVersionUtil.isAtLeast(version, MIN_REMOTE_QUALITY_VERSION)) {
                return "连通性探测 Connector 需要升级到 " + MIN_REMOTE_QUALITY_VERSION;
            }
            return null;
        }
        return "连通性探测源类型不正确";
    }

    ProbeResult probe(Map<String, Object> group, Map<String, Object> member, int timeoutMs) {
        String sourceType = group == null ? "panel"
                : StringUtils.defaultIfBlank(Objects.toString(group.get("probeSourceType"), "panel"), "panel");
        if ("panel".equals(sourceType)) {
            return probe(member, timeoutMs);
        }
        long nodeId = number(member.get("entryNodeId")).longValue();
        if (isEntryNodeOnline(nodeId)) {
            nodeOfflineSince.remove(nodeId);
        } else {
            long now = System.currentTimeMillis();
            long offlineSince = nodeOfflineSince.computeIfAbsent(nodeId, ignored -> now);
            boolean alreadyFailed = Set.of("unhealthy", "recovering").contains(Objects.toString(member.get("status"), ""));
            if (alreadyFailed || now - offlineSince >= NODE_OFFLINE_GRACE_MS) {
                return new ProbeResult(member, false, null, "入口节点离线");
            }
        }
        String sourceError = connectivitySourceError(group);
        if (sourceError != null) {
            return ProbeResult.sourceFailed(member, sourceError);
        }
        String address = Objects.toString(member.get("entryAddress"));
        int port = number(member.get("entryPort")).intValue();
        String endpoint = address + ":" + port;
        JSONObject request = new JSONObject();
        request.put("ip", address);
        request.put("port", port);
        request.put("count", 1);
        request.put("timeout", timeoutMs);
        long timeoutSeconds = Math.max(4L, (long) Math.ceil((timeoutMs + 500.0) / 1000.0) + 2L);
        GostDto response = sendRemoteTcpProbe(sourceType, nullableLong(group.get("probeSourceId")), request, timeoutSeconds);
        if (response == null || !"OK".equals(response.getMsg())) {
            return ProbeResult.sourceFailed(member, response == null ? "连通性探测源无响应" : response.getMsg());
        }
        JSONObject data = responseData(response.getData());
        if (data == null) return ProbeResult.sourceFailed(member, "连通性探测源返回为空");
        boolean success = data.getBooleanValue("success");
        if (success) {
            recordSuccessfulProbes(member, 1);
            Integer latency = roundedMetric(data, "averageTime", 1);
            if (latency == null) {
                List<Integer> samples = numericSamples(data.getJSONArray("samples"));
                latency = average(samples);
            }
            return new ProbeResult(member, true, latency == null ? 1 : latency, null);
        }
        String detail = StringUtils.defaultIfBlank(data.getString("errorMessage"), "TCP 握手失败");
        return new ProbeResult(member, false, null, "国内探测源无法连接入口 " + endpoint + "（" + detail + "）");
    }

    GostDto sendRemoteTcpProbe(String sourceType, Long sourceId, JSONObject request, long timeoutSeconds) {
        return "node".equals(sourceType)
                ? WebSocketServer.send_msg(sourceId, request, "TcpPing", timeoutSeconds)
                : WebSocketServer.sendConnectorMsg(sourceId, request, "TcpPing", timeoutSeconds);
    }

    ProbeResult probe(Map<String, Object> member, int timeoutMs) {
        long started = System.nanoTime();
        long nodeId = number(member.get("entryNodeId")).longValue();
        // A short control-plane gap (panel restart, Agent reconnect) does not stop forwarding, so the port decides.
        if (isEntryNodeOnline(nodeId)) {
            nodeOfflineSince.remove(nodeId);
        } else {
            long now = System.currentTimeMillis();
            long offlineSince = nodeOfflineSince.computeIfAbsent(nodeId, ignored -> now);
            boolean alreadyFailed = Set.of("unhealthy", "recovering").contains(Objects.toString(member.get("status"), ""));
            if (alreadyFailed || now - offlineSince >= NODE_OFFLINE_GRACE_MS) {
                return new ProbeResult(member, false, null, "入口节点离线");
            }
        }
        String address = Objects.toString(member.get("entryAddress"));
        int port = number(member.get("entryPort")).intValue();
        String endpoint = address + ":" + port;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), timeoutMs);
            recordSuccessfulProbes(member, 1);
            int latency = (int) Math.max(1, (System.nanoTime() - started) / 1_000_000L);
            return new ProbeResult(member, true, latency, null);
        } catch (Exception e) {
            return new ProbeResult(member, false, null, probeFailureMessage(e, endpoint, timeoutMs));
        }
    }

    boolean isEntryNodeOnline(long nodeId) {
        return WebSocketServer.isNodeOnline(nodeId);
    }

    boolean isProbeNodeOnline(long nodeId) {
        return WebSocketServer.isNodeOnline(nodeId);
    }

    boolean isProbeConnectorOnline(long connectorId) {
        return WebSocketServer.isConnectorOnline(connectorId);
    }

    static String probeFailureMessage(Exception error, String endpoint, int timeoutMs) {
        String target = StringUtils.defaultIfBlank(endpoint, "未知入口");
        if (error instanceof SocketTimeoutException) {
            return "面板到入口 " + target + " 的 TCP 握手超时（" + timeoutMs + "ms）";
        }
        if (error instanceof UnknownHostException) {
            return "入口地址 " + target + " 解析失败";
        }
        String detail = StringUtils.defaultString(error == null ? null : error.getMessage()).toLowerCase(Locale.ROOT);
        if (error instanceof ConnectException && detail.contains("refused")) {
            return "入口 " + target + " 拒绝 TCP 连接（端口未监听或被防火墙拒绝）";
        }
        if (detail.contains("no route") || detail.contains("unreachable")) {
            return "面板到入口 " + target + " 无可用网络路由";
        }
        return "面板无法与入口 " + target + " 建立 TCP 连接";
    }

    private void recordSuccessfulProbes(Map<String, Object> member, int count) {
        if (member == null || count <= 0) return;
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET pending_probe_connections=pending_probe_connections+? WHERE id=?",
                count, member.get("id"));
    }

    private void updateMemberHealth(ProbeResult result, int failureThreshold, int recoveryThreshold, long now) {
        int oldFails = number(result.member().get("failCount")).intValue();
        int oldSuccess = number(result.member().get("successCount")).intValue();
        String oldStatus = Objects.toString(result.member().get("status"), "unknown");
        if (result.healthy()) {
            String status = ("unhealthy".equals(oldStatus) || "recovering".equals(oldStatus))
                    && oldSuccess + 1 < Math.max(1, recoveryThreshold) ? "recovering" : "healthy";
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET status=?,fail_count=0,success_count=?,latency_ms=?,"
                            + "last_error=NULL,last_checked_at=?,last_healthy_at=?,updated_time=? WHERE id=?",
                    status, oldSuccess + 1, result.latencyMs(), now, now, now, result.member().get("id"));
        } else {
            int failures = oldFails + 1;
            String status = failures >= failureThreshold || "recovering".equals(oldStatus)
                    ? "unhealthy" : oldStatus;
            boolean newConnectFault = "unhealthy".equals(status) && !"unhealthy".equals(oldStatus);
            boolean qualityFaultActive = isQualityDegraded(result.member());
            boolean connectCauseAlreadyCounted = qualityFaultActive
                    && "connect".equals(Objects.toString(result.member().get("lastFaultType"), ""));
            int episodeDelta = newConnectFault && !qualityFaultActive ? 1 : 0;
            int connectDelta = newConnectFault && !connectCauseAlreadyCounted ? 1 : 0;
            jdbcTemplate.update("UPDATE cross_entry_failover_member SET status=?,fail_count=?,success_count=0,latency_ms=NULL,"
                            + "last_error=?,last_checked_at=?,last_failure_at=?,fault_episode_count=fault_episode_count+?,connect_fault_count=connect_fault_count+?,"
                            + "last_fault_type=COALESCE(?,last_fault_type),last_fault_reason=COALESCE(?,last_fault_reason),"
                            + "last_fault_at=COALESCE(?,last_fault_at),updated_time=? WHERE id=?",
                    status, failures, result.error(), now, now, episodeDelta, connectDelta,
                    connectDelta > 0 ? "connect" : null,
                    connectDelta > 0 ? shorten(StringUtils.defaultIfBlank(result.error(), "入口连接失败"), 255) : null,
                    connectDelta > 0 ? now : null, now, result.member().get("id"));
        }
    }

    private void switchEntry(Map<String, Object> group, Map<String, Object> from, Map<String, Object> to, String reason, long now) {
        long groupId = number(group.get("id")).longValue();
        boolean pendingRecorded = false;
        boolean targetRejected = false;
        String expectedAddress = Objects.toString(from == null ? group.get("detachedActiveAddress") : from.get("entryAddress"), "");
        try {
            jdbcTemplate.update("INSERT INTO cross_entry_switch_pending "
                            + "(group_id,from_member_id,to_member_id,from_address,to_address,reason,phase,created_time,updated_time) "
                            + "VALUES (?,?,?,?,?,?,'applying',?,?)",
                    groupId, from == null ? null : nullableLong(from.get("id")), to.get("id"),
                    StringUtils.defaultIfBlank(expectedAddress, null), to.get("entryAddress"), shorten(reason, 255), now, now);
            pendingRecorded = true;
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='switching',updated_time=? WHERE id=?", now, groupId);
            if (from != null && ("unhealthy".equals(from.get("status")) || isQualityDegraded(from))) {
                recordSwitchTrigger(from, reason, now);
            }
            requireExpectedDnsBeforeSwitch(group, expectedAddress, groupId);
            updateCloudflareDns(group, to);
            if (bool(group.get("postSwitchVerifyEnabled"))) {
                ProbeResult targetProbe = probe(group, to, number(group.get("connectTimeoutMs")).intValue());
                if (!targetProbe.healthy() && !targetProbe.sourceFailure()) {
                    targetRejected = true;
                    jdbcTemplate.update("UPDATE cross_entry_switch_pending SET phase='rejected',updated_time=? WHERE group_id=?",
                            System.currentTimeMillis(), groupId);
                    markPostSwitchRejected(group, to, targetProbe.error(), now);
                    throw new IllegalStateException("切换后目标入口验证失败：" + targetProbe.error());
                }
            }
            String dnsDetail = "";
            if (bool(group.get("dnsVerifyEnabled"))) {
                DnsVerification dnsVerification = verifyDnsAfterSwitch(group, to);
                if (!dnsVerification.providerMatched()) {
                    throw new IllegalStateException(dnsVerification.message());
                }
                if (!dnsVerification.publicMatched()) {
                    dnsDetail = "；" + dnsVerification.message();
                }
            }
            completePendingSwitch(group, from, to, reason, dnsDetail, now);
        } catch (DnsDriftException drift) {
            // Nothing was written, so no outcome is uncertain and probing must carry on.
            jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
            handleDnsDrift(group, loadMembers(groupId), from, drift.actual, now);
        } catch (RuntimeException e) {
            String detail = shorten(e.getMessage(), 500);
            if (pendingRecorded && targetRejected) {
                try {
                    jdbcTemplate.update("UPDATE cross_entry_switch_pending SET phase='rejected',last_error=?,updated_time=? WHERE group_id=?",
                            detail, System.currentTimeMillis(), groupId);
                } catch (DataAccessException databaseError) {
                    log.error("Unable to persist rejected cross-entry switch for group {}", groupId, databaseError);
                }
            }
            try {
                String message = pendingRecorded ? shorten(detail + "；DNS 结果待核对，将自动重试", 500) : detail;
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                        message, now, now, groupId);
                addEvent(groupId, from == null ? null : nullableLong(from.get("id")), nullableLong(to.get("id")), reason,
                        "failed", message);
            } catch (DataAccessException databaseError) {
                log.error("Unable to persist failed cross-entry switch for group {}", groupId, databaseError);
            }
            if (telegramNotificationService != null) {
                telegramNotificationService.notifyCrossEntrySwitch(groupId, Objects.toString(group.get("name")),
                        Objects.toString(group.get("domain")), entryLabel(from), entryLabel(to), detail, false, now);
            }
        }
    }

    private void requireExpectedDnsBeforeSwitch(Map<String, Object> group, String expected, long groupId) {
        String actual = readProviderRecordContent(group);
        if (StringUtils.isBlank(expected) || !dnsAddressMatches(expected, actual)) {
            throw new DnsDriftException(actual);
        }
    }

    private void completePendingSwitch(Map<String, Object> group, Map<String, Object> from, Map<String, Object> to,
                                       String reason, String dnsDetail, long now) {
        long groupId = number(group.get("id")).longValue();
        Long targetId = nullableLong(to.get("id"));
        if (!Objects.equals(nullableLong(group.get("activeMemberId")), targetId)) {
            settleActiveUsage(groupId, from == null ? null : nullableLong(from.get("id")),
                    nullableLong(group.get("activeSinceAt")), now);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_member_id=?,state=?,last_error=?,detached_active_address=NULL,"
                            + "last_checked_at=?,last_switch_at=?,active_since_at=?,updated_time=? WHERE id=?",
                    targetId, "recovering".equals(to.get("status")) ? "degraded" : "healthy",
                    "recovering".equals(to.get("status")) ? "紧急使用恢复观察中的入口" : null,
                    now, now, now, now, groupId);
            group.put("activeMemberId", targetId);
            group.put("activeSinceAt", now);
            group.put("lastSwitchAt", now);
            group.put("detachedActiveAddress", null);
            addEvent(groupId, from == null ? null : nullableLong(from.get("id")), targetId, reason,
                    "success", "DNS 已切换至 " + to.get("nodeName") + " · " + to.get("entryAddress") + dnsDetail);
            if (telegramNotificationService != null) {
                telegramNotificationService.notifyCrossEntrySwitch(groupId, Objects.toString(group.get("name")),
                        Objects.toString(group.get("domain")), entryLabel(from), entryLabel(to), reason, true, now);
            }
        }
        jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
    }

    /** Returns true while an uncertain switch needs exclusive reconciliation. */
    private boolean reconcilePendingSwitch(Map<String, Object> group) {
        long groupId = number(group.get("id")).longValue();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT from_member_id AS fromMemberId,"
                + "to_member_id AS toMemberId,from_address AS fromAddress,to_address AS toAddress,reason,phase,attempts,updated_time AS updatedTime "
                + "FROM cross_entry_switch_pending WHERE group_id=?", groupId);
        if (rows.isEmpty()) return false;
        Map<String, Object> pending = rows.get(0);
        long now = System.currentTimeMillis();
        int attempts = number(pending.get("attempts")).intValue();
        Long updatedAt = nullableLong(pending.get("updatedTime"));
        long retryDelay = attempts == 0 ? 0L : Math.min(60_000L, 2_000L << Math.min(5, attempts - 1));
        if (updatedAt != null && now - updatedAt < retryDelay) {
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET last_checked_at=?,updated_time=? WHERE id=?", now, now, groupId);
            return true;
        }
        try {
            List<Map<String, Object>> members = loadMembers(groupId);
            Map<String, Object> from = memberById(members, nullableLong(pending.get("fromMemberId")));
            Map<String, Object> to = memberById(members, nullableLong(pending.get("toMemberId")));
            String actual = readProviderRecordContent(group);
            String oldAddress = Objects.toString(pending.get("fromAddress"), "");
            String newAddress = Objects.toString(pending.get("toAddress"), "");
            boolean atOld = StringUtils.isNotBlank(oldAddress) && dnsAddressMatches(oldAddress, actual);
            boolean atNew = dnsAddressMatches(newAddress, actual);
            boolean legacyConflict = "conflict".equals(pending.get("phase"));
            if (atOld && (!atNew || legacyConflict)) {
                if (from == null) {
                    // The old entry was deleted: release the row so the next pass can move DNS off it again.
                    jdbcTemplate.update("UPDATE cross_entry_failover_group SET detached_active_address=?,updated_time=? WHERE id=?", oldAddress, now, groupId);
                    group.put("detachedActiveAddress", oldAddress);
                    jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
                    return false;
                }
                restoreRecordedOldEntry(group, from, oldAddress, now);
                return false;
            }
            if (legacyConflict || !atNew) {
                jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
                return handleDnsDrift(group, members, memberById(members, nullableLong(group.get("activeMemberId"))), actual, now)
                        == DnsDriftOutcome.ADOPTED;
            }
            boolean addressUpdate = Objects.equals(nullableLong(pending.get("fromMemberId")), nullableLong(pending.get("toMemberId")))
                    && !dnsAddressMatches(oldAddress, newAddress);
            if (addressUpdate) {
                if (to == null) {
                    return redirectDeletedTarget(group, members, newAddress, now);
                }
                if (!dnsAddressMatches(oldAddress, Objects.toString(to.get("entryAddress"), ""))) {
                    if (to != null && dnsAddressMatches(newAddress, Objects.toString(to.get("entryAddress"), ""))) {
                        confirmActiveEntryAddress(groupId, to, newAddress, now);
                        return false;
                    }
                    throw new IllegalStateException("入口地址已被修改，无法自动确认 DNS");
                }
                String host = Objects.toString(to.get("entryHost"), "");
                boolean stillResolved = !"rejected".equals(pending.get("phase"))
                        && resolveCandidateAddresses(to, host, Objects.toString(group.get("recordType"), "A"))
                        .stream().anyMatch(address -> dnsAddressMatches(newAddress, address));
                boolean duplicate = members.stream().anyMatch(other -> !Objects.equals(other.get("id"), to.get("id"))
                        && dnsAddressMatches(newAddress, Objects.toString(other.get("entryAddress"), "")));
                if (!bool(to.get("enabled")) || !stillResolved || duplicate || hasAuthorizedAddressLoop(groupId, newAddress)) {
                    jdbcTemplate.update("UPDATE cross_entry_switch_pending SET phase='rejected',updated_time=? WHERE group_id=?", now, groupId);
                    if (probe(group, to, number(group.get("connectTimeoutMs")).intValue()).healthy()) {
                        updateCloudflareDns(group, to);
                        if (dnsAddressMatches(oldAddress, readProviderRecordContent(group))) {
                            restoreRecordedOldEntry(group, from, oldAddress, now);
                            setAddressRefreshError(to, "新地址已失效或存在冲突，已恢复原入口地址", now);
                            return false;
                        }
                    }
                    throw new IllegalStateException("新地址已失效或存在冲突，原入口不可用或 DNS 回退未确认");
                }
                Map<String, Object> candidate = copyMemberMap(to);
                candidate.put("entryAddress", newAddress);
                ProbeResult addressProbe = probe(group, candidate, number(group.get("connectTimeoutMs")).intValue());
                if (!addressProbe.healthy()) throw new IllegalStateException("新入口地址暂不可用，等待重新确认");
                confirmActiveEntryAddress(groupId, to, newAddress, now);
                return false;
            }
            if (to == null) {
                return redirectDeletedTarget(group, members, newAddress, now);
            }
            if (!dnsAddressMatches(newAddress, Objects.toString(to.get("entryAddress"), ""))) {
                throw new IllegalStateException("目标入口已变化或删除，无法自动确认 DNS");
            }
            boolean rejected = "rejected".equals(pending.get("phase")) || isSwitchRejected(to, now);
            ProbeResult targetProbe = rejected ? null : probe(group, to, number(group.get("connectTimeoutMs")).intValue());
            if (!rejected && (targetProbe.healthy() || targetProbe.sourceFailure())) {
                completePendingSwitch(group, from, to, Objects.toString(pending.get("reason"), "入口切换"),
                        "；DNS 超时后已核对服务商记录", now);
                return false;
            }
            if (!rejected) {
                jdbcTemplate.update("UPDATE cross_entry_switch_pending SET phase='rejected',updated_time=? WHERE group_id=?", now, groupId);
                markPostSwitchRejected(group, to, targetProbe.error(), now);
            }
            Map<String, Object> alternative = members.stream()
                    .filter(member -> bool(member.get("enabled")) && "healthy".equals(member.get("status")))
                    .filter(member -> !Objects.equals(member.get("id"), to.get("id")))
                    .filter(member -> !isSwitchRejected(member, now))
                    .filter(member -> !Objects.equals(member.get("id"), from == null ? null : from.get("id")))
                    .filter(member -> probe(group, member, number(group.get("connectTimeoutMs")).intValue()).healthy())
                    .findFirst().orElse(null);
            if (alternative != null) {
                jdbcTemplate.update("UPDATE cross_entry_switch_pending SET from_member_id=?,from_address=?,to_member_id=?,to_address=?,"
                                + "reason=?,phase='applying',attempts=0,last_error=NULL,updated_time=? WHERE group_id=?",
                        to.get("id"), newAddress, alternative.get("id"), alternative.get("entryAddress"),
                        "原目标验证失败，尝试其他健康入口", now, groupId);
                updateCloudflareDns(group, alternative);
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='switching',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                        "原目标不可用，已尝试其他健康入口，等待 DNS 核对", now, now, groupId);
                return true;
            }
            if (from == null || !bool(from.get("enabled"))
                    || !dnsAddressMatches(oldAddress, Objects.toString(from.get("entryAddress"), ""))) {
                throw new IllegalStateException("目标入口验证失败，原入口不存在或已变化；DNS 保持当前记录");
            }
            ProbeResult originalProbe = probe(group, from, number(group.get("connectTimeoutMs")).intValue());
            if (!originalProbe.healthy()) {
                throw new IllegalStateException("切换目标和原入口均不可用；DNS 保持当前记录并继续重试");
            }
            updateCloudflareDns(group, from);
            if (!dnsAddressMatches(oldAddress, readProviderRecordContent(group))) {
                throw new IllegalStateException("原入口 DNS 回退后尚未确认，将继续核对");
            }
            restoreRecordedOldEntry(group, from, oldAddress, now);
            addEvent(groupId, nullableLong(from.get("id")), nullableLong(to.get("id")), "切换后验证失败",
                    "failed", "已确认原入口可用并恢复 DNS；目标暂时不参与切换");
            return false;
        } catch (RuntimeException error) {
            String detail = shorten("DNS 切换结果待核对：" + error.getMessage(), 500);
            jdbcTemplate.update("UPDATE cross_entry_switch_pending SET attempts=attempts+1,last_error=?,updated_time=? WHERE group_id=?",
                    detail, now, groupId);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    detail, now, now, groupId);
            return true;
        }
    }

    private void restoreRecordedOldEntry(Map<String, Object> group, Map<String, Object> from, String oldAddress, long now) {
        long groupId = number(group.get("id")).longValue();
        if (from == null || !dnsAddressMatches(oldAddress, Objects.toString(from.get("entryAddress"), ""))) {
            throw new IllegalStateException("DNS 已指向原入口，但面板中的原入口不存在或地址已改变，请人工核对");
        }
        Long fromId = nullableLong(from.get("id"));
        Long activeId = nullableLong(group.get("activeMemberId"));
        if (!Objects.equals(activeId, fromId)) {
            settleActiveUsage(groupId, activeId, nullableLong(group.get("activeSinceAt")), now);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_member_id=?,active_since_at=?,state='degraded',"
                            + "last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    fromId, now, "已按 DNS 记录恢复原入口，等待重新检测", now, now, groupId);
            group.put("activeMemberId", fromId);
            group.put("activeSinceAt", now);
            addEvent(groupId, activeId, fromId, "DNS 状态核对", "success", "已按服务商记录恢复面板当前入口");
        }
        jdbcTemplate.update("DELETE FROM cross_entry_switch_pending WHERE group_id=?", groupId);
    }

    private boolean redirectDeletedTarget(Map<String, Object> group, List<Map<String, Object>> members, String currentAddress, long now) {
        Map<String, Object> alternative = members.stream()
                .filter(member -> bool(member.get("enabled")) && "healthy".equals(member.get("status")))
                .filter(member -> !isSwitchRejected(member, now))
                .filter(member -> probe(group, member, number(group.get("connectTimeoutMs")).intValue()).healthy())
                .findFirst().orElse(null);
        if (alternative == null) throw new IllegalStateException("原切换目标已删除，等待其他健康入口");
        long groupId = number(group.get("id")).longValue();
        jdbcTemplate.update("UPDATE cross_entry_switch_pending SET from_member_id=NULL,from_address=?,to_member_id=?,to_address=?,"
                        + "reason=?,phase='applying',attempts=0,last_error=NULL,updated_time=? WHERE group_id=?",
                currentAddress, alternative.get("id"), alternative.get("entryAddress"), "原目标已删除，尝试健康入口", now, groupId);
        updateCloudflareDns(group, alternative);
        return true;
    }

    private void markPostSwitchRejected(Map<String, Object> group, Map<String, Object> member, String error, long now) {
        int suppressSeconds = Math.max(60, number(group.get("postSwitchRejectSuppressSeconds")).intValue());
        long rejectedUntil = now + suppressSeconds * 1000L;
        String reason = StringUtils.defaultIfBlank(error, "切换后目标入口验证失败");
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET status='unhealthy',fail_count=fail_count+1,success_count=0,"
                        + "last_error=?,last_checked_at=?,last_failure_at=?,switch_rejected_until=?,switch_rejected_reason=?,switch_reject_count=switch_reject_count+1,"
                        + "quality_suppressed_until=CASE WHEN quality_suppressed_until IS NULL OR quality_suppressed_until < ? THEN ? ELSE quality_suppressed_until END,"
                        + "quality_suppressed_reason=?,fault_episode_count=fault_episode_count+1,connect_fault_count=connect_fault_count+1,"
                        + "last_fault_type='connect',last_fault_reason=?,last_fault_at=?,updated_time=? WHERE id=?",
                shorten(reason, 500), now, now, rejectedUntil,
                shorten(reason, 255), rejectedUntil, rejectedUntil, "切换验证失败黑名单",
                shorten(reason, 255),
                now, now, member.get("id"));
    }

    private void recordSwitchTrigger(Map<String, Object> member, String reason, long now) {
        jdbcTemplate.update("UPDATE cross_entry_failover_member SET switch_trigger_count=switch_trigger_count+1,updated_time=? WHERE id=?",
                now, member.get("id"));
    }

    /** Active-active DNS is connection selection at resolver time, not a TCP connection migrator. */
    private void updateActiveActiveGroup(Map<String, Object> group, List<Map<String, Object>> members, long now) {
        List<Map<String, Object>> healthy = members.stream()
                .filter(member -> bool(member.get("enabled")) && "healthy".equals(member.get("status")))
                .collect(Collectors.toList());
        long groupId = number(group.get("id")).longValue();
        Map<String, Object> previous = memberById(members, nullableLong(group.get("activeMemberId")));
        boolean emergency = false;
        if (healthy.isEmpty()) {
            healthy = members.stream()
                    .filter(member -> bool(member.get("enabled")) && "recovering".equals(member.get("status")))
                    .filter(member -> !isSwitchRejected(member, now))
                    .limit(1).collect(Collectors.toList());
            if (healthy.isEmpty()) {
                jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='offline',last_error='所有入口均不可用，DNS 保持上一次可用记录',last_checked_at=?,updated_time=? WHERE id=?",
                        now, now, groupId);
                return;
            }
            emergency = true;
        }
        Map<String, Object> representative = healthy.get(0);
        try {
            DnsProviderService.DnsPoolSyncResult result = syncActiveEntries(group, healthy, null);
            long enabledCount = members.stream().filter(member -> bool(member.get("enabled"))).count();
            String state = !emergency && healthy.size() == enabledCount ? "healthy" : "degraded";
            String error = emergency ? "没有稳定入口，暂时使用恢复观察中的入口" : members.stream()
                    .map(member -> Objects.toString(member.get("addressRefreshError"), ""))
                    .filter(StringUtils::isNotBlank).findFirst().orElse(null);
            if (error != null && "healthy".equals(state)) state = "degraded";
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET active_member_id=?,state=?,last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    representative.get("id"), state, error, now, now, groupId);
            if (result.created() > 0 || result.removed() > 0) {
                addEvent(groupId, previous == null ? null : nullableLong(previous.get("id")), nullableLong(representative.get("id")),
                        "入口成员已更新", "success", "健康入口 " + result.active() + " 条；新增 " + result.created() + " 条 DNS 记录，移除 " + result.removed() + " 条");
            }
        } catch (RuntimeException e) {
            String error = shorten("DNS 同步失败：" + e.getMessage(), 500);
            jdbcTemplate.update("UPDATE cross_entry_failover_group SET state='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                    error, now, now, groupId);
            addEvent(groupId, previous == null ? null : nullableLong(previous.get("id")), nullableLong(representative.get("id")),
                    "入口成员同步失败", "failed", error);
        }
    }

    private DnsProviderService.DnsPoolSyncResult syncActiveEntries(Map<String, Object> group, List<Map<String, Object>> members, String ignoredReason) {
        List<DnsProviderService.CrossEntryDnsTarget> targets = members.stream()
                .filter(member -> bool(member.get("enabled")) && !"unhealthy".equals(member.get("status")))
                .map(member -> new DnsProviderService.CrossEntryDnsTarget(number(member.get("id")).longValue(),
                        Objects.toString(member.get("entryAddress"))))
                .collect(Collectors.toList());
        return dnsProviderService.syncCrossEntryActiveRecords(nullableLong(group.get("dnsZoneId")),
                Objects.toString(group.get("recordId")), Objects.toString(group.get("domain")),
                Objects.toString(group.get("recordType")), number(group.get("ttl")).intValue(),
                number(group.get("id")).longValue(), targets,
                "客户入口迁移回滚".equals(ignoredReason));
    }

    private void updateCloudflareDns(Map<String, Object> group, Map<String, Object> member) {
        Long dnsZoneId = nullableLong(group.get("dnsZoneId"));
        if (dnsZoneId != null) {
            dnsProviderService.updateManagedRecord(dnsZoneId, Objects.toString(group.get("recordId")), Objects.toString(group.get("domain")),
                    Objects.toString(group.get("recordType")), Objects.toString(member.get("entryAddress")),
                    number(group.get("ttl")).intValue(), number(group.get("id")).longValue());
            return;
        }
        String token = crypto().decryptString(Objects.toString(group.get("apiToken")));
        HttpHeaders headers = cloudflareHeaders(token);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", group.get("recordType"));
        body.put("name", group.get("domain"));
        body.put("content", member.get("entryAddress"));
        body.put("ttl", number(group.get("ttl")).intValue());
        body.put("proxied", false);
        String url = CF_API + "/zones/" + group.get("zoneId") + "/dns_records/" + group.get("recordId");
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            if (json == null || !json.getBooleanValue("success")) throw new IllegalStateException(cloudflareError(json));
        } catch (RestClientException e) {
            throw new IllegalStateException("Cloudflare DNS 更新失败");
        }
    }

    private DnsVerification verifyDnsAfterSwitch(Map<String, Object> group, Map<String, Object> member) {
        String expected = Objects.toString(member.get("entryAddress"), "");
        String type = Objects.toString(group.get("recordType"), "A");
        String domain = Objects.toString(group.get("domain"));
        String providerContent = readProviderRecordContent(group);
        if (!dnsAddressMatches(expected, providerContent)) {
            return new DnsVerification(false, false,
                    "DNS 服务商记录确认失败：期望 " + expected + "，实际 " + StringUtils.defaultIfBlank(providerContent, "空"));
        }
        PublicDnsVerification publicDns = queryPublicDns(domain, type, expected);
        if (!publicDns.matched()) {
            return new DnsVerification(true, false, "公共 DNS 暂未全部生效：" + publicDns.detail());
        }
        return new DnsVerification(true, true, "DNS 已确认生效");
    }

    String readProviderRecordContent(Map<String, Object> group) {
        Long dnsZoneId = nullableLong(group.get("dnsZoneId"));
        String zoneId;
        String token;
        if (dnsZoneId != null) {
            DnsProviderService.ZoneAccess access = dnsProviderService.loadZoneAccess(dnsZoneId);
            zoneId = access.providerZoneId();
            token = access.token();
        } else {
            zoneId = Objects.toString(group.get("zoneId"), "");
            token = crypto().decryptString(Objects.toString(group.get("apiToken")));
        }
        String url = CF_API + "/zones/" + zoneId + "/dns_records/" + Objects.toString(group.get("recordId"));
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(cloudflareHeaders(token)), String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            if (json == null || !json.getBooleanValue("success")) throw new IllegalStateException(cloudflareError(json));
            JSONObject result = json.getJSONObject("result");
            if (result == null || !StringUtils.equalsIgnoreCase(StringUtils.removeEnd(Objects.toString(group.get("domain")), "."),
                    StringUtils.removeEnd(result.getString("name"), "."))
                    || !StringUtils.equalsIgnoreCase(Objects.toString(group.get("recordType")), result.getString("type"))
                    || result.getBooleanValue("proxied")) {
                throw new IllegalStateException("DNS 记录的域名、类型或代理状态已变化，已暂停自动覆盖");
            }
            return StringUtils.trimToEmpty(result.getString("content"));
        } catch (RestClientException e) {
            throw new IllegalStateException("Cloudflare DNS 记录确认失败");
        }
    }

    private PublicDnsVerification queryPublicDns(String domain, String type, String expected) {
        List<String> details = new ArrayList<>();
        int matched = 0;
        for (String endpoint : List.of("https://cloudflare-dns.com/dns-query", "https://dns.google/resolve")) {
            try {
                URI uri = UriComponentsBuilder.fromHttpUrl(endpoint)
                        .queryParam("name", domain).queryParam("type", type).build(true).toUri();
                HttpHeaders headers = new HttpHeaders();
                headers.setAccept(List.of(MediaType.valueOf("application/dns-json")));
                ResponseEntity<String> response = restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), String.class);
                List<String> answers = parseDnsAnswers(type, response.getBody());
                if (answers.stream().anyMatch(answer -> dnsAddressMatches(expected, answer))) matched++;
                details.add(endpointHost(endpoint) + "=" + (answers.isEmpty() ? "空" : String.join(",", answers)));
            } catch (RuntimeException e) {
                details.add(endpointHost(endpoint) + "=查询失败");
            }
        }
        return new PublicDnsVerification(matched == 2, String.join("；", details));
    }

    static boolean dnsAddressMatches(String expected, String actual) {
        try {
            return IpLiteralUtil.normalize(expected).equals(IpLiteralUtil.normalize(actual));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private List<String> parseDnsAnswers(String type, String responseBody) {
        JSONObject body = JSON.parseObject(responseBody);
        if (body == null || body.getIntValue("Status") != 0) return List.of();
        int expectedType = "AAAA".equalsIgnoreCase(type) ? 28 : 1;
        JSONArray answers = body.getJSONArray("Answer");
        if (answers == null) return List.of();
        List<String> result = new ArrayList<>();
        for (int i = 0; i < answers.size(); i++) {
            JSONObject answer = answers.getJSONObject(i);
            if (answer.getIntValue("type") != expectedType) continue;
            String value = StringUtils.removeEnd(StringUtils.trimToEmpty(answer.getString("data")), ".");
            if (StringUtils.isNotBlank(value) && !result.contains(value)) result.add(value);
        }
        return result;
    }

    private String endpointHost(String endpoint) {
        try {
            return URI.create(endpoint).getHost();
        } catch (RuntimeException e) {
            return endpoint;
        }
    }

    private String discoverRecord(String token, String zoneId, String recordId, String domain, String type) {
        if (StringUtils.isNotBlank(recordId)) return recordId.trim();
        URI uri = UriComponentsBuilder.fromHttpUrl(CF_API + "/zones/" + zoneId.trim() + "/dns_records")
                .queryParam("type", type).queryParam("name", domain).build(true).toUri();
        try {
            ResponseEntity<String> response = restTemplate.exchange(uri, HttpMethod.GET,
                    new HttpEntity<>(cloudflareHeaders(token)), String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            if (json == null || !json.getBooleanValue("success")) throw new IllegalStateException(cloudflareError(json));
            JSONArray result = json.getJSONArray("result");
            if (result == null || result.isEmpty()) throw new IllegalArgumentException("Cloudflare 中未找到该域名的 " + type + " 记录");
            return result.getJSONObject(0).getString("id");
        } catch (RestClientException e) {
            throw new IllegalStateException("Cloudflare 凭据或 Zone ID 验证失败");
        }
    }

    private boolean isManagedCreate(CrossEntryFailoverSaveDto dto) {
        return dto.getId() == null && "managed_forward".equalsIgnoreCase(dto.getCreationMode());
    }

    private boolean hasManagedResources(Long groupId) {
        if (groupId == null) return false;
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cross_entry_managed_resource WHERE group_id=?", Integer.class, groupId);
        return count != null && count > 0;
    }

    private void prepareManagedMembers(CrossEntryFailoverSaveDto dto,
                                       List<ManagedResourceDraft> createdResources) {
        List<Long> nodeIds = normalizeManagedEntryNodeIds(dto.getManagedEntryNodeIds());
        if (nodeIds.size() < 2) throw new IllegalArgumentException("托管入口容灾至少需要两个入口节点");
        if (nodeIds.size() > 10) throw new IllegalArgumentException("单个容灾组最多配置10个入口节点");

        String target = normalizeManagedTargetAddress(dto.getManagedTargetAddress());
        dto.setManagedTargetAddress(target);
        List<Node> nodes = loadAndValidateManagedEntryNodes(nodeIds, dto.getRecordType(), new HashSet<>(nodeIds));

        int publicPort = chooseManagedPublicPort(dto, nodes);
        dto.setManagedPublicPort(publicPort);
        List<Long> forwardIds = new ArrayList<>();
        for (Node node : nodes) {
            forwardIds.add(createManagedResource(node, dto.getName().trim(), target, publicPort,
                    dto.getManagedPortMode(), dto.getManagedProtocolMode(), createdResources));
        }
        dto.setMemberForwardIds(forwardIds);
    }

    private void prepareManagedMemberEdit(CrossEntryFailoverSaveDto dto,
                                          List<ManagedResourceDraft> createdResources,
                                          List<ManagedResourceDraft> removedResources) {
        if (!"managed_forward".equals(dto.getCreationMode())) {
            throw new IllegalArgumentException("托管入口创建方式不能在编辑时切换");
        }
        List<ManagedResourceState> stored = loadManagedResourceStates(dto.getId());
        if (stored.isEmpty()) throw new IllegalArgumentException("托管资源记录不存在，请删除后重新创建");

        ManagedResourceState spec = stored.get(0);
        assertManagedResourceSpecConsistent(stored, spec);
        assertManagedFixedSettingsUnchanged(dto, spec);
        dto.setManagedTargetAddress(spec.targetAddress());
        dto.setManagedPublicPort(spec.publicPort());
        dto.setManagedPortMode(spec.portMode());
        dto.setManagedProtocolMode(spec.protocolMode());

        List<Long> nodeIds = normalizeManagedEntryNodeIds(dto.getManagedEntryNodeIds());
        if (nodeIds.isEmpty() && dto.getMemberForwardIds() != null && !dto.getMemberForwardIds().isEmpty()) {
            nodeIds = nodeIdsFromManagedForwards(stored, dto.getMemberForwardIds());
        }
        if (nodeIds.size() < 2) throw new IllegalArgumentException("托管入口容灾至少需要两个入口节点");
        if (nodeIds.size() > 10) throw new IllegalArgumentException("单个容灾组最多配置10个入口节点");

        Map<Long, ManagedResourceState> byNode = new LinkedHashMap<>();
        for (ManagedResourceState resource : stored) {
            if (byNode.put(resource.entryNodeId(), resource) != null) {
                throw new IllegalArgumentException("托管入口节点存在重复资源，请删除后重新创建");
            }
        }

        Set<Long> newNodeIds = nodeIds.stream()
                .filter(nodeId -> !byNode.containsKey(nodeId))
                .collect(Collectors.toSet());
        List<Node> nodes = loadAndValidateManagedEntryNodes(nodeIds, dto.getRecordType(), newNodeIds);
        List<Node> newNodes = nodes.stream()
                .filter(node -> newNodeIds.contains(node.getId()))
                .collect(Collectors.toList());
        if (!newNodes.isEmpty()) {
            ManagedPortAvailability availability = managedPortAvailability(newNodes, spec.publicPort(), spec.protocolMode());
            if (!availability.available()) {
                throw new IllegalArgumentException("新增入口公共端口 " + spec.publicPort() + " 不可用：" + availability.reason());
            }
        }

        Set<Long> desiredNodeIds = new HashSet<>(nodeIds);
        List<Long> forwardIds = new ArrayList<>();
        for (Node node : nodes) {
            ManagedResourceState existing = byNode.get(node.getId());
            if (existing == null) {
                if (hasAuthorizedSourceDependents(dto.getId())) {
                    TransactionTemplate independent = new TransactionTemplate(transactionManager);
                    independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    Long forwardId = independent.execute(status -> createManagedResource(node, dto.getName().trim(),
                            spec.targetAddress(), spec.publicPort(), spec.portMode(), spec.protocolMode(), createdResources));
                    forwardIds.add(forwardId);
                    ManagedResourceDraft draft = createdResources.get(createdResources.size() - 1);
                    managedCleanupService.enqueue(List.of(new CrossEntryManagedCleanupService.Item(
                                    dto.getId(), draft.forwardId, draft.tunnelId, draft.entryNodeId, draft.targetAddress,
                                    draft.publicPort, draft.portMode, draft.protocolMode, draft.createdTunnel)),
                            MIGRATION_PREPARE_CLEANUP_REASON);
                    draft.provisional = true;
                } else {
                    forwardIds.add(createManagedResource(node, dto.getName().trim(), spec.targetAddress(), spec.publicPort(),
                            spec.portMode(), spec.protocolMode(), createdResources));
                }
            } else {
                forwardIds.add(existing.forwardId());
            }
        }
        stored.stream()
                .filter(resource -> !desiredNodeIds.contains(resource.entryNodeId()))
                .map(this::toManagedResourceDraft)
                .forEach(removedResources::add);
        dto.setMemberForwardIds(forwardIds);
    }

    private List<ManagedResourceState> loadManagedResourceStates(Long groupId) {
        return jdbcTemplate.queryForList(
                        "SELECT mr.forward_id AS forwardId,mr.tunnel_id AS tunnelId,mr.entry_node_id AS entryNodeId,"
                                + "mr.target_address AS targetAddress,mr.public_port AS publicPort,"
                                + "mr.port_mode AS portMode,mr.protocol_mode AS protocolMode,mr.created_tunnel AS createdTunnel,m.priority "
                                + "FROM cross_entry_managed_resource mr "
                                + "LEFT JOIN cross_entry_failover_member m ON m.group_id=mr.group_id AND m.forward_id=mr.forward_id "
                        + "WHERE mr.group_id=? AND mr.cleanup_state='active' ORDER BY COALESCE(m.priority,999),mr.id", groupId)
                .stream()
                .map(row -> new ManagedResourceState(
                        number(row.get("forwardId")).longValue(),
                        nullableLong(row.get("tunnelId")),
                        number(row.get("entryNodeId")).longValue(),
                        normalizeManagedTargetAddress(Objects.toString(row.get("targetAddress"), "")),
                        number(row.get("publicPort")).intValue(),
                        StringUtils.lowerCase(Objects.toString(row.get("portMode"), "auto"), Locale.ROOT),
                        StringUtils.lowerCase(Objects.toString(row.get("protocolMode"), "tcp"), Locale.ROOT),
                        bool(row.get("createdTunnel"))))
                .collect(Collectors.toList());
    }

    private void assertManagedResourceSpecConsistent(List<ManagedResourceState> resources, ManagedResourceState spec) {
        for (ManagedResourceState resource : resources) {
            if (!resource.targetAddress().equalsIgnoreCase(spec.targetAddress())
                    || resource.publicPort() != spec.publicPort()
                    || !resource.portMode().equals(spec.portMode())
                    || !resource.protocolMode().equals(spec.protocolMode())) {
                throw new IllegalArgumentException("托管资源的落地目标、公共端口或协议不一致，请删除后重新创建");
            }
        }
    }

    private void assertManagedFixedSettingsUnchanged(CrossEntryFailoverSaveDto dto, ManagedResourceState spec) {
        String requestedTarget = StringUtils.trimToNull(dto.getManagedTargetAddress());
        if (requestedTarget != null && !normalizeManagedTargetAddress(requestedTarget).equalsIgnoreCase(spec.targetAddress())) {
            throw new IllegalArgumentException("托管落地目标不能在编辑时修改，请删除后重新创建");
        }
        if (dto.getManagedPublicPort() != null && dto.getManagedPublicPort() != spec.publicPort()) {
            throw new IllegalArgumentException("托管公共端口不能在编辑时修改，请删除后重新创建");
        }
        String requestedProtocol = StringUtils.lowerCase(StringUtils.defaultIfBlank(dto.getManagedProtocolMode(), spec.protocolMode()), Locale.ROOT);
        if (!requestedProtocol.equals(spec.protocolMode())) {
            throw new IllegalArgumentException("托管转发协议不能在编辑时修改，请删除后重新创建");
        }
    }

    private List<Long> nodeIdsFromManagedForwards(List<ManagedResourceState> stored, List<Long> requestedForwardIds) {
        Map<Long, ManagedResourceState> byForward = stored.stream()
                .collect(Collectors.toMap(ManagedResourceState::forwardId, resource -> resource, (first, ignored) -> first, LinkedHashMap::new));
        List<Long> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (Long forwardId : requestedForwardIds) {
            if (forwardId == null) continue;
            ManagedResourceState resource = byForward.get(forwardId);
            if (resource == null) throw new IllegalArgumentException("托管入口只能引用本组自动创建的转发");
            if (!seen.add(resource.entryNodeId())) throw new IllegalArgumentException("托管入口节点不能重复");
            result.add(resource.entryNodeId());
        }
        return result;
    }

    private List<Long> normalizeManagedEntryNodeIds(List<Long> rawIds) {
        List<Long> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        if (rawIds == null) return result;
        for (Long id : rawIds) {
            if (id == null) continue;
            if (!seen.add(id)) throw new IllegalArgumentException("托管入口节点不能重复");
            result.add(id);
        }
        return result;
    }

    private List<Node> loadAndValidateManagedEntryNodes(List<Long> nodeIds, String recordType, Set<Long> requireOnlineNodeIds) {
        List<Node> nodes = new ArrayList<>();
        Set<String> addresses = new HashSet<>();
        for (Long nodeId : nodeIds) {
            Node node = nodeService.getNodeById(nodeId);
            if (node == null) throw new IllegalArgumentException("托管入口节点不存在：" + nodeId);
            if (requireOnlineNodeIds.contains(nodeId) && !WebSocketServer.isNodeOnline(nodeId)) {
                throw new IllegalArgumentException("托管入口节点离线：" + node.getName());
            }
            String host = nodeAddress(node);
            List<String> syncedAddresses = findSyncedNodeDdnsAddresses(node.getId(), recordType);
            if (StringUtils.isBlank(host) && syncedAddresses.isEmpty()) {
                throw new IllegalArgumentException("入口节点缺少公网地址：" + node.getName());
            }
            String address = !syncedAddresses.isEmpty() ? syncedAddresses.get(0) : resolveAddress(host, recordType);
            if (!addresses.add(address)) throw new IllegalArgumentException("托管入口节点不能使用相同的公网 IP：" + address);
            nodes.add(node);
        }
        return nodes;
    }

    private Long createManagedResource(Node node, String groupName, String target, int publicPort,
                                       String portMode, String protocolMode,
                                       List<ManagedResourceDraft> createdResources) {
        DirectTunnelResult tunnel = ensureManagedDirectTunnel(node);
        ManagedResourceDraft draft = new ManagedResourceDraft(
                tunnel.tunnel().getId(), node.getId(), tunnel.created(), target, publicPort, portMode, protocolMode);
        createdResources.add(draft);

        ForwardDto forward = new ForwardDto();
        forward.setName(groupName + " · " + node.getName());
        forward.setTunnelId(tunnel.tunnel().getId().intValue());
        forward.setRemoteAddr(target);
        forward.setInPort(publicPort);
        forward.setProtocolMode(protocolMode);
        forward.setRouteBalanceStrategy("round");
        R result = createManagedForward(node, forward, publicPort, target);
        if (result.getCode() != 0) {
            throw new IllegalStateException(result.getMsg());
        }
        Long forwardId = extractId(result.getData());
        if (forwardId == null) {
            throw new IllegalStateException("节点 " + node.getName() + " 的托管转发已返回成功，但未能读取转发 ID");
        }
        draft.forwardId = forwardId;
        return forwardId;
    }

    private R createManagedForward(Node node, ForwardDto forward, int publicPort, String target) {
        try {
            R result = forwardService.createForward(forward);
            if (result == null) {
                return R.err(managedForwardFailurePrefix(node, publicPort, target) + "转发服务返回空结果");
            }
            if (result.getCode() != 0) {
                return R.err(managedForwardFailurePrefix(node, publicPort, target)
                        + StringUtils.defaultIfBlank(result.getMsg(), "转发服务未返回失败原因"));
            }
            return result;
        } catch (RuntimeException e) {
            log.warn("托管入口容灾创建转发异常 nodeId={} nodeName={} port={} target={}",
                    node.getId(), node.getName(), publicPort, target, e);
            return R.err(managedForwardFailurePrefix(node, publicPort, target)
                    + StringUtils.defaultIfBlank(e.getMessage(), e.getClass().getSimpleName()));
        }
    }

    private String managedForwardFailurePrefix(Node node, int publicPort, String target) {
        return "节点 " + node.getName() + " 创建托管转发失败（公共端口 " + publicPort
                + "，落地 " + target + "）：";
    }

    private int chooseManagedPublicPort(CrossEntryFailoverSaveDto dto, List<Node> nodes) {
        if ("custom".equals(dto.getManagedPortMode())) {
            int port = dto.getManagedPublicPort();
            ManagedPortAvailability availability = managedPortAvailability(nodes, port, dto.getManagedProtocolMode());
            if (!availability.available()) {
                throw new IllegalArgumentException("自定义公共端口 " + port + " 不可用：" + availability.reason());
            }
            return port;
        }
        int start = dto.getManagedPortRangeStart();
        int end = dto.getManagedPortRangeEnd();
        String firstFailure = "";
        String lastFailure = "";
        for (int port = start; port <= end; port++) {
            ManagedPortAvailability availability = managedPortAvailability(nodes, port, dto.getManagedProtocolMode());
            if (availability.available()) return port;
            if (availability.fatal()) {
                throw new IllegalArgumentException("无法自动选择公共端口：" + availability.reason());
            }
            String reason = "端口 " + port + "：" + availability.reason();
            if (firstFailure.isEmpty()) firstFailure = reason;
            lastFailure = reason;
        }
        String detail = firstFailure.equals(lastFailure)
                ? firstFailure
                : firstFailure + "；最后检查：" + lastFailure;
        throw new IllegalArgumentException("指定端口范围 " + start + "-" + end
                + " 内没有找到所有入口都空闲的公共端口；" + detail);
    }

    private ManagedPortAvailability managedPortAvailability(List<Node> nodes, int port, String protocolMode) {
        for (Node node : nodes) {
            String ledgerConflict = ledgerPortConflictReason(node, port);
            if (StringUtils.isNotBlank(ledgerConflict)) {
                return new ManagedPortAvailability(false, ledgerConflict, false);
            }
            AgentPortCheckUtil.Result agentResult = managedPortAvailabilityByAgent(node, port, protocolMode);
            if (!agentResult.isAvailable()) {
                String conflicts = agentResult.getConflicts() == null || agentResult.getConflicts().isEmpty()
                        ? ""
                        : "：" + String.join("；", agentResult.getConflicts());
                String message = "节点 " + node.getName() + " 真实端口检查失败，"
                        + agentResult.getMessage() + conflicts;
                boolean fatal = StringUtils.defaultString(agentResult.getMessage()).contains("系统端口检查失败");
                return new ManagedPortAvailability(false, message, fatal);
            }
        }
        return new ManagedPortAvailability(true, "所有入口节点均空闲", false);
    }

    private String ledgerPortConflictReason(Node node, int port) {
        try {
            PortLedgerQueryDto query = new PortLedgerQueryDto();
            query.setNodeId(node.getId());
            query.setPort(port);
            Object rawEntries = portLedgerService.list(query).get("entries");
            if (rawEntries instanceof List<?> entries) {
                for (Object raw : entries) {
                    if (!(raw instanceof PortLedgerEntryDto entry)) continue;
                    Integer start = entry.getPortStart();
                    Integer end = entry.getPortEnd();
                    if (start != null && end != null && port >= start && port <= end) {
                        String owner = StringUtils.defaultIfBlank(entry.getResourceName(), entry.getType());
                        return "节点 " + node.getName() + " 的端口账本已占用 " + port
                                + (StringUtils.isBlank(owner) ? "" : "（" + owner + "）");
                    }
                }
            }
            Integer managed = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM cross_entry_managed_resource WHERE entry_node_id=? AND public_port=?",
                    Integer.class, node.getId(), port);
            return managed != null && managed > 0
                    ? "节点 " + node.getName() + " 已有托管入口容灾占用公共端口 " + port
                    : "";
        } catch (DataAccessException e) {
            throw new IllegalStateException("读取节点 " + node.getName() + " 端口账本失败");
        }
    }

    private AgentPortCheckUtil.Result managedPortAvailabilityByAgent(Node node, int port, String protocolMode) {
        List<AgentPortCheckUtil.Check> checks = new ArrayList<>();
        if ("tcp".equals(protocolMode) || "tcp_udp".equals(protocolMode)) {
            checks.add(new AgentPortCheckUtil.Check("tcp", "", port));
        }
        if ("tcp_udp".equals(protocolMode)) {
            checks.add(new AgentPortCheckUtil.Check("udp", "", port));
        }
        return AgentPortCheckUtil.check(node, checks);
    }

    private DirectTunnelResult ensureManagedDirectTunnel(Node node) {
        Integer roleId = JwtUtil.getRoleIdFromToken();
        Integer userId = JwtUtil.getUserIdFromToken();
        List<Long> existingIds = jdbcTemplate.query(
                "SELECT id FROM tunnel WHERE type=1 AND status=1 AND in_node_id=? "
                        + "AND (owner_user_id=? OR ?=0) ORDER BY id",
                (rs, rowNum) -> rs.getLong(1), node.getId(), userId, roleId == null ? -1 : roleId);
        for (Long existingId : existingIds) {
            Tunnel existing = tunnelService.getById(existingId);
            if (existing != null) return new DirectTunnelResult(existing, false);
        }

        TunnelDto tunnelDto = new TunnelDto();
        tunnelDto.setName("托管入口-" + node.getName() + "-" + Long.toHexString(System.nanoTime()));
        tunnelDto.setInNodeId(node.getId());
        tunnelDto.setType(1);
        tunnelDto.setFlow(1);
        tunnelDto.setTrafficRatio(BigDecimal.ONE);
        tunnelDto.setTcpListenAddr("0.0.0.0");
        tunnelDto.setUdpListenAddr("0.0.0.0");
        R result = tunnelService.createTunnel(tunnelDto);
        if (result.getCode() != 0) {
            throw new IllegalStateException("节点 " + node.getName() + " 的内部直连隧道创建失败：" + result.getMsg());
        }
        Long tunnelId = extractId(result.getData());
        if (tunnelId == null) {
            tunnelId = jdbcTemplate.queryForObject("SELECT id FROM tunnel WHERE name=? ORDER BY id DESC LIMIT 1",
                    Long.class, tunnelDto.getName());
        }
        Tunnel created = tunnelId == null ? null : tunnelService.getById(tunnelId);
        if (created == null) throw new IllegalStateException("内部直连隧道创建成功，但未能读取隧道记录");
        return new DirectTunnelResult(created, true);
    }

    private String normalizeManagedTargetAddress(String raw) {
        String value = StringUtils.trimToEmpty(raw);
        if (value.isEmpty() || value.contains(",") || value.matches(".*\\s+.*")) {
            throw new IllegalArgumentException("落地目标必须填写单个 IP 或域名加端口");
        }
        String host;
        String portText;
        if (value.startsWith("[")) {
            int end = value.indexOf("]:");
            if (end <= 1) throw new IllegalArgumentException("IPv6 落地目标必须使用 [IPv6]:端口 格式");
            host = value.substring(1, end);
            portText = value.substring(end + 2);
            value = "[" + host + "]:" + portText;
        } else {
            int separator = value.lastIndexOf(':');
            if (separator <= 0 || separator != value.indexOf(':')) {
                throw new IllegalArgumentException("落地目标必须使用 IP:端口 或域名:端口格式；IPv6 请加方括号");
            }
            host = value.substring(0, separator);
            portText = value.substring(separator + 1);
        }
        if (StringUtils.isBlank(host) || host.contains("/") || !portText.matches("\\d+")) {
            throw new IllegalArgumentException("落地目标格式不正确");
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("落地端口必须是 1-65535");
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("落地端口必须是 1-65535");
        return value;
    }

    private String nodeAddress(Node node) {
        return StringUtils.defaultIfBlank(StringUtils.trimToNull(node.getServerIp()), StringUtils.trimToNull(node.getIp()));
    }

    private Long extractId(Object data) {
        if (data instanceof Number number) return number.longValue();
        if (data instanceof Map<?, ?> map) {
            Object id = map.get("id");
            if (id == null) id = map.get("forwardId");
            if (id instanceof Number number) return number.longValue();
            if (id != null) {
                try {
                    return Long.parseLong(id.toString());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private void persistManagedResources(Long groupId, List<ManagedResourceDraft> resources) {
        long now = System.currentTimeMillis();
        for (ManagedResourceDraft resource : resources) {
            if (resource.forwardId == null) continue;
            jdbcTemplate.update("INSERT INTO cross_entry_managed_resource "
                            + "(group_id,forward_id,tunnel_id,entry_node_id,target_address,public_port,port_mode,protocol_mode,created_tunnel,created_time) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?)",
                    groupId, resource.forwardId, resource.tunnelId, resource.entryNodeId, resource.targetAddress,
                    resource.publicPort, resource.portMode, resource.protocolMode, resource.createdTunnel, now);
        }
    }

    private int cleanupManagedResources(List<ManagedResourceDraft> resources) {
        int failures = 0;
        List<ManagedResourceDraft> reverse = new ArrayList<>(resources);
        Collections.reverse(reverse);
        for (ManagedResourceDraft resource : reverse) {
            if (resource.deferCleanup) { failures++; continue; }
            boolean forwardRemoved = resource.forwardId == null;
            if (resource.forwardId != null) {
                jdbcTemplate.update("DELETE FROM cross_entry_failover_member WHERE forward_id=?", resource.forwardId);
                try {
                    R result = forwardService.deleteManagedForward(resource.forwardId);
                    forwardRemoved = result.getCode() == 0 || isMissingResource(result.getMsg());
                    if (!forwardRemoved) failures++;
                } catch (RuntimeException e) {
                    failures++;
                    log.warn("托管转发 {} 清理失败：{}", resource.forwardId, e.getMessage());
                }
            }
            if (resource.createdTunnel && resource.tunnelId != null && forwardRemoved) {
                try {
                    R result = tunnelService.deleteTunnel(resource.tunnelId);
                    if (result.getCode() != 0 && !isMissingResource(result.getMsg())) failures++;
                } catch (RuntimeException e) {
                    failures++;
                    log.warn("托管隧道 {} 清理失败：{}", resource.tunnelId, e.getMessage());
                }
            }
        }
        return failures;
    }

    private int cleanupPersistedManagedResources(Long groupId, List<Map<String, Object>> rows) {
        int failures = 0;
        for (Map<String, Object> row : rows) {
            ManagedResourceDraft resource = managedResourceDraft(row);
            failures += cleanupManagedResourceRow(groupId, resource, "容灾组已删除");
        }
        return failures;
    }

    private int cleanupRemovedManagedResources(Long groupId, List<ManagedResourceDraft> resources) {
        int failures = 0;
        for (ManagedResourceDraft resource : resources) {
            failures += cleanupManagedResourceRow(groupId, resource, "入口已从容灾组移除");
        }
        return failures;
    }

    private ManagedResourceDraft managedResourceDraft(Map<String, Object> row) {
        ManagedResourceDraft draft = new ManagedResourceDraft(
                nullableLong(row.get("tunnelId")), nullableLong(row.get("entryNodeId")),
                bool(row.get("createdTunnel")), Objects.toString(row.get("targetAddress"), null),
                row.get("publicPort") == null ? 0 : number(row.get("publicPort")).intValue(),
                Objects.toString(row.get("portMode"), "auto"),
                Objects.toString(row.get("protocolMode"), "tcp"));
        draft.forwardId = nullableLong(row.get("forwardId"));
        return draft;
    }

    private int cleanupManagedResourceRow(Long groupId, ManagedResourceDraft resource, String reason) {
        if (resource.forwardId == null && !resource.createdTunnel) return 0;
        if (sourceMigrationService != null && sourceMigrationService.hasBindingsOnNode(groupId, resource.entryNodeId)) {
            markManagedResourcePending(groupId, resource, "等待客户旧入口完成退役");
            return 0;
        }
        markManagedResourcePending(groupId, resource, reason);
        int failures = cleanupManagedResources(List.of(resource));
        if (failures == 0) {
            jdbcTemplate.update("DELETE FROM cross_entry_managed_resource WHERE group_id=? AND forward_id=?",
                    groupId, resource.forwardId);
            return 0;
        }
        jdbcTemplate.update("UPDATE cross_entry_managed_resource SET cleanup_state='cleanup_pending',"
                        + "cleanup_last_error=?,cleanup_last_at=? WHERE group_id=? AND forward_id=?",
                "托管转发或隧道清理失败，等待自动重试", System.currentTimeMillis(), groupId, resource.forwardId);
        return 1;
    }

    private void markManagedResourcePending(Long groupId, ManagedResourceDraft resource, String reason) {
        jdbcTemplate.update("UPDATE cross_entry_managed_resource SET cleanup_state='cleanup_pending',"
                        + "cleanup_attempts=cleanup_attempts+1,cleanup_last_error=?,cleanup_last_at=? "
                        + "WHERE group_id=? AND forward_id=?",
                reason, System.currentTimeMillis(), groupId, resource.forwardId);
    }

    private ManagedResourceDraft toManagedResourceDraft(ManagedResourceState resource) {
        ManagedResourceDraft draft = new ManagedResourceDraft(
                resource.tunnelId(), resource.entryNodeId(), resource.createdTunnel(), resource.targetAddress(),
                resource.publicPort(), resource.portMode(), resource.protocolMode());
        draft.forwardId = resource.forwardId();
        return draft;
    }

    private boolean isMissingResource(String message) {
        String value = StringUtils.defaultString(message);
        return value.contains("不存在") || value.contains("not found");
    }

    private List<Map<String, Object>> loadAndValidateForwards(List<Long> ids, String recordType) {
        List<Long> distinctIds = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().collect(Collectors.toList());
        if (distinctIds.size() < 2) throw new IllegalArgumentException("跨入口容灾至少需要两个入口转发");
        if (distinctIds.size() > 10) throw new IllegalArgumentException("单个容灾组最多配置10个入口");
        String placeholders = distinctIds.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT f.id,f.name,f.tunnel_id AS tunnelId,f.in_port AS inPort,f.status,"
                        + "COALESCE(f.protocol_mode,'tcp') AS protocolMode,t.in_node_id AS inNodeId,"
                        + "COALESCE(NULLIF(n.server_ip,''),n.ip,t.in_ip) AS entryHost,COALESCE(n.name,CONCAT('节点',t.in_node_id)) AS nodeName,"
                        + "a.provider AS assetProvider,a.asn AS assetAsn "
                        + "FROM forward f JOIN tunnel t ON t.id=f.tunnel_id LEFT JOIN node n ON n.id=t.in_node_id "
                        + "LEFT JOIN server_asset a ON a.node_id=t.in_node_id WHERE f.id IN (" + placeholders + ") FOR UPDATE",
                distinctIds.toArray());
        Map<Long, Map<String, Object>> byId = rows.stream().collect(Collectors.toMap(row -> number(row.get("id")).longValue(), row -> row));
        List<Map<String, Object>> ordered = new ArrayList<>();
        Set<Long> nodeIds = new HashSet<>();
        Set<String> entryAddresses = new HashSet<>();
        Integer port = null;
        for (Long id : distinctIds) {
            Map<String, Object> row = byId.get(id);
            if (row == null || number(row.get("status")).intValue() != 1) throw new IllegalArgumentException("所选转发不存在或已暂停");
            if (!Set.of("tcp", "tcp_udp").contains(Objects.toString(row.get("protocolMode"), "tcp"))) {
                throw new IllegalArgumentException("跨入口快速检测暂不支持仅 UDP 转发");
            }
            int currentPort = number(row.get("inPort")).intValue();
            if (port == null) port = currentPort;
            else if (port != currentPort) throw new IllegalArgumentException("所有入口必须使用相同的公网端口");
            long nodeId = number(row.get("inNodeId")).longValue();
            if (!nodeIds.add(nodeId)) throw new IllegalArgumentException("每个候选入口必须来自不同节点");
            String host = Objects.toString(row.get("entryHost"), "").trim();
            List<String> syncedAddresses = findSyncedNodeDdnsAddresses(nodeId, recordType);
            if (host.isEmpty() && syncedAddresses.isEmpty()) {
                throw new IllegalArgumentException("入口节点缺少公网地址：" + row.get("nodeName"));
            }
            String address = !syncedAddresses.isEmpty() ? syncedAddresses.get(0) : resolveAddress(host, recordType);
            if (!entryAddresses.add(address)) throw new IllegalArgumentException("候选入口必须使用不同的公网 IP");
            row.put("entryAddress", address);
            row.put("topologySignature", CrossEntryTopology.signature(address,
                    Objects.toString(row.get("assetProvider"), ""),
                    Objects.toString(row.get("assetAsn"), ""),
                    Objects.toString(row.get("nodeName"), "") + " " + Objects.toString(row.get("name"), "")));
            ordered.add(row);
        }
        return ordered;
    }

    String resolveAddress(String host, String recordType) {
        return resolveAddresses(host, recordType).get(0);
    }

    private void normalizeAndValidate(CrossEntryFailoverSaveDto dto, boolean existingManaged) {
        dto.setDomain(dto.getDnsZoneId() == null
                ? StringUtils.lowerCase(StringUtils.trim(dto.getDomain()), Locale.ROOT)
                : dnsProviderService.normalizeDomain(dto.getDnsZoneId(), dto.getDomain()));
        dto.setRecordType(StringUtils.upperCase(StringUtils.defaultIfBlank(dto.getRecordType(), "A"), Locale.ROOT));
        if (!dto.getDomain().matches("(?i)^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")) {
            throw new IllegalArgumentException("业务域名格式不正确");
        }
        if (dto.getExpiresAt() != null && dto.getExpiresAt() <= System.currentTimeMillis()) {
            throw new IllegalArgumentException("链接到期时间必须晚于当前时间；续期请设置新的时间，永久使用请清空此项");
        }
        if (!Set.of("A", "AAAA").contains(dto.getRecordType())) throw new IllegalArgumentException("记录类型仅支持 A 或 AAAA");
        String creationMode = StringUtils.lowerCase(
                StringUtils.defaultIfBlank(dto.getCreationMode(), "existing_forward"), Locale.ROOT);
        if (!Set.of("existing_forward", "managed_forward").contains(creationMode)) {
            throw new IllegalArgumentException("入口创建方式不正确");
        }
        dto.setCreationMode(creationMode);
        if ("managed_forward".equals(creationMode)) {
            if (StringUtils.isNotBlank(dto.getManagedTargetAddress()) || !existingManaged) {
                dto.setManagedTargetAddress(normalizeManagedTargetAddress(dto.getManagedTargetAddress()));
            }
            String portMode = StringUtils.lowerCase(
                    StringUtils.defaultIfBlank(dto.getManagedPortMode(), "auto"), Locale.ROOT);
            if (!Set.of("auto", "custom").contains(portMode)) {
                throw new IllegalArgumentException("托管公共端口模式不正确");
            }
            dto.setManagedPortMode(portMode);
            String protocolMode = StringUtils.lowerCase(
                    StringUtils.defaultIfBlank(dto.getManagedProtocolMode(), "tcp"), Locale.ROOT);
            if (!Set.of("tcp", "tcp_udp").contains(protocolMode)) {
                throw new IllegalArgumentException("托管转发协议不正确");
            }
            dto.setManagedProtocolMode(protocolMode);
            dto.setManagedPortRangeStart(clamp(dto.getManagedPortRangeStart(), 1, 65535));
            dto.setManagedPortRangeEnd(clamp(dto.getManagedPortRangeEnd(), 1, 65535));
            if (dto.getManagedPortRangeEnd() < dto.getManagedPortRangeStart()) {
                throw new IllegalArgumentException("自动端口范围结束端口不能小于起始端口");
            }
            if ("custom".equals(portMode)) {
                if (dto.getManagedPublicPort() == null && !existingManaged) {
                    throw new IllegalArgumentException("请填写自定义公共端口");
                }
                if (dto.getManagedPublicPort() != null) {
                    dto.setManagedPublicPort(clamp(dto.getManagedPublicPort(), 1, 65535));
                }
            }
        }
        dto.setTtl(clamp(dto.getTtl(), 60, 86400));
        dto.setProbeSourceType(StringUtils.lowerCase(StringUtils.defaultIfBlank(dto.getProbeSourceType(), "panel"), Locale.ROOT));
        if (!Set.of("panel", "node", "connector").contains(dto.getProbeSourceType())) {
            throw new IllegalArgumentException("连通性探测源类型不正确");
        }
        if (!"panel".equals(dto.getProbeSourceType()) && dto.getProbeSourceId() == null) {
            throw new IllegalArgumentException("请选择连通性探测源");
        }
        if ("node".equals(dto.getProbeSourceType())) {
            Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM node WHERE id=?", Integer.class, dto.getProbeSourceId());
            if (count == null || count == 0) throw new IllegalArgumentException("连通性探测节点不存在");
        }
        if ("connector".equals(dto.getProbeSourceType())) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM internal_connector WHERE id=? AND status=1 AND connector_role='service'",
                    Integer.class, dto.getProbeSourceId());
            if (count == null || count == 0) throw new IllegalArgumentException("连通性探测 Connector 不存在");
        }
        if ("panel".equals(dto.getProbeSourceType())) dto.setProbeSourceId(null);
        dto.setProbeIntervalMs(clamp(dto.getProbeIntervalMs(), 1000, 60000));
        dto.setConnectTimeoutMs(clamp(dto.getConnectTimeoutMs(), 300, 10000));
        if (dto.getConnectTimeoutMs() >= dto.getProbeIntervalMs()) dto.setConnectTimeoutMs(Math.max(300, dto.getProbeIntervalMs() - 200));
        dto.setFailureThreshold(clamp(dto.getFailureThreshold(), 1, 10));
        dto.setRecoveryThreshold(clamp(dto.getRecoveryThreshold(), 2, 20));
        dto.setCooldownSeconds(clamp(dto.getCooldownSeconds(), 10, 3600));
        String routingMode = StringUtils.lowerCase(StringUtils.defaultIfBlank(dto.getRoutingMode(), "failover"), Locale.ROOT);
        if (!Set.of("failover", "active_active").contains(routingMode)) throw new IllegalArgumentException("入口模式不正确");
        if ("active_active".equals(routingMode) && dto.getDnsZoneId() == null) {
            throw new IllegalArgumentException("多入口同时运行需要使用面板管理的 Cloudflare Zone");
        }
        dto.setRoutingMode(routingMode);
        dto.setAutoFailback(Boolean.TRUE.equals(dto.getAutoFailback()));
        dto.setEnabled(!Boolean.FALSE.equals(dto.getEnabled()));
        dto.setQualityEnabled(Boolean.TRUE.equals(dto.getQualityEnabled()));
        if ("active_active".equals(routingMode)) dto.setQualityEnabled(false);
        dto.setTcpLatencySelectionEnabled(Boolean.TRUE.equals(dto.getTcpLatencySelectionEnabled()));
        if ("active_active".equals(routingMode)) dto.setTcpLatencySelectionEnabled(false);
        dto.setQualityProbeSourceType(StringUtils.lowerCase(StringUtils.defaultIfBlank(dto.getQualityProbeSourceType(), "panel"), Locale.ROOT));
        if (!Set.of("panel", "node", "connector").contains(dto.getQualityProbeSourceType())) {
            throw new IllegalArgumentException("质量探测源类型不正确");
        }
        boolean detailedProbeEnabled = dto.getQualityEnabled() || dto.getTcpLatencySelectionEnabled();
        if (detailedProbeEnabled && !"panel".equals(dto.getQualityProbeSourceType()) && dto.getQualityProbeSourceId() == null) {
            throw new IllegalArgumentException("请选择质量探测源");
        }
        if (detailedProbeEnabled && "node".equals(dto.getQualityProbeSourceType())) {
            Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM node WHERE id=?", Integer.class, dto.getQualityProbeSourceId());
            if (count == null || count == 0) throw new IllegalArgumentException("质量探测节点不存在");
        }
        if (detailedProbeEnabled && "connector".equals(dto.getQualityProbeSourceType())) {
            Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM internal_connector WHERE id=? AND status=1 AND connector_role='service'", Integer.class, dto.getQualityProbeSourceId());
            if (count == null || count == 0) throw new IllegalArgumentException("质量探测 Connector 不存在");
        }
        if (!detailedProbeEnabled || "panel".equals(dto.getQualityProbeSourceType())) dto.setQualityProbeSourceId(null);
        dto.setQualityProbeCount(clamp(dto.getQualityProbeCount(), 2, 10));
        dto.setQualityDegradeThresholdMs(clamp(dto.getQualityDegradeThresholdMs(), 20, 30000));
        dto.setQualityRecoverThresholdMs(clamp(dto.getQualityRecoverThresholdMs(), 10, 30000));
        if (dto.getQualityRecoverThresholdMs() > dto.getQualityDegradeThresholdMs()) {
            dto.setQualityRecoverThresholdMs(dto.getQualityDegradeThresholdMs());
        }
        dto.setQualityDegradeFactor(clampDouble(dto.getQualityDegradeFactor(), 1.2, 20.0));
        dto.setQualityRecoverFactor(clampDouble(dto.getQualityRecoverFactor(), 1.0, dto.getQualityDegradeFactor()));
        dto.setQualityDegradeSamples(clamp(dto.getQualityDegradeSamples(), 1, 20));
        dto.setQualityRecoverSamples(clamp(dto.getQualityRecoverSamples(), 1, 20));
        dto.setQualityLossThresholdPercent(clampDouble(dto.getQualityLossThresholdPercent(), 1.0, 100.0));
        dto.setQualityP95ThresholdMs(clamp(dto.getQualityP95ThresholdMs(), 20, 30000));
        dto.setQualityJitterThresholdMs(clamp(dto.getQualityJitterThresholdMs(), 1, 30000));
        dto.setQualityFixedTargetEnabled(Boolean.TRUE.equals(dto.getQualityFixedTargetEnabled()));
        dto.setQualityFixedTargetMs(clamp(dto.getQualityFixedTargetMs(), 1, 30000));
        dto.setQualityFixedTargetStrict(!Boolean.FALSE.equals(dto.getQualityFixedTargetStrict()));
        dto.setQualityFlapGuardEnabled(!Boolean.FALSE.equals(dto.getQualityFlapGuardEnabled()));
        dto.setQualityFlapWindowSeconds(clamp(dto.getQualityFlapWindowSeconds(), 60, 86400));
        dto.setQualityFlapThreshold(clamp(dto.getQualityFlapThreshold(), 2, 20));
        dto.setQualityFlapSuppressSeconds(clamp(dto.getQualityFlapSuppressSeconds(), 60, 86400));
        dto.setQualityPenaltyEnabled(!Boolean.FALSE.equals(dto.getQualityPenaltyEnabled()));
        dto.setQualityPenaltyResetSeconds(clamp(dto.getQualityPenaltyResetSeconds(), 3600, 604800));
        dto.setQualityPenaltyObserveSeconds(clamp(dto.getQualityPenaltyObserveSeconds(), 0, 86400));
        if (!dto.getQualityFlapGuardEnabled()) dto.setQualityPenaltyEnabled(false);
        dto.setSmartSelectionEnabled(!Boolean.FALSE.equals(dto.getSmartSelectionEnabled()));
        dto.setTcpLatencySwitchThresholdMs(clamp(dto.getTcpLatencySwitchThresholdMs(), 0, 30000));
        dto.setTcpPrimaryPreferenceToleranceMs(clamp(dto.getTcpPrimaryPreferenceToleranceMs(), 0, 30000));
        dto.setDegradedFallbackEnabled(!Boolean.FALSE.equals(dto.getDegradedFallbackEnabled()));
        dto.setSameFaultAvoidanceEnabled(!Boolean.FALSE.equals(dto.getSameFaultAvoidanceEnabled()));
        dto.setTopologyAvoidanceEnabled(!Boolean.FALSE.equals(dto.getTopologyAvoidanceEnabled()));
        dto.setMinResidencySeconds(clamp(dto.getMinResidencySeconds(), 0, 86400));
        dto.setFailbackGainMs(clamp(dto.getFailbackGainMs(), 0, 30000));
        dto.setFailbackGainPercent(clampDouble(dto.getFailbackGainPercent(), 0.0, 100.0));
        dto.setPreheatEnabled(!Boolean.FALSE.equals(dto.getPreheatEnabled()));
        dto.setPreheatBackupCount(clamp(dto.getPreheatBackupCount(), 1, 9));
        dto.setPreheatStrictIsolation(!Boolean.FALSE.equals(dto.getPreheatStrictIsolation()));
        dto.setPostSwitchVerifyEnabled(!Boolean.FALSE.equals(dto.getPostSwitchVerifyEnabled()));
        dto.setPostSwitchRejectSuppressSeconds(clamp(dto.getPostSwitchRejectSuppressSeconds(), 60, 86400));
        dto.setDnsVerifyEnabled(!Boolean.FALSE.equals(dto.getDnsVerifyEnabled()));
        String manualMode = StringUtils.lowerCase(StringUtils.defaultIfBlank(dto.getManualControlMode(), "auto"), Locale.ROOT);
        if (!Set.of("auto", "pause", "lock").contains(manualMode)) throw new IllegalArgumentException("手动控制模式不正确");
        if (dto.getTcpLatencySelectionEnabled()) {
            dto.setAutoFailback(false);
            dto.setQualityEnabled(false);
            dto.setQualityFixedTargetEnabled(false);
            dto.setQualityFlapGuardEnabled(false);
            dto.setQualityPenaltyEnabled(false);
            dto.setSmartSelectionEnabled(false);
            dto.setDegradedFallbackEnabled(false);
            dto.setSameFaultAvoidanceEnabled(false);
            dto.setTopologyAvoidanceEnabled(false);
            dto.setPreheatEnabled(false);
            if ("lock".equals(manualMode)) manualMode = "auto";
        }
        dto.setManualControlMode(manualMode);
        if ("lock".equals(manualMode)) {
            if (dto.getId() == null) throw new IllegalArgumentException("请先创建容灾组后再锁定入口");
            if (dto.getLockedMemberId() == null) throw new IllegalArgumentException("请选择要锁定的入口");
            if (dto.getManualLockUntil() != null && dto.getManualLockUntil() <= System.currentTimeMillis()) {
                throw new IllegalArgumentException("锁定到期时间必须晚于当前时间");
            }
        } else {
            dto.setLockedMemberId(null);
            dto.setManualLockUntil(null);
        }
        normalizeSchedules(dto);
        if (!dto.getSchedules().isEmpty() && "active_active".equals(dto.getRoutingMode())) {
            throw new IllegalArgumentException("按时段优先线路只能用于主备容灾模式");
        }
        if (!dto.getSchedules().isEmpty() && dto.getTcpLatencySelectionEnabled()) {
            throw new IllegalArgumentException("按时段优先线路与 TCP 延迟优选互斥，请只保留一种自动选线策略");
        }
    }

    private void normalizeSchedules(CrossEntryFailoverSaveDto dto) {
        if (dto.getSchedules() == null) dto.setSchedules(new ArrayList<>());
        if (dto.getSchedules().size() > 32) throw new IllegalArgumentException("最多配置 32 个时段规则");
        List<CrossEntryFailoverSchedule.Spec> active = new ArrayList<>();
        for (CrossEntryFailoverScheduleDto schedule : dto.getSchedules()) {
            if (schedule == null) throw new IllegalArgumentException("时段规则不能为空");
            int mask = CrossEntryFailoverSchedule.daysMask(schedule.getDays());
            int start = CrossEntryFailoverSchedule.parseStart(schedule.getStartTime());
            int end = CrossEntryFailoverSchedule.parseEnd(schedule.getEndTime());
            if (!CrossEntryFailoverSchedule.validInterval(start, end)) {
                throw new IllegalArgumentException("时段开始和结束时间不能相同");
            }
            if (schedule.getPreferredForwardId() == null) throw new IllegalArgumentException("请选择时段优先线路");
            schedule.setEnabled(!Boolean.FALSE.equals(schedule.getEnabled()));
            if (schedule.getEnabled()) {
                CrossEntryFailoverSchedule.Spec spec = new CrossEntryFailoverSchedule.Spec(mask, start, end);
                if (active.stream().anyMatch(existing -> CrossEntryFailoverSchedule.overlaps(existing, spec))) {
                    throw new IllegalArgumentException("时段规则存在重叠，请调整星期或时间范围");
                }
                active.add(spec);
            }
        }
    }

    private void validateSchedules(CrossEntryFailoverSaveDto dto, List<Map<String, Object>> forwards) {
        if (dto.getSchedules() == null || dto.getSchedules().isEmpty()) return;
        Set<Long> forwardIds = forwards.stream()
                .map(row -> number(row.get("id")).longValue())
                .collect(Collectors.toSet());
        for (CrossEntryFailoverScheduleDto schedule : dto.getSchedules()) {
            if (!forwardIds.contains(schedule.getPreferredForwardId())) {
                throw new IllegalArgumentException("时段优先线路必须来自当前入口顺序");
            }
        }
    }

    private void replaceSchedules(long groupId, List<CrossEntryFailoverScheduleDto> schedules, long now) {
        jdbcTemplate.update("DELETE FROM cross_entry_failover_schedule WHERE group_id=?", groupId);
        if (schedules == null) return;
        for (CrossEntryFailoverScheduleDto schedule : schedules) {
            jdbcTemplate.update("INSERT INTO cross_entry_failover_schedule "
                            + "(group_id,days_mask,start_minute,end_minute,preferred_forward_id,enabled,created_time,updated_time) "
                            + "VALUES (?,?,?,?,?,?,?,?)",
                    groupId,
                    CrossEntryFailoverSchedule.daysMask(schedule.getDays()),
                    CrossEntryFailoverSchedule.parseStart(schedule.getStartTime()),
                    CrossEntryFailoverSchedule.parseEnd(schedule.getEndTime()),
                    schedule.getPreferredForwardId(),
                    schedule.getEnabled(), now, now);
        }
    }

    private List<Map<String, Object>> loadSchedules(long groupId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT s.id,s.days_mask AS daysMask,s.start_minute AS startMinute,s.end_minute AS endMinute,"
                        + "s.preferred_forward_id AS preferredForwardId,s.enabled,"
                        + "COALESCE(m.forward_name,CONCAT('线路 ',s.preferred_forward_id)) AS preferredForwardName,"
                        + "COALESCE(m.node_name,'已移除入口') AS preferredNodeName "
                        + "FROM cross_entry_failover_schedule s "
                        + "LEFT JOIN cross_entry_failover_member m ON m.group_id=s.group_id AND m.forward_id=s.preferred_forward_id "
                        + "WHERE s.group_id=? ORDER BY s.start_minute,s.id", groupId);
        for (Map<String, Object> row : rows) {
            int mask = number(row.get("daysMask")).intValue();
            row.put("days", daysFromMask(mask));
            row.put("startTime", formatMinute(number(row.get("startMinute")).intValue()));
            row.put("endTime", formatMinute(number(row.get("endMinute")).intValue()));
        }
        return rows;
    }

    private List<Integer> daysFromMask(int mask) {
        List<Integer> days = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            if (CrossEntryFailoverSchedule.containsDay(mask, day)) days.add(day);
        }
        return days;
    }

    private String formatMinute(int minute) {
        if (minute >= 1440) return "24:00";
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    private ScheduleContext scheduleContext(long groupId, List<Map<String, Object>> members, long now) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id,days_mask AS daysMask,start_minute AS startMinute,end_minute AS endMinute,preferred_forward_id AS preferredForwardId "
                        + "FROM cross_entry_failover_schedule WHERE group_id=? AND enabled=1 ORDER BY start_minute,id", groupId);
        ZonedDateTime time = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(now), CrossEntryFailoverSchedule.ZONE);
        for (Map<String, Object> row : rows) {
            CrossEntryFailoverSchedule.Spec spec = new CrossEntryFailoverSchedule.Spec(
                    number(row.get("daysMask")).intValue(), number(row.get("startMinute")).intValue(), number(row.get("endMinute")).intValue());
            if (!spec.activeAt(time)) continue;
            long forwardId = number(row.get("preferredForwardId")).longValue();
            Map<String, Object> member = members.stream()
                    .filter(item -> number(item.get("forwardId")).longValue() == forwardId)
                    .findFirst().orElse(null);
            String label = formatMinute(spec.startMinute()) + "-" + formatMinute(spec.endMinute());
            return new ScheduleContext(true, member == null ? null : nullableLong(member.get("id")), label);
        }
        return new ScheduleContext(!rows.isEmpty(), null, null);
    }

    private Map<String, Object> loadGroup(long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT id,name,domain,dns_zone_id AS dnsZoneId,zone_id AS zoneId,record_id AS recordId,api_token AS apiToken,"
                + "record_type AS recordType,ttl,COALESCE(probe_source_type,'panel') AS probeSourceType,probe_source_id AS probeSourceId,"
                + "probe_interval_ms AS probeIntervalMs,connect_timeout_ms AS connectTimeoutMs,"
                + "failure_threshold AS failureThreshold,recovery_threshold AS recoveryThreshold,cooldown_seconds AS cooldownSeconds,"
                + "auto_failback AS autoFailback,expires_at AS expiresAt,routing_mode AS routingMode,quality_enabled AS qualityEnabled,quality_probe_source_type AS qualityProbeSourceType,"
                + "quality_probe_source_id AS qualityProbeSourceId,quality_probe_count AS qualityProbeCount,quality_degrade_threshold_ms AS qualityDegradeThresholdMs,"
                + "quality_recover_threshold_ms AS qualityRecoverThresholdMs,quality_degrade_factor AS qualityDegradeFactor,quality_recover_factor AS qualityRecoverFactor,"
                + "quality_degrade_samples AS qualityDegradeSamples,quality_recover_samples AS qualityRecoverSamples,"
                + "quality_loss_threshold_percent AS qualityLossThresholdPercent,quality_p95_threshold_ms AS qualityP95ThresholdMs,"
                + "quality_jitter_threshold_ms AS qualityJitterThresholdMs,quality_fixed_target_enabled AS qualityFixedTargetEnabled,"
                + "quality_fixed_target_ms AS qualityFixedTargetMs,quality_fixed_target_strict AS qualityFixedTargetStrict,"
                + "quality_flap_guard_enabled AS qualityFlapGuardEnabled,quality_flap_window_seconds AS qualityFlapWindowSeconds,"
                + "quality_flap_threshold AS qualityFlapThreshold,quality_flap_suppress_seconds AS qualityFlapSuppressSeconds,"
                + "quality_penalty_enabled AS qualityPenaltyEnabled,quality_penalty_reset_seconds AS qualityPenaltyResetSeconds,"
                + "quality_penalty_observe_seconds AS qualityPenaltyObserveSeconds,"
                + "smart_selection_enabled AS smartSelectionEnabled,tcp_latency_selection_enabled AS tcpLatencySelectionEnabled,"
                + "tcp_latency_switch_threshold_ms AS tcpLatencySwitchThresholdMs,"
                + "tcp_primary_preference_tolerance_ms AS tcpPrimaryPreferenceToleranceMs,degraded_fallback_enabled AS degradedFallbackEnabled,"
                + "same_fault_avoidance_enabled AS sameFaultAvoidanceEnabled,topology_avoidance_enabled AS topologyAvoidanceEnabled,"
                + "min_residency_seconds AS minResidencySeconds,failback_gain_ms AS failbackGainMs,"
                + "failback_gain_percent AS failbackGainPercent,preheat_enabled AS preheatEnabled,preheat_backup_count AS preheatBackupCount,"
                + "preheat_strict_isolation AS preheatStrictIsolation,"
                + "post_switch_verify_enabled AS postSwitchVerifyEnabled,post_switch_reject_suppress_seconds AS postSwitchRejectSuppressSeconds,"
                + "dns_verify_enabled AS dnsVerifyEnabled,"
                + "manual_control_mode AS manualControlMode,locked_member_id AS lockedMemberId,manual_lock_until AS manualLockUntil,"
                + "quality_probe_status AS qualityProbeStatus,"
                + "quality_probe_error AS qualityProbeError,quality_probe_at AS qualityProbeAt,enabled,state,active_member_id AS activeMemberId,last_error AS lastError,"
                + "traffic_quota_enabled AS trafficQuotaEnabled,traffic_quota_limit_bytes AS trafficQuotaLimitBytes,"
                + "traffic_quota_direction AS trafficQuotaDirection,traffic_quota_reset_day AS trafficQuotaResetDay,"
                + "traffic_quota_used_bytes AS trafficQuotaUsedBytes,traffic_quota_period_start_at AS trafficQuotaPeriodStartAt,"
                + "traffic_quota_exhausted AS trafficQuotaExhausted,traffic_quota_paused AS trafficQuotaPaused,"
                + "traffic_quota_exhausted_at AS trafficQuotaExhaustedAt,traffic_quota_last_error AS trafficQuotaLastError,"
                + "last_checked_at AS lastCheckedAt,last_switch_at AS lastSwitchAt,active_since_at AS activeSinceAt,"
                + "CASE WHEN EXISTS (SELECT 1 FROM cross_entry_managed_resource mr WHERE mr.group_id=cross_entry_failover_group.id AND mr.cleanup_state='active') "
                + "THEN 'managed_forward' ELSE 'existing_forward' END AS creationMode,"
                + "(SELECT mr.target_address FROM cross_entry_managed_resource mr WHERE mr.group_id=cross_entry_failover_group.id AND mr.cleanup_state='active' LIMIT 1) AS managedTargetAddress,"
                + "(SELECT mr.public_port FROM cross_entry_managed_resource mr WHERE mr.group_id=cross_entry_failover_group.id AND mr.cleanup_state='active' LIMIT 1) AS managedPublicPort,"
                + "(SELECT mr.port_mode FROM cross_entry_managed_resource mr WHERE mr.group_id=cross_entry_failover_group.id AND mr.cleanup_state='active' LIMIT 1) AS managedPortMode,"
                + "(SELECT mr.protocol_mode FROM cross_entry_managed_resource mr WHERE mr.group_id=cross_entry_failover_group.id AND mr.cleanup_state='active' LIMIT 1) AS managedProtocolMode,"
                + "availability_alert_signature AS availabilityAlertSignature,detached_active_address AS detachedActiveAddress "
                + "FROM cross_entry_failover_group WHERE id=?", id);
        if (rows.isEmpty()) throw new IllegalArgumentException("容灾组不存在");
        return rows.get(0);
    }

    private void applyTodayUsage(Map<String, Object> group, List<Map<String, Object>> members, long now) {
        boolean activeActive = "active_active".equals(Objects.toString(group.get("routingMode"), "failover"));
        LocalDate today = Instant.ofEpochMilli(now).atZone(PANEL_ZONE).toLocalDate();
        Map<Long, Long> activeUsage = new LinkedHashMap<>();
        Map<Long, Long> trafficUsage = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                DAILY_USAGE_SELECT_SQL, number(group.get("id")).longValue(), java.sql.Date.valueOf(today))) {
            long memberId = number(row.get("memberId")).longValue();
            activeUsage.put(memberId, number(row.get("activeMillis")).longValue());
            trafficUsage.put(memberId, number(row.get("trafficActiveMillis")).longValue());
        }
        Long activeId = nullableLong(group.get("activeMemberId"));
        Long activeSince = nullableLong(group.get("activeSinceAt"));
        if (!activeActive && bool(group.get("enabled")) && activeId != null && activeSince != null) {
            long todayStartedAt = today.atStartOfDay(PANEL_ZONE).toInstant().toEpochMilli();
            activeUsage.merge(activeId, Math.max(0L, now - Math.max(activeSince, todayStartedAt)), Long::sum);
        }
        Long longestMemberId = null;
        long longestMillis = 0L;
        Long longestTrafficMemberId = null;
        long longestTrafficMillis = 0L;
        for (Map<String, Object> member : members) {
            long memberId = number(member.get("id")).longValue();
            long millis = activeUsage.getOrDefault(memberId, 0L);
            long trafficMillis = trafficUsage.getOrDefault(memberId, 0L);
            member.put("todayUsageMillis", millis);
            member.put("todayTrafficUsageMillis", trafficMillis);
            if (!activeActive && millis > longestMillis) {
                longestMillis = millis;
                longestMemberId = memberId;
            }
            if (trafficMillis > longestTrafficMillis) {
                longestTrafficMillis = trafficMillis;
                longestTrafficMemberId = memberId;
            }
        }
        group.put("todayUsageMode", activeActive ? "active_active" : "failover");
        group.put("todayLongestMemberId", longestMemberId);
        group.put("todayLongestUsageMillis", longestMillis);
        group.put("todayLongestTrafficMemberId", longestTrafficMemberId);
        group.put("todayLongestTrafficUsageMillis", longestTrafficMillis);
    }

    private void settleActiveUsage(long groupId, Long memberId, Long activeSinceAt, long now) {
        if (memberId == null || activeSinceAt == null || now <= activeSinceAt) return;
        for (DailyUsageSlice slice : dailyUsageSlices(activeSinceAt, now)) {
            jdbcTemplate.update("INSERT INTO cross_entry_member_daily_usage "
                            + "(group_id,member_id,usage_date,active_millis,updated_time) VALUES (?,?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE active_millis=active_millis+VALUES(active_millis),updated_time=VALUES(updated_time)",
                    groupId, memberId, java.sql.Date.valueOf(slice.day()), slice.millis(), now);
        }
    }

    private void recordTrafficUsage(long groupId, long memberId, long startAt, long endAt) {
        for (DailyUsageSlice slice : dailyUsageSlices(startAt, endAt)) {
            jdbcTemplate.update("INSERT INTO cross_entry_member_daily_usage "
                            + "(group_id,member_id,usage_date,active_millis,traffic_active_millis,updated_time) VALUES (?,?,?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE traffic_active_millis=traffic_active_millis+VALUES(traffic_active_millis),updated_time=VALUES(updated_time)",
                    groupId, memberId, java.sql.Date.valueOf(slice.day()), 0L, slice.millis(), endAt);
        }
    }

    static long trafficUsageWindowStart(Long lastTelemetryAt, long now) {
        if (lastTelemetryAt == null || lastTelemetryAt <= 0 || now <= lastTelemetryAt) return now;
        return Math.max(lastTelemetryAt, now - TRAFFIC_USAGE_MAX_SAMPLE_WINDOW_MS);
    }

    static List<DailyUsageSlice> dailyUsageSlices(long startAt, long endAt) {
        if (endAt <= startAt) return List.of();
        List<DailyUsageSlice> slices = new ArrayList<>();
        long cursor = startAt;
        while (cursor < endAt) {
            ZonedDateTime point = Instant.ofEpochMilli(cursor).atZone(PANEL_ZONE);
            long nextDay = point.toLocalDate().plusDays(1).atStartOfDay(PANEL_ZONE).toInstant().toEpochMilli();
            long end = Math.min(endAt, nextDay);
            long millis = Math.max(0L, end - cursor);
            if (millis > 0) slices.add(new DailyUsageSlice(point.toLocalDate(), millis));
            cursor = end;
        }
        return slices;
    }

    record DailyUsageSlice(LocalDate day, long millis) {
    }

    private List<Map<String, Object>> loadMembers(long groupId) {
        List<Map<String, Object>> members = jdbcTemplate.queryForList("SELECT id,group_id AS groupId,forward_id AS forwardId,priority,weight,enabled,entry_node_id AS entryNodeId,"
                + "entry_host AS entryHost,entry_address AS entryAddress,address_refresh_error AS addressRefreshError,topology_signature AS topologySignature,entry_port AS entryPort,forward_name AS forwardName,node_name AS nodeName,"
                + "status,fail_count AS failCount,success_count AS successCount,latency_ms AS latencyMs,quality_latency_ms AS qualityLatencyMs,"
                + "quality_p95_ms AS qualityP95Ms,quality_jitter_ms AS qualityJitterMs,"
                + "quality_loss_percent AS qualityLossPercent,quality_baseline_ms AS qualityBaselineMs,quality_preheated AS qualityPreheated,quality_state AS qualityState,"
                + "quality_bad_count AS qualityBadCount,quality_good_count AS qualityGoodCount,quality_flap_count AS qualityFlapCount,"
                + "quality_flap_window_started_at AS qualityFlapWindowStartedAt,quality_suppressed_until AS qualitySuppressedUntil,"
                + "quality_suppressed_reason AS qualitySuppressedReason,quality_penalty_level AS qualityPenaltyLevel,"
                + "quality_penalty_episode_count AS qualityPenaltyEpisodeCount,quality_penalty_window_started_at AS qualityPenaltyWindowStartedAt,"
                + "quality_penalty_last_at AS qualityPenaltyLastAt,quality_recovery_observe_until AS qualityRecoveryObserveUntil,"
                + "switch_rejected_until AS switchRejectedUntil,switch_rejected_reason AS switchRejectedReason,switch_reject_count AS switchRejectCount,"
                + "quality_last_error AS qualityLastError,"
                + "quality_checked_at AS qualityCheckedAt,fault_episode_count AS faultEpisodeCount,connect_fault_count AS connectFaultCount,"
                + "latency_fault_count AS latencyFaultCount,loss_fault_count AS lossFaultCount,p95_fault_count AS p95FaultCount,"
                + "jitter_fault_count AS jitterFaultCount,flap_fault_count AS flapFaultCount,switch_trigger_count AS switchTriggerCount,"
                + "last_fault_type AS lastFaultType,last_fault_reason AS lastFaultReason,last_fault_at AS lastFaultAt,"
                + "last_error AS lastError,"
                + "last_checked_at AS lastCheckedAt,last_healthy_at AS lastHealthyAt,last_failure_at AS lastFailureAt,"
                + "telemetry_ready AS telemetryReady,total_connections AS totalConnections,current_connections AS currentConnections,"
                + "reported_total_connections AS reportedTotalConnections,telemetry_generation AS telemetryGeneration,"
                + "last_telemetry_at AS lastTelemetryAt,activity_in_flow AS activityInFlow,"
                + "activity_out_flow AS activityOutFlow,last_in_flow_at AS lastInFlowAt,"
                + "last_out_flow_at AS lastOutFlowAt,last_activity_at AS lastActivityAt "
                + "FROM cross_entry_failover_member WHERE group_id=? ORDER BY priority", groupId);
        long liveAfter = System.currentTimeMillis() - TELEMETRY_LIVE_WINDOW_MS;
        Map<Long, Map<String, Object>> ddnsBindings = loadNodeDdnsBindings(null);
        for (Map<String, Object> member : members) {
            Long lastTelemetryAt = nullableLong(member.get("lastTelemetryAt"));
            boolean live = bool(member.get("telemetryReady")) && lastTelemetryAt != null && lastTelemetryAt >= liveAfter;
            member.put("telemetryLive", live);
            if (!live) member.put("currentConnections", 0L);
            attachNodeDdnsBinding(member, nullableLong(member.get("entryNodeId")), ddnsBindings);
        }
        return members;
    }

    private Map<Long, Map<String, Object>> loadNodeDdnsBindings(String preferredRecordType) {
        Map<Long, Map<String, Object>> byNode = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT id AS ddnsRuleId,enabled,source_type AS sourceType,node_id AS nodeId,"
                            + "record_name AS ddnsRecordName,record_type AS ddnsRecordType,"
                            + "sync_node_ip AS ddnsSyncNodeIp,last_detected_ip AS ddnsLastDetectedIp,"
                            + "last_applied_ip AS ddnsLastAppliedIp,last_status AS ddnsLastStatus "
                            + "FROM dynamic_dns_rule WHERE node_id IS NOT NULL "
                            + "ORDER BY CASE WHEN UPPER(record_type)='A' THEN 0 ELSE 1 END,updated_time DESC");
            for (Map<String, Object> row : rows) {
                if (!bool(row.get("enabled"))) continue;
                String rowSource = StringUtils.defaultIfBlank(Objects.toString(row.get("sourceType"), "node"), "node");
                if (!"node".equalsIgnoreCase(rowSource)) continue;
                if (row.get("ddnsSyncNodeIp") == null) row.put("ddnsSyncNodeIp", true);
                Long nodeId = nullableLong(row.get("nodeId"));
                if (nodeId == null) continue;
                if (!byNode.containsKey(nodeId)) {
                    byNode.put(nodeId, row);
                } else {
                    Map<String, Object> current = byNode.get(nodeId);
                    boolean rowSynced = bool(row.get("ddnsSyncNodeIp"));
                    boolean currentSynced = bool(current.get("ddnsSyncNodeIp"));
                    if (rowSynced && !currentSynced) {
                        byNode.put(nodeId, row);
                    } else if (rowSynced == currentSynced && StringUtils.isNotBlank(preferredRecordType)
                            && preferredRecordType.equalsIgnoreCase(Objects.toString(row.get("ddnsRecordType"), ""))
                            && !preferredRecordType.equalsIgnoreCase(Objects.toString(current.get("ddnsRecordType"), ""))) {
                        byNode.put(nodeId, row);
                    }
                }
            }
        } catch (DataAccessException ignored) {
        }
        return byNode;
    }

    private void attachNodeDdnsBinding(Map<String, Object> target, Long nodeId, Map<Long, Map<String, Object>> ddnsBindings) {
        if (target == null || nodeId == null || ddnsBindings == null) return;
        Map<String, Object> ddns = ddnsBindings.get(nodeId);
        if (ddns == null) return;
        target.put("ddnsRuleId", ddns.get("ddnsRuleId"));
        target.put("ddnsRecordName", ddns.get("ddnsRecordName"));
        target.put("ddnsRecordType", ddns.get("ddnsRecordType"));
        target.put("ddnsSyncNodeIp", bool(ddns.get("ddnsSyncNodeIp")));
        target.put("ddnsLastDetectedIp", ddns.get("ddnsLastDetectedIp"));
        target.put("ddnsLastAppliedIp", ddns.get("ddnsLastAppliedIp"));
        target.put("ddnsLastStatus", ddns.get("ddnsLastStatus"));
    }

    private Map<String, Object> loadMember(Long id) {
        if (id == null) return null;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT id,entry_address AS entryAddress,node_name AS nodeName,"
                + "forward_name AS forwardName,entry_port AS entryPort FROM cross_entry_failover_member WHERE id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> memberById(List<Map<String, Object>> members, Long id) {
        if (id == null) return null;
        return members.stream().filter(member -> number(member.get("id")).longValue() == id).findFirst().orElse(null);
    }

    private Set<String> topologyKeys(Map<String, Object> member) {
        return CrossEntryTopology.keysFromSignatureOrAddress(
                Objects.toString(member.get("topologySignature"), ""),
                Objects.toString(member.get("entryAddress"), ""));
    }

    private boolean cooldownElapsed(Map<String, Object> group, long now) {
        Long lastSwitch = nullableLong(group.get("lastSwitchAt"));
        return lastSwitch == null || now - lastSwitch >= number(group.get("cooldownSeconds")).longValue() * 1000L;
    }

    private void expireManualLockIfNeeded(Map<String, Object> group, Map<String, Object> active, long now) {
        if (!"lock".equals(Objects.toString(group.get("manualControlMode"), "auto"))) return;
        Long lockUntil = nullableLong(group.get("manualLockUntil"));
        if (lockUntil == null || lockUntil > now) return;
        long groupId = number(group.get("id")).longValue();
        jdbcTemplate.update("UPDATE cross_entry_failover_group SET manual_control_mode='auto',locked_member_id=NULL,manual_lock_until=NULL,updated_time=? WHERE id=?",
                now, groupId);
        group.put("manualControlMode", "auto");
        group.put("lockedMemberId", null);
        group.put("manualLockUntil", null);
        Long activeId = active == null ? null : nullableLong(active.get("id"));
        addEvent(groupId, activeId, activeId, "手动锁定到期，恢复自动选择", "success", "自动规则重新接管入口选择");
    }

    private boolean minResidencyElapsed(Map<String, Object> group, long now) {
        Long lastSwitch = nullableLong(group.get("lastSwitchAt"));
        return lastSwitch == null || now - lastSwitch >= number(group.get("minResidencySeconds")).longValue() * 1000L;
    }

    private CrossEntryFailoverPolicy.Member policyMember(Map<String, Object> group, Map<String, Object> member,
                                                        boolean useQualityDecision, boolean useDetailedLatency,
                                                        long now) {
        return policyMember(group, member, useQualityDecision, useDetailedLatency, now, false);
    }

    private CrossEntryFailoverPolicy.Member policyMember(Map<String, Object> group, Map<String, Object> member,
                                                        boolean useQualityDecision, boolean useDetailedLatency,
                                                        long now, boolean allowRecovering) {
        Integer qualityLatency = nullableInt(member.get("qualityLatencyMs"));
        Integer regularLatency = nullableInt(member.get("latencyMs"));
        return new CrossEntryFailoverPolicy.Member(
                number(member.get("id")).longValue(),
                number(member.get("priority")).intValue(),
                bool(member.get("enabled")) && ("healthy".equals(member.get("status"))
                        || (allowRecovering && "recovering".equals(member.get("status")))) && !isSwitchRejected(member, now),
                number(member.get("successCount")).intValue(),
                useQualityDecision && isQualityDegraded(member),
                !useQualityDecision || acceptableForQualitySwitch(group, member),
                isSwitchRejected(member, now) || (useQualityDecision && isQualitySuppressed(group, member, now)),
                useDetailedLatency && qualityLatency != null
                        ? qualityLatency
                        : (bool(group.get("tcpLatencySelectionEnabled")) ? null : regularLatency),
                useDetailedLatency ? nullableDouble(member.get("qualityLossPercent")) : null,
                number(member.get("qualityFlapCount")).intValue(),
                number(member.get("failCount")).intValue(),
                number(member.get("entryNodeId")).longValue(),
                Objects.toString(member.get("entryAddress"), ""),
                Objects.toString(member.get("topologySignature"), ""),
                faultKind(group, member, useQualityDecision, now),
                !useQualityDecision || !bool(group.get("preheatEnabled")) || bool(member.get("qualityPreheated")),
                number(member.get("qualityPenaltyLevel")).intValue());
    }

    private String faultKind(Map<String, Object> group, Map<String, Object> member, boolean useQualityDecision, long now) {
        if (member == null) return "none";
        if ("unhealthy".equals(member.get("status"))) return "connect";
        if (!useQualityDecision) return "none";
        Double loss = nullableDouble(member.get("qualityLossPercent"));
        if (loss != null && loss >= doubleNumber(group.get("qualityLossThresholdPercent"))) return "loss";
        if (isQualitySuppressed(group, member, now)) return "flap";
        if (isQualityDegraded(member)) {
            return nullableInt(member.get("qualityLatencyMs")) == null ? "quality" : "latency";
        }
        return "none";
    }

    private void addEvent(long groupId, Long from, Long to, String reason, String status, String detail) {
        Map<String, Object> fromMember = loadMember(from);
        Map<String, Object> toMember = loadMember(to);
        jdbcTemplate.update("INSERT INTO cross_entry_failover_event (group_id,from_member_id,to_member_id,from_node_name,to_node_name,"
                        + "from_forward_name,to_forward_name,from_entry_address,to_entry_address,from_entry_port,to_entry_port,reason,status,detail,created_time) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                groupId, from, to, eventField(fromMember, "nodeName"), eventField(toMember, "nodeName"),
                eventField(fromMember, "forwardName"), eventField(toMember, "forwardName"),
                eventField(fromMember, "entryAddress"), eventField(toMember, "entryAddress"),
                eventField(fromMember, "entryPort"), eventField(toMember, "entryPort"),
                shorten(reason, 255), status, shorten(detail, 500), System.currentTimeMillis());
    }

    private Object eventField(Map<String, Object> member, String key) {
        return member == null ? null : member.get(key);
    }

    private void snapshotEventEndpoints(long groupId) {
        jdbcTemplate.update("UPDATE cross_entry_failover_event e "
                + "LEFT JOIN cross_entry_failover_member fm ON fm.id=e.from_member_id "
                + "LEFT JOIN cross_entry_failover_member tm ON tm.id=e.to_member_id SET "
                + "e.from_forward_name=COALESCE(e.from_forward_name,fm.forward_name),e.to_forward_name=COALESCE(e.to_forward_name,tm.forward_name),"
                + "e.from_entry_address=COALESCE(e.from_entry_address,fm.entry_address),e.to_entry_address=COALESCE(e.to_entry_address,tm.entry_address),"
                + "e.from_entry_port=COALESCE(e.from_entry_port,fm.entry_port),e.to_entry_port=COALESCE(e.to_entry_port,tm.entry_port) WHERE e.group_id=?", groupId);
    }

    private boolean hasAuthorizedSourceDependents(long groupId) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM authorized_entry_template t "
                + "JOIN authorized_entry_grant g ON g.template_id=t.id WHERE t.source_group_id=? AND g.state<>'deleted'", Integer.class, groupId);
        return count != null && count > 0;
    }

    private AuthorizedEntrySourceMigrationService.Stage prepareMemberMigration(long groupId, long memberId,
                                                                                 boolean enabled, int ttlSeconds) {
        if (!hasAuthorizedSourceDependents(groupId)) return null;
        String sql = "SELECT m.entry_node_id AS nodeId,f.tunnel_id AS tunnelId,m.entry_address AS address "
                + "FROM cross_entry_failover_member m JOIN forward f ON f.id=m.forward_id WHERE m.group_id=? AND "
                + (enabled ? "(m.enabled=1 OR m.id=?)" : "m.enabled=1 AND m.id<>?")
                + " ORDER BY m.priority";
        List<AuthorizedEntrySourceMigrationService.SourceNode> desired = jdbcTemplate.queryForList(sql, groupId, memberId)
                .stream().map(row -> new AuthorizedEntrySourceMigrationService.SourceNode(
                        number(row.get("nodeId")).longValue(), number(row.get("tunnelId")).intValue(),
                        Objects.toString(row.get("address"), ""))).toList();
        return sourceMigrationService.prepare(groupId, desired, ttlSeconds);
    }

    /** A customer-facing hostname cannot be silently changed by editing its source group. */
    private void assertAuthorizedSourceChangeAllowed(CrossEntryFailoverSaveDto dto, List<Map<String, Object>> forwards) {
        if (dto.getId() == null || !hasAuthorizedSourceDependents(dto.getId())) return;
        Map<String, Object> existing = loadGroup(dto.getId());
        if (!dto.getDomain().equalsIgnoreCase(Objects.toString(existing.get("domain"), ""))
                || !dto.getRecordType().equals(existing.get("recordType"))
                || !Objects.equals(dto.getDnsZoneId(), nullableLong(existing.get("dnsZoneId")))) {
            throw new IllegalArgumentException("该容灾组仍有客户入口授权，不能更换客户访问域名或 DNS 配置；请先迁移客户地址再调整");
        }
    }

    private String memberName(Long id) {
        if (id == null) return null;
        List<String> names = jdbcTemplate.query("SELECT node_name FROM cross_entry_failover_member WHERE id=?",
                (rs, rowNum) -> rs.getString(1), id);
        return names.isEmpty() ? null : names.get(0);
    }

    private String entryLabel(Map<String, Object> member) {
        if (member == null) return "无";
        return Objects.toString(member.get("nodeName"), "未知入口") + " " + Objects.toString(member.get("entryAddress"), "");
    }

    private boolean exists(long id) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_group WHERE id=?", Integer.class, id);
        return count != null && count > 0;
    }

    private Map<String, Object> summary(List<Map<String, Object>> groups) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", groups.size());
        summary.put("enabled", groups.stream().filter(group -> bool(group.get("enabled"))).count());
        summary.put("healthy", groups.stream().filter(group -> "healthy".equals(group.get("state"))).count());
        summary.put("degraded", groups.stream().filter(group -> Set.of("degraded", "offline", "error").contains(Objects.toString(group.get("state")))).count());
        Long switches = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cross_entry_failover_event WHERE status='success' AND reason<>'初始化主入口'", Long.class);
        summary.put("switches", switches == null ? 0 : switches);
        return summary;
    }

    private HttpHeaders cloudflareHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private String cloudflareError(JSONObject json) {
        if (json != null && json.getJSONArray("errors") != null && !json.getJSONArray("errors").isEmpty()) {
            String message = json.getJSONArray("errors").getJSONObject(0).getString("message");
            if (StringUtils.isNotBlank(message)) return "Cloudflare：" + message;
        }
        return "Cloudflare API 操作失败";
    }

    private AESCrypto crypto() {
        return new AESCrypto(encryptionSecret);
    }

    private static ExecutorService boundedExecutor(int threads, int queueSize, String name) {
        AtomicInteger sequence = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueSize), runnable -> {
            Thread thread = new Thread(runnable, name + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.CallerRunsPolicy());
    }

    private Number number(Object value) {
        if (value instanceof Number) return (Number) value;
        return value == null ? 0 : Long.parseLong(value.toString());
    }

    private double doubleNumber(Object value) {
        if (value instanceof Number) return ((Number) value).doubleValue();
        return value == null ? 0.0 : Double.parseDouble(value.toString());
    }

    private Integer nullableInt(Object value) {
        return value == null ? null : number(value).intValue();
    }

    private Long nullableLong(Object value) {
        return value == null ? null : number(value).longValue();
    }

    private Double nullableDouble(Object value) {
        return value == null ? null : doubleNumber(value);
    }

    private boolean bool(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).intValue() != 0;
        return Boolean.parseBoolean(Objects.toString(value, "false"));
    }

    private int clamp(Integer value, int min, int max) {
        return Math.max(min, Math.min(max, value == null ? min : value));
    }

    private double clampDouble(Double value, double min, double max) {
        double current = value == null || value.isNaN() || value.isInfinite() ? min : value;
        return Math.max(min, Math.min(max, current));
    }

    private boolean qualityEnabledForFailover(Map<String, Object> group) {
        return bool(group.get("qualityEnabled")) && "failover".equals(Objects.toString(group.get("routingMode"), "failover"));
    }

    private boolean isQualityDegraded(Map<String, Object> member) {
        return member != null && "degraded".equals(Objects.toString(member.get("qualityState"), "unknown"));
    }

    private boolean isQualitySuppressed(Map<String, Object> member, long now) {
        return isQualitySuppressed(null, member, now);
    }

    private boolean isSwitchRejected(Map<String, Object> member, long now) {
        Long until = member == null ? null : nullableLong(member.get("switchRejectedUntil"));
        return until != null && until > now;
    }

    private boolean isQualitySuppressed(Map<String, Object> group, Map<String, Object> member, long now) {
        if (member == null) return false;
        Long switchRejectedUntil = nullableLong(member.get("switchRejectedUntil"));
        if (switchRejectedUntil != null && switchRejectedUntil > now) return true;
        Long suppressedUntil = nullableLong(member.get("qualitySuppressedUntil"));
        if (suppressedUntil != null && suppressedUntil > now) return true;
        Long observeUntil = nullableLong(member.get("qualityRecoveryObserveUntil"));
        int recoverSamples = group == null ? 3 : Math.max(1, number(group.get("qualityRecoverSamples")).intValue());
        return observeUntil != null && observeUntil > now
                && (!"healthy".equals(Objects.toString(member.get("qualityState"), "unknown"))
                || number(member.get("qualityGoodCount")).intValue() < recoverSamples);
    }

    private boolean acceptableForQualitySwitch(Map<String, Object> group, Map<String, Object> member) {
        if (member == null || !bool(group.get("qualityFixedTargetEnabled")) || !bool(group.get("qualityFixedTargetStrict"))) {
            return true;
        }
        Integer latency = nullableInt(member.get("qualityLatencyMs"));
        return latency != null && latency <= number(group.get("qualityFixedTargetMs")).intValue();
    }

    private JSONObject responseData(Object data) {
        if (data instanceof JSONObject) return (JSONObject) data;
        if (data instanceof Map<?, ?> map) return new JSONObject((Map<String, Object>) map);
        if (data instanceof String text && StringUtils.isNotBlank(text)) return JSON.parseObject(text);
        return null;
    }

    private List<Integer> numericSamples(JSONArray values) {
        if (values == null || values.isEmpty()) return List.of();
        List<Integer> samples = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            Object raw = values.get(i);
            Double value = null;
            if (raw instanceof Number number) value = number.doubleValue();
            else if (raw != null) {
                try {
                    value = Double.parseDouble(raw.toString());
                } catch (NumberFormatException ignored) {
                }
            }
            if (value != null && value >= 0) samples.add(Math.max(1, (int) Math.round(value)));
        }
        return samples;
    }

    private Integer average(List<Integer> samples) {
        if (samples == null || samples.isEmpty()) return null;
        long total = 0;
        for (Integer sample : samples) total += sample;
        return Math.max(1, (int) Math.round(total * 1.0 / samples.size()));
    }

    private Integer percentile(List<Integer> samples, double percentile) {
        if (samples == null || samples.isEmpty()) return null;
        List<Integer> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        int index = (int) Math.ceil(percentile * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    static Integer roundedMetric(JSONObject data, String key, int min) {
        if (data == null || !data.containsKey(key)) return null;
        Object raw = data.get(key);
        if (raw == null) return null;
        double value;
        if (raw instanceof Number number) {
            value = number.doubleValue();
        } else {
            try {
                value = Double.parseDouble(raw.toString());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) return null;
        return Math.max(min, (int) Math.round(value));
    }

    private Integer jitter(List<Integer> samples) {
        if (samples == null || samples.size() < 2) return 0;
        long total = 0;
        for (int i = 1; i < samples.size(); i++) total += Math.abs(samples.get(i) - samples.get(i - 1));
        return Math.max(0, (int) Math.round(total * 1.0 / (samples.size() - 1)));
    }

    private int memberWeight(CrossEntryFailoverSaveDto dto, int index) {
        if (dto.getMemberWeights() == null || index >= dto.getMemberWeights().size()) return 100;
        Integer value = dto.getMemberWeights().get(index);
        return clamp(value, 1, 1000);
    }

    private String shorten(String value, int max) {
        String clean = StringUtils.defaultString(value);
        return clean.length() <= max ? clean : clean.substring(0, max);
    }

    @PreDestroy
    public void shutdown() {
        checkScheduler.shutdownNow();
        groupExecutor.shutdownNow();
        probeExecutor.shutdownNow();
        entryDnsExecutor.shutdownNow();
    }

    record ProbeResult(Map<String, Object> member, boolean healthy, Integer latencyMs, String error, boolean sourceFailure) {
        ProbeResult(Map<String, Object> member, boolean healthy, Integer latencyMs, String error) {
            this(member, healthy, latencyMs, error, false);
        }

        static ProbeResult sourceFailed(Map<String, Object> member, String error) {
            return new ProbeResult(member, false, null, error, true);
        }
    }

    record QualityProbeResult(Map<String, Object> member, boolean success, Integer latencyMs,
                              Integer p95Ms, Integer jitterMs, Double lossPercent, String error, boolean sourceFailure) {
        QualityProbeResult(Map<String, Object> member, boolean success, Integer latencyMs,
                           Integer p95Ms, Integer jitterMs, Double lossPercent, String error) {
            this(member, success, latencyMs, p95Ms, jitterMs, lossPercent, error, false);
        }

        /** The probe source gave no answer, which says nothing about the entry itself. */
        static QualityProbeResult sourceFailed(Map<String, Object> member, String error) {
            return new QualityProbeResult(member, false, null, null, null, null, error, true);
        }
    }
    private record DirectTunnelResult(Tunnel tunnel, boolean created) {}
    private record ManagedResourceState(Long forwardId, Long tunnelId, Long entryNodeId, String targetAddress,
                                        int publicPort, String portMode, String protocolMode, boolean createdTunnel) {}
    private record ManagedPortAvailability(boolean available, String reason, boolean fatal) {}
    record FaultStatsUpdate(int episodeDelta, int connectDelta, int latencyDelta, int lossDelta, int p95Delta,
                            int jitterDelta, int flapDelta, String type, String reason, Long at) {}
    private record DnsVerification(boolean providerMatched, boolean publicMatched, String message) {}
    private record PublicDnsVerification(boolean matched, String detail) {}
    private record ScheduleContext(boolean configured, Long preferredMemberId, String activeWindow) {}
}
