package com.admin.service;

import com.admin.common.dto.DynamicDnsProviderSaveDto;
import com.admin.common.dto.DynamicDnsRuleSaveDto;
import com.admin.common.dto.GostDto;
import com.admin.common.lang.R;
import com.admin.common.utils.AESCrypto;
import com.admin.common.utils.AgentVersionUtil;
import com.admin.common.utils.WebSocketServer;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class DynamicDnsService {
    private static final String MIN_AGENT_VERSION = "2.21.0";
    private static final String CLOUDFLARE_API = "https://api.cloudflare.com/client/v4";
    private static final String DNSPOD_API = "https://dnspod.tencentcloudapi.com";
    private static final String ALIYUN_API = "https://alidns.aliyuncs.com";
    private static final int MAX_PROVIDER_DOMAINS = 5000;

    private final JdbcTemplate jdbcTemplate;
    private final RestTemplate restTemplate;
    private final TelegramNotificationService telegramNotificationService;
    private final ConcurrentHashMap<Long, Object> ruleLocks = new ConcurrentHashMap<>();
    private final ExecutorService asyncSyncExecutor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "dynamic-dns-node-sync");
        thread.setDaemon(true);
        return thread;
    });

    @Lazy
    @Resource
    private CrossEntryFailoverService crossEntryFailoverService;

    @Value("${jwt-secret}")
    private String encryptionSecret;

    public DynamicDnsService(JdbcTemplate jdbcTemplate, RestTemplate restTemplate,
                             TelegramNotificationService telegramNotificationService) {
        this.jdbcTemplate = jdbcTemplate;
        this.restTemplate = restTemplate;
        this.telegramNotificationService = telegramNotificationService;
    }

    void setCrossEntryFailoverService(CrossEntryFailoverService crossEntryFailoverService) {
        this.crossEntryFailoverService = crossEntryFailoverService;
    }

    @PreDestroy
    public void shutdown() {
        asyncSyncExecutor.shutdownNow();
    }

    public R overview() {
        List<Map<String, Object>> rules = jdbcTemplate.queryForList(
                "SELECT r.id,r.name,COALESCE(r.source_type,'node') AS sourceType,r.node_id AS nodeId,r.connector_id AS connectorId,"
                        + "r.provider_source AS providerSource,r.provider_ref_id AS providerRefId,"
                        + "r.provider,r.zone_ref_id AS zoneRefId,r.zone_name AS zoneName,r.record_name AS recordName,r.record_type AS recordType,"
                        + "r.ttl,r.check_interval_seconds AS checkIntervalSeconds,r.enabled,COALESCE(r.sync_node_ip,1) AS syncNodeIp,r.last_detected_ip AS lastDetectedIp,"
                        + "r.last_applied_ip AS lastAppliedIp,r.last_status AS lastStatus,r.last_error AS lastError,"
                        + "r.last_checked_at AS lastCheckedAt,r.last_updated_at AS lastUpdatedAt,n.name AS nodeName,n.version AS nodeVersion,"
                        + "n.status AS nodeStatus,c.name AS connectorName,c.version AS connectorVersion,c.status AS connectorStatus,"
                        + "p.name AS providerAccountName "
                        + "FROM dynamic_dns_rule r LEFT JOIN node n ON n.id=r.node_id "
                        + "LEFT JOIN internal_connector c ON c.id=r.connector_id "
                        + "LEFT JOIN dynamic_dns_provider p ON r.provider_source='dynamic' AND p.id=r.provider_ref_id "
                        + "ORDER BY r.updated_time DESC");
        rules.forEach(row -> {
            if ("dns".equals(row.get("providerSource"))) {
                List<String> names = jdbcTemplate.query("SELECT name FROM dns_provider_account WHERE id=?",
                        (rs, index) -> rs.getString(1), row.get("providerRefId"));
                row.put("providerAccountName", names.isEmpty() ? "Cloudflare" : names.get(0));
            }
            String sourceType = Objects.toString(row.get("sourceType"), "node");
            row.put("nodeOnline", "node".equals(sourceType) && WebSocketServer.isNodeOnline(number(row.get("nodeId"))));
            row.put("connectorOnline", "connector".equals(sourceType) && WebSocketServer.isConnectorOnline(number(row.get("connectorId"))));
        });
        List<Map<String, Object>> providers = providerOptions();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("rules", rules.size());
        summary.put("active", rules.stream().filter(row -> truth(row.get("enabled"))).count());
        summary.put("healthy", rules.stream().filter(row -> "success".equals(row.get("lastStatus"))).count());
        summary.put("errors", rules.stream().filter(row -> "error".equals(row.get("lastStatus"))).count());
        return R.ok(Map.of("rules", rules, "providers", providers, "summary", summary,
                "minimumAgentVersion", MIN_AGENT_VERSION));
    }

    public R history(Long ruleId) {
        return R.ok(jdbcTemplate.queryForList(
                "SELECT id,rule_id AS ruleId,old_ip AS oldIp,new_ip AS newIp,status,error,created_time AS createdTime "
                        + "FROM dynamic_dns_history WHERE rule_id=? ORDER BY created_time DESC LIMIT 200", ruleId));
    }

    public R lineRoutingProviders() {
        return R.ok(jdbcTemplate.queryForList(
                "SELECT id,name,provider,enabled,last_error AS lastError FROM dynamic_dns_provider "
                        + "WHERE enabled=1 AND provider IN ('dnspod','aliyun') ORDER BY provider,name"));
    }

    public R lineRoutingDomains(Long providerRefId) {
        try {
            ProviderAccess access = loadProvider("dynamic", providerRefId, null, null);
            if (!List.of("dnspod", "aliyun").contains(access.provider)) {
                return R.err("运营商线路解析仅支持 DNSPod 和阿里云 DNS");
            }
            List<String> domains = normalizeProviderDomains("dnspod".equals(access.provider)
                    ? listDnsPodDomains(access) : listAliyunDomains(access));
            if (domains.isEmpty()) {
                return R.err(("dnspod".equals(access.provider) ? "DNSPod" : "阿里云 DNS")
                        + " 账户中没有可管理的主域名");
            }
            return R.ok(Map.of("provider", access.provider, "domains", domains));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return R.err(e.getMessage());
        }
    }

    public String normalizeLineRoutingDomain(String zone, String input) {
        String normalizedZone = StringUtils.trimToEmpty(zone).toLowerCase(Locale.ROOT);
        if (!validDomain(normalizedZone)) throw new IllegalArgumentException("主域名格式不正确");
        return normalizeRecord(input, normalizedZone);
    }

    public LineRoutingRecord ensureLineRoutingRecord(Long providerRefId, String zone, String fqdn, String type,
                                                     String carrier, String value, int ttl, String knownRecordId) {
        ProviderAccess access = loadProvider("dynamic", providerRefId, null, null);
        if (!List.of("dnspod", "aliyun").contains(access.provider)) {
            throw new IllegalArgumentException("运营商线路解析仅支持 DNSPod 和阿里云 DNS");
        }
        String line = normalizeCarrierLine(access.provider, carrier);
        validateIp(type, value);
        return "dnspod".equals(access.provider)
                ? updateDnsPodLine(access, zone, fqdn, type, value, ttl, knownRecordId, line)
                : updateAliyunLine(access, zone, fqdn, type, value, ttl, knownRecordId, line);
    }

    public List<LineRoutingRecordState> inspectLineRoutingRecords(Long providerRefId, String zone, String fqdn, String type) {
        ProviderAccess access = loadProvider("dynamic", providerRefId, null, null);
        String normalizedType = StringUtils.defaultIfBlank(type, "A").toUpperCase(Locale.ROOT);
        String normalizedFqdn = normalizeRecord(fqdn, zone);
        return "dnspod".equals(access.provider)
                ? inspectDnsPodLineRecords(access, zone, normalizedFqdn, normalizedType)
                : inspectAliyunLineRecords(access, zone, normalizedFqdn, normalizedType);
    }

    public PublicDnsProbe queryPublicLineAnswer(String fqdn, String type, String carrier) {
        String normalizedType = StringUtils.defaultIfBlank(type, "A").toUpperCase(Locale.ROOT);
        try {
            UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl("https://dns.google/resolve")
                    .queryParam("name", fqdn)
                    .queryParam("type", normalizedType)
                    .queryParam("cd", "false");
            String subnet = carrierProbeSubnet(carrier);
            if (subnet != null) builder.queryParam("edns_client_subnet", subnet);
            HttpHeaders headers = new HttpHeaders();
            headers.setAccept(List.of(MediaType.valueOf("application/dns-json")));
            ResponseEntity<String> response = restTemplate.exchange(
                    builder.build().encode().toUri(), HttpMethod.GET, new HttpEntity<>(headers), String.class);
            return parsePublicDnsProbe(carrier, normalizedType, response.getBody());
        } catch (RuntimeException e) {
            return new PublicDnsProbe(carrier, List.of(), null, false, "公共 DNS 查询失败");
        }
    }

    public static int lineRoutingMinimumTtl(String provider) {
        return "aliyun".equalsIgnoreCase(StringUtils.defaultString(provider)) ? 600 : 60;
    }

    /** An independent resolver reference, without ECS; never used to confirm a carrier-specific route. */
    public PublicDnsProbe queryPublicDefaultAnswer(String fqdn, String type) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setAccept(List.of(MediaType.valueOf("application/dns-json")));
            ResponseEntity<String> response = restTemplate.exchange(UriComponentsBuilder
                    .fromHttpUrl("https://cloudflare-dns.com/dns-query").queryParam("name", fqdn).queryParam("type", type)
                    .build().encode().toUri(), HttpMethod.GET, new HttpEntity<>(headers), String.class);
            return parsePublicDnsProbe("default", type, response.getBody());
        } catch (RuntimeException e) {
            return new PublicDnsProbe("default", List.of(), null, false, "独立公共 DNS 参考查询不可达，不代表业务故障");
        }
    }

    public void deleteLineRoutingRecord(Long providerRefId, String zone, String recordId) {
        if (providerRefId == null || StringUtils.isBlank(recordId)) return;
        ProviderAccess access = loadProvider("dynamic", providerRefId, null, null);
        if ("dnspod".equals(access.provider)) {
            dnsPod(access, "DeleteRecord", Map.of("Domain", zone, "RecordId", Long.parseLong(recordId)));
        } else if ("aliyun".equals(access.provider)) {
            aliyun(access, "DeleteDomainRecord", Map.of("RecordId", recordId));
        }
    }

    public R saveProvider(DynamicDnsProviderSaveDto dto) {
        String provider = normalizeProvider(dto.getProvider());
        String name = StringUtils.trimToEmpty(dto.getName());
        if (name.isEmpty()) return R.err("请填写配置名称");
        String credentialA = StringUtils.trimToNull(dto.getCredentialA());
        String credentialB = StringUtils.trimToNull(dto.getCredentialB());
        if (dto.getId() == null && credentialA == null) return R.err(providerCredentialHint(provider));
        if (dto.getId() == null && !"cloudflare".equals(provider) && credentialB == null) return R.err(providerCredentialHint(provider));
        long now = System.currentTimeMillis();
        if (dto.getId() == null) {
            jdbcTemplate.update("INSERT INTO dynamic_dns_provider (name,provider,credential_a,credential_b,enabled,created_time,updated_time) VALUES (?,?,?,?,?,?,?)",
                    name, provider, encrypt(credentialA), credentialB == null ? null : encrypt(credentialB),
                    !Boolean.FALSE.equals(dto.getEnabled()), now, now);
        } else {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT credential_a,credential_b,provider FROM dynamic_dns_provider WHERE id=?", dto.getId());
            if (rows.isEmpty()) return R.err("DNS 提供商配置不存在");
            if ((Boolean.FALSE.equals(dto.getEnabled()) || !provider.equals(rows.get(0).get("provider"))) && pendingSmartCleanup(dto.getId()) > 0)
                return R.err("该配置仍用于旧三网 DNS 清理，请等待完成后再停用或更换服务商");
            String encryptedA = credentialA == null ? Objects.toString(rows.get(0).get("credential_a")) : encrypt(credentialA);
            String encryptedB = credentialB == null ? Objects.toString(rows.get(0).get("credential_b"), null) : encrypt(credentialB);
            jdbcTemplate.update("UPDATE dynamic_dns_provider SET name=?,provider=?,credential_a=?,credential_b=?,enabled=?,last_error=NULL,updated_time=? WHERE id=?",
                    name, provider, encryptedA, encryptedB, !Boolean.FALSE.equals(dto.getEnabled()), now, dto.getId());
        }
        return R.ok();
    }

    @Transactional
    public R deleteProvider(Long id) {
        Integer used = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dynamic_dns_rule WHERE provider_source='dynamic' AND provider_ref_id=?", Integer.class, id);
        if (used != null && used > 0) return R.err("该配置仍被动态 DNS 规则使用");
        Integer smartEntryUsed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM smart_entry_group WHERE provider_ref_id=?", Integer.class, id);
        if (smartEntryUsed != null && smartEntryUsed > 0) return R.err("该配置仍被三网优化使用");
        if (pendingSmartCleanup(id) > 0) return R.err("该配置仍用于旧三网 DNS 清理，请等待清理完成");
        return jdbcTemplate.update("DELETE FROM dynamic_dns_provider WHERE id=?", id) > 0 ? R.ok() : R.err("DNS 提供商配置不存在");
    }

    private int pendingSmartCleanup(Long providerId) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM smart_entry_dns_cleanup "
                + "WHERE CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.group.provider_ref_id')) AS UNSIGNED)=?", Integer.class, providerId);
        return count == null ? 0 : count;
    }

    public R saveRule(DynamicDnsRuleSaveDto dto) {
        String sourceType = normalizeSourceType(dto.getSourceType());
        if ("node".equals(sourceType) && dto.getNodeId() == null) return R.err("请选择检测节点");
        if ("connector".equals(sourceType) && dto.getConnectorId() == null) return R.err("请选择家庭接入端");
        String source = "dns".equals(dto.getProviderSource()) ? "dns" : "dynamic";
        ProviderAccess access;
        try { access = loadProvider(source, dto.getProviderRefId(), dto.getZoneRefId(), dto.getProvider()); }
        catch (IllegalArgumentException e) { return R.err(e.getMessage()); }
        String zone = StringUtils.trimToEmpty(dto.getZoneName()).toLowerCase(Locale.ROOT);
        if ("dns".equals(source)) zone = access.zoneName;
        if (!validDomain(zone)) return R.err("主域名格式不正确");
        String record;
        try { record = normalizeRecord(dto.getRecordName(), zone); }
        catch (IllegalArgumentException e) { return R.err(e.getMessage()); }
        String type = StringUtils.defaultIfBlank(dto.getRecordType(), "A").toUpperCase(Locale.ROOT);
        if (!List.of("A", "AAAA").contains(type)) return R.err("动态 DNS 仅支持 A 和 AAAA 记录");
        if ("connector".equals(sourceType)) {
            List<Map<String, Object>> connectors = jdbcTemplate.queryForList("SELECT id,version,status FROM internal_connector WHERE id=? AND connector_role='service'", dto.getConnectorId());
            if (connectors.isEmpty() || !truth(connectors.get(0).get("status"))) return R.err("家庭接入端不存在或已停用");
            if (!WebSocketServer.isConnectorOnline(dto.getConnectorId())) return R.err("家庭接入端离线，无法作为动态 DNS 检测来源");
            String version = Objects.toString(connectors.get(0).get("version"), null);
            if (!AgentVersionUtil.isAtLeast(version, MIN_AGENT_VERSION)) {
                return R.err("家庭接入端 Agent 需要升级到 " + MIN_AGENT_VERSION + " 或更高版本");
            }
        }
        int ttl = Math.max(60, Math.min(86400, dto.getTtl() == null ? 600 : dto.getTtl()));
        int interval = Math.max(30, Math.min(86400, dto.getCheckIntervalSeconds() == null ? 60 : dto.getCheckIntervalSeconds()));
        String name = StringUtils.defaultIfBlank(dto.getName(), record).trim();
        boolean enabled = !Boolean.FALSE.equals(dto.getEnabled());
        boolean syncNodeIp = "node".equals(sourceType) && !Boolean.FALSE.equals(dto.getSyncNodeIp());
        long now = System.currentTimeMillis();
        try {
            if (dto.getId() == null) {
                jdbcTemplate.update("INSERT INTO dynamic_dns_rule (name,source_type,node_id,connector_id,provider_source,provider_ref_id,provider,zone_ref_id,zone_name,record_name,"
                                + "record_type,ttl,check_interval_seconds,enabled,sync_node_ip,last_status,created_time,updated_time) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, 'pending',?,?)",
                        name, sourceType, "node".equals(sourceType) ? dto.getNodeId() : null,
                        "connector".equals(sourceType) ? dto.getConnectorId() : null,
                        source, dto.getProviderRefId(), access.provider, dto.getZoneRefId(), zone, record,
                        type, ttl, interval, enabled, syncNodeIp, now, now);
            } else {
                int updated = jdbcTemplate.update("UPDATE dynamic_dns_rule SET name=?,source_type=?,node_id=?,connector_id=?,provider_source=?,provider_ref_id=?,provider=?,zone_ref_id=?,"
                                + "zone_name=?,record_name=?,record_type=?,ttl=?,check_interval_seconds=?,enabled=?,sync_node_ip=?,last_detected_ip=NULL,last_applied_ip=NULL,"
                                + "provider_record_id=NULL,last_status='pending',last_error=NULL,last_checked_at=NULL,last_updated_at=NULL,updated_time=? WHERE id=?",
                        name, sourceType, "node".equals(sourceType) ? dto.getNodeId() : null,
                        "connector".equals(sourceType) ? dto.getConnectorId() : null,
                        source, dto.getProviderRefId(), access.provider, dto.getZoneRefId(), zone, record,
                        type, ttl, interval, enabled, syncNodeIp, now, dto.getId());
                if (updated == 0) return R.err("动态 DNS 规则不存在");
            }
            if (enabled && "node".equals(sourceType) && dto.getNodeId() != null && WebSocketServer.isNodeOnline(dto.getNodeId())) {
                triggerNodeSyncAsync(dto.getNodeId());
            }
            return R.ok();
        } catch (Exception e) {
            if (StringUtils.containsIgnoreCase(e.getMessage(), "uk_dynamic_dns_record")) return R.err("该域名记录已经存在动态 DNS 规则");
            throw e;
        }
    }

    @Transactional
    public R deleteRule(Long id) {
        Integer usedByHomeProxy = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM home_proxy_route WHERE dynamic_dns_rule_id=? AND state<>'deleted'",
                Integer.class, id);
        if (usedByHomeProxy != null && usedByHomeProxy > 0) return R.err("该动态 DNS 规则仍被家庭接入使用，请先删除对应家庭代理");
        jdbcTemplate.update("DELETE FROM dynamic_dns_history WHERE rule_id=?", id);
        return jdbcTemplate.update("DELETE FROM dynamic_dns_rule WHERE id=?", id) > 0 ? R.ok() : R.err("动态 DNS 规则不存在");
    }

    public R runNow(Long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM dynamic_dns_rule WHERE id=?", id);
        if (rows.isEmpty()) return R.err("动态 DNS 规则不存在");
        try {
            process(rows.get(0), true);
            return R.ok();
        } catch (RuntimeException e) {
            return R.err(e.getMessage());
        }
    }

    @Scheduled(initialDelay = 45_000L, fixedDelay = 30_000L)
    public void poll() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> rules = jdbcTemplate.queryForList(
                "SELECT * FROM dynamic_dns_rule WHERE enabled=1 AND (last_checked_at IS NULL OR last_checked_at + check_interval_seconds*1000 <= ?) ORDER BY last_checked_at LIMIT 20",
                now);
        for (Map<String, Object> rule : rules) {
            try { process(rule, false); } catch (RuntimeException ignored) { }
        }
    }

    @Scheduled(initialDelay = 20_000L, fixedDelay = 15_000L)
    public void pollUnhealthyFailoverNodes() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> rules;
        try {
            rules = jdbcTemplate.queryForList(
                    "SELECT r.* FROM dynamic_dns_rule r WHERE r.enabled=1 AND COALESCE(r.source_type,'node')='node' "
                            + "AND COALESCE(r.sync_node_ip,1)=1 AND r.node_id IS NOT NULL "
                            + "AND (r.last_checked_at IS NULL OR r.last_checked_at + 12000 <= ?) "
                            + "AND EXISTS (SELECT 1 FROM cross_entry_failover_member m "
                            + "JOIN cross_entry_failover_group g ON g.id=m.group_id "
                            + "WHERE g.enabled=1 AND m.enabled=1 AND m.entry_node_id=r.node_id "
                            + "AND (m.status IN ('unhealthy','recovering') OR (m.address_refresh_error IS NOT NULL AND m.address_refresh_error<>''))) "
                            + "ORDER BY r.last_checked_at LIMIT 20",
                    now);
        } catch (RuntimeException e) {
            return;
        }
        for (Map<String, Object> rule : rules) {
            try { process(rule, false); } catch (RuntimeException ignored) { }
        }
    }

    public void triggerNodeSyncAsync(Long nodeId) {
        if (nodeId == null || nodeId <= 0) return;
        long triggeredAt = System.currentTimeMillis();
        try {
            asyncSyncExecutor.execute(() -> syncRulesForNode(nodeId, triggeredAt));
        } catch (RuntimeException ignored) {
        }
    }

    void syncRulesForNode(long nodeId, long triggeredAt) {
        List<Map<String, Object>> rules;
        try {
            rules = jdbcTemplate.queryForList(
                    "SELECT * FROM dynamic_dns_rule WHERE enabled=1 AND COALESCE(source_type,'node')='node' AND node_id=?",
                    nodeId);
        } catch (RuntimeException e) {
            return;
        }
        for (Map<String, Object> rule : rules) {
            Long lastChecked = nullableLong(rule.get("last_checked_at"));
            if (lastChecked != null && lastChecked >= triggeredAt) continue;
            try { process(rule, false); } catch (RuntimeException ignored) { }
        }
    }

    void process(Map<String, Object> initialRule, boolean manual) {
        long id = number(initialRule.get("id"));
        synchronized (ruleLocks.computeIfAbsent(id, ignored -> new Object())) {
            List<Map<String, Object>> freshRows = jdbcTemplate.queryForList("SELECT * FROM dynamic_dns_rule WHERE id=?", id);
            Map<String, Object> rule = (freshRows == null || freshRows.isEmpty()) ? initialRule : freshRows.get(0);
            if (!manual && rule.containsKey("enabled") && !truth(rule.get("enabled"))) return;
            String previousStatus = Objects.toString(rule.get("last_status"), "pending");
            String oldIp = Objects.toString(rule.get("last_applied_ip"), null);
            long now = System.currentTimeMillis();
            String missing = missingSource(rule);
            if (missing != null) {
                // A deleted source can never come back online; pause instead of alerting forever.
                jdbcTemplate.update("UPDATE dynamic_dns_rule SET enabled=0,last_status='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                        missing, now, now, id);
                if (manual) addHistory(id, oldIp, null, "failed", missing, now);
                throw new IllegalStateException(missing);
            }
            try {
                String type = Objects.toString(rule.get("record_type"));
                String ip = queryPublicIp(rule, type);
                validateIp(type, ip);
                jdbcTemplate.update("UPDATE dynamic_dns_rule SET last_detected_ip=?,last_checked_at=?,updated_time=? WHERE id=?", ip, now, now, id);
                syncDetectedNodeIp(rule, type, ip, now);
                if (ip.equals(oldIp)) {
                    syncAppliedNodeDomain(rule, type, now);
                    jdbcTemplate.update("UPDATE dynamic_dns_rule SET last_status='success',last_error=NULL WHERE id=?", id);
                    if (manual) addHistory(id, oldIp, ip, "unchanged", null, now);
                    if ("error".equals(previousStatus)) telegramNotificationService.notifyDynamicDnsRecovery(id, Objects.toString(rule.get("name")), ip);
                    return;
                }
                ProviderAccess access = loadProvider(Objects.toString(rule.get("provider_source")),
                        number(rule.get("provider_ref_id")), nullableLong(rule.get("zone_ref_id")), Objects.toString(rule.get("provider")));
                String providerRecordId = updateProvider(access, Objects.toString(rule.get("zone_name")),
                        Objects.toString(rule.get("record_name")), type, ip, ((Number) rule.get("ttl")).intValue(),
                        Objects.toString(rule.get("provider_record_id"), null));
                jdbcTemplate.update("UPDATE dynamic_dns_rule SET last_applied_ip=?,provider_record_id=?,last_status='success',last_error=NULL,last_updated_at=?,updated_time=? WHERE id=?",
                        ip, providerRecordId, now, now, id);
                syncAppliedNodeDomain(rule, type, now);
                addHistory(id, oldIp, ip, "updated", null, now);
                if ("error".equals(previousStatus)) telegramNotificationService.notifyDynamicDnsRecovery(id, Objects.toString(rule.get("name")), ip);
            } catch (Exception e) {
                String message = StringUtils.abbreviate(StringUtils.defaultIfBlank(e.getMessage(), "动态 DNS 更新失败"), 500);
                jdbcTemplate.update("UPDATE dynamic_dns_rule SET last_status='error',last_error=?,last_checked_at=?,updated_time=? WHERE id=?",
                        message, now, now, id);
                if (!"error".equals(previousStatus) || manual) addHistory(id, oldIp, null, "failed", message, now);
                if (!"error".equals(previousStatus)) {
                    telegramNotificationService.notifyDynamicDnsFailure(id, Objects.toString(rule.get("name")), message);
                }
                throw new IllegalStateException(message);
            }
        }
    }

    private boolean syncNodeIpEnabled(Map<String, Object> rule) {
        if (!"node".equals(normalizeSourceType(Objects.toString(rule.get("source_type"), "node")))) return false;
        Object raw = rule.get("sync_node_ip");
        return raw == null || truth(raw);
    }

    void syncDetectedNodeIp(Map<String, Object> rule, String type, String ip, long now) {
        if (!syncNodeIpEnabled(rule)) return;
        long nodeId = number(rule.get("node_id"));
        if (nodeId <= 0 || StringUtils.isBlank(ip)) return;
        String normalizedType = StringUtils.defaultIfBlank(type, "A").toUpperCase(Locale.ROOT);
        if ("A".equals(normalizedType)) {
            jdbcTemplate.update("UPDATE node SET ip=?,updated_time=? WHERE id=? AND (ip IS NULL OR ip<>?)",
                    ip, now, nodeId, ip);
            jdbcTemplate.update("UPDATE tunnel SET in_ip=?,updated_time=? WHERE in_node_id=? AND (in_ip IS NULL OR in_ip<>?)",
                    ip, now, nodeId, ip);
            jdbcTemplate.update("UPDATE server_asset SET ipv4=?,updated_time=? WHERE node_id=? AND (ipv4 IS NULL OR ipv4<>?)",
                    ip, now, nodeId, ip);
        } else if ("AAAA".equals(normalizedType)) {
            jdbcTemplate.update("UPDATE server_asset SET ipv6=?,updated_time=? WHERE node_id=? AND (ipv6 IS NULL OR ipv6<>?)",
                    ip, now, nodeId, ip);
        }
        if (crossEntryFailoverService != null) {
            try {
                crossEntryFailoverService.notifyNodePublicIp(nodeId,
                        StringUtils.trimToEmpty(Objects.toString(rule.get("record_name"), "")), normalizedType, ip);
            } catch (RuntimeException ignored) {
            }
        }
    }

    void syncAppliedNodeDomain(Map<String, Object> rule, String type, long now) {
        if (!syncNodeIpEnabled(rule)) return;
        long nodeId = number(rule.get("node_id"));
        String recordName = StringUtils.trimToEmpty(Objects.toString(rule.get("record_name"), "")).toLowerCase(Locale.ROOT);
        if (nodeId <= 0 || !validDomain(recordName)) return;
        String normalizedType = StringUtils.defaultIfBlank(type, "A").toUpperCase(Locale.ROOT);
        if ("AAAA".equals(normalizedType)) {
            Integer activeIpv4Rules = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM dynamic_dns_rule WHERE enabled=1 AND COALESCE(source_type,'node')='node' "
                            + "AND COALESCE(sync_node_ip,1)=1 AND node_id=? AND UPPER(record_type)='A'",
                    Integer.class, nodeId);
            if (activeIpv4Rules != null && activeIpv4Rules > 0) return;
        }
        jdbcTemplate.update("UPDATE node SET server_ip=?,updated_time=? WHERE id=? AND (server_ip IS NULL OR server_ip<>?)",
                recordName, now, nodeId, recordName);
        jdbcTemplate.update("UPDATE tunnel SET out_ip=?,updated_time=? WHERE out_node_id=? AND (out_ip IS NULL OR out_ip<>?)",
                recordName, now, nodeId, recordName);
    }

    String missingSource(Map<String, Object> rule) {
        boolean connector = "connector".equals(normalizeSourceType(Objects.toString(rule.get("source_type"), "node")));
        Object ref = rule.get(connector ? "connector_id" : "node_id");
        Integer count = ref == null ? Integer.valueOf(0) : connector
                ? jdbcTemplate.queryForObject("SELECT COUNT(*) FROM internal_connector WHERE id=? AND connector_role='service'", Integer.class, number(ref))
                : jdbcTemplate.queryForObject("SELECT COUNT(*) FROM node WHERE id=?", Integer.class, number(ref));
        if (count == null || count > 0) return null;
        return (connector ? "检测用的家庭接入端" : "检测节点") + "已被删除，规则已自动停用；请编辑规则改选检测来源后再启用";
    }

    private String queryPublicIp(Map<String, Object> rule, String recordType) {
        String sourceType = normalizeSourceType(Objects.toString(rule.get("source_type"), "node"));
        String family = "AAAA".equals(recordType) ? "ipv6" : "ipv4";
        GostDto result;
        if ("connector".equals(sourceType)) {
            long connectorId = number(rule.get("connector_id"));
            if (!WebSocketServer.isConnectorOnline(connectorId)) throw new IllegalStateException("家庭接入端离线");
            String version = jdbcTemplate.queryForObject("SELECT version FROM internal_connector WHERE id=? AND connector_role='service'", String.class, connectorId);
            if (!AgentVersionUtil.isAtLeast(version, MIN_AGENT_VERSION)) {
                throw new IllegalStateException("家庭接入端 Agent 需要升级到 " + MIN_AGENT_VERSION + " 或更高版本");
            }
            result = WebSocketServer.sendConnectorMsg(connectorId, Map.of("family", family), "PublicIpQuery");
        } else {
            long nodeId = number(rule.get("node_id"));
            if (!WebSocketServer.isNodeOnline(nodeId)) throw new IllegalStateException("检测节点离线");
            String version = jdbcTemplate.queryForObject("SELECT version FROM node WHERE id=?", String.class, nodeId);
            if (!AgentVersionUtil.isAtLeast(version, MIN_AGENT_VERSION)) {
                throw new IllegalStateException("节点 Agent 需要升级到 " + MIN_AGENT_VERSION + " 或更高版本");
            }
            result = WebSocketServer.send_msg(nodeId, Map.of("family", family), "PublicIpQuery", 15);
        }
        if (result == null || !"OK".equals(result.getMsg()) || result.getData() == null) {
            throw new IllegalStateException(result == null ? "Agent 无响应" : result.getMsg());
        }
        JSONObject data = JSON.parseObject(JSON.toJSONString(result.getData()));
        return StringUtils.trimToEmpty(data.getString("address"));
    }

    private List<Map<String, Object>> providerOptions() {
        List<Map<String, Object>> options = new ArrayList<>();
        List<Map<String, Object>> cloudflareOptions = jdbcTemplate.queryForList(
                "SELECT 'dns' AS source,a.id,a.name,a.provider,a.enabled,"
                        + "z.id AS zoneRefId,z.zone_name AS zoneName FROM dns_provider_account a JOIN dns_zone z ON z.account_id=a.id "
                        + "WHERE a.provider='cloudflare' AND a.enabled=1 AND z.status='active' ORDER BY a.name,z.zone_name");
        cloudflareOptions.forEach(option -> option.put("optionKey", providerOptionKey(
                "dns", number(option.get("id")), number(option.get("zoneRefId")))));
        options.addAll(cloudflareOptions);

        List<Map<String, Object>> dynamicOptions = jdbcTemplate.queryForList(
                "SELECT 'dynamic' AS source,id,name,provider,enabled,last_error AS lastError,"
                        + "CASE WHEN credential_a IS NULL OR credential_a='' THEN 0 ELSE 1 END AS credentialConfigured "
                        + "FROM dynamic_dns_provider ORDER BY created_time DESC");
        dynamicOptions.forEach(option -> option.put("optionKey", providerOptionKey(
                "dynamic", number(option.get("id")), null)));
        options.addAll(dynamicOptions);
        return options;
    }

    static String providerOptionKey(String source, Long providerId, Long zoneId) {
        if ("dns".equals(source)) return "dns:" + providerId + ":" + zoneId;
        return "dynamic:" + providerId;
    }

    private ProviderAccess loadProvider(String source, Long refId, Long zoneRefId, String requestedProvider) {
        if (refId == null) throw new IllegalArgumentException("请选择 DNS 提供商配置");
        if ("dns".equals(source)) {
            if (zoneRefId == null) throw new IllegalArgumentException("请选择 Cloudflare Zone");
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT a.api_token,z.provider_zone_id,z.zone_name FROM dns_provider_account a JOIN dns_zone z ON z.account_id=a.id "
                            + "WHERE a.id=? AND z.id=? AND a.enabled=1 AND z.status='active'", refId, zoneRefId);
            if (rows.isEmpty()) throw new IllegalArgumentException("Cloudflare 配置或 Zone 不可用");
            Map<String, Object> row = rows.get(0);
            return new ProviderAccess("cloudflare", decrypt(Objects.toString(row.get("api_token"))), null,
                    Objects.toString(row.get("provider_zone_id")), Objects.toString(row.get("zone_name")));
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM dynamic_dns_provider WHERE id=? AND enabled=1", refId);
        if (rows.isEmpty()) throw new IllegalArgumentException("DNS 提供商配置不存在或已停用");
        Map<String, Object> row = rows.get(0);
        String provider = normalizeProvider(Objects.toString(row.get("provider"), requestedProvider));
        return new ProviderAccess(provider, decrypt(Objects.toString(row.get("credential_a"))),
                StringUtils.isBlank(Objects.toString(row.get("credential_b"), null)) ? null : decrypt(Objects.toString(row.get("credential_b"))),
                null, null);
    }

    private String updateProvider(ProviderAccess access, String zone, String fqdn, String type,
                                  String value, int ttl, String knownRecordId) {
        return switch (access.provider) {
            case "cloudflare" -> updateCloudflare(access, zone, fqdn, type, value, ttl, knownRecordId);
            case "dnspod" -> updateDnsPod(access, zone, fqdn, type, value, ttl, knownRecordId);
            case "aliyun" -> updateAliyun(access, zone, fqdn, type, value, ttl, knownRecordId);
            default -> throw new IllegalArgumentException("不支持的 DNS 提供商");
        };
    }

    private String updateCloudflare(ProviderAccess access, String zone, String fqdn, String type,
                                    String value, int ttl, String knownRecordId) {
        String zoneId = access.zoneId;
        if (zoneId == null) {
            JSONObject zones = cloudflare(access.keyA, HttpMethod.GET, "/zones?name=" + encode(zone), null);
            JSONArray result = zones.getJSONArray("result");
            if (result == null || result.isEmpty()) throw new IllegalStateException("Cloudflare 中找不到 Zone " + zone);
            zoneId = result.getJSONObject(0).getString("id");
        }
        String recordId = StringUtils.trimToNull(knownRecordId);
        if (recordId == null) {
            JSONObject records = cloudflare(access.keyA, HttpMethod.GET,
                    "/zones/" + zoneId + "/dns_records?type=" + type + "&name=" + encode(fqdn), null);
            JSONArray result = records.getJSONArray("result");
            if (result != null && result.size() > 1) {
                throw new IllegalStateException("Cloudflare 存在多个同名记录，请先整理后再由动态 DNS 接管");
            }
            if (result != null && !result.isEmpty()) recordId = result.getJSONObject(0).getString("id");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type); body.put("name", fqdn); body.put("content", value); body.put("ttl", ttl); body.put("proxied", false);
        if (recordId == null) {
            JSONObject created = cloudflare(access.keyA, HttpMethod.POST, "/zones/" + zoneId + "/dns_records", body);
            return created.getJSONObject("result").getString("id");
        }
        cloudflare(access.keyA, HttpMethod.PUT, "/zones/" + zoneId + "/dns_records/" + recordId, body);
        return recordId;
    }

    private JSONObject cloudflare(String token, HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token); headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            ResponseEntity<String> response = restTemplate.exchange(CLOUDFLARE_API + path, method,
                    new HttpEntity<>(body, headers), String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            if (json == null || !json.getBooleanValue("success")) throw new IllegalStateException("Cloudflare API 拒绝请求");
            return json;
        } catch (RestClientException e) { throw new IllegalStateException("Cloudflare API 请求失败"); }
    }

    private String updateDnsPod(ProviderAccess access, String zone, String fqdn, String type,
                                String value, int ttl, String knownRecordId) {
        String sub = relativeName(fqdn, zone);
        String recordId = StringUtils.trimToNull(knownRecordId);
        if (recordId == null) {
            JSONObject result = dnsPod(access, "DescribeRecordList", Map.of("Domain", zone, "Subdomain", sub, "RecordType", type, "Limit", 100));
            JSONArray records = result.getJSONObject("Response").getJSONArray("RecordList");
            if (records != null && !records.isEmpty()) recordId = records.getJSONObject(0).getString("RecordId");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("Domain", zone); payload.put("SubDomain", sub); payload.put("RecordType", type);
        payload.put("RecordLine", "默认"); payload.put("Value", value); payload.put("TTL", Math.max(600, ttl));
        if (recordId == null) {
            JSONObject created = dnsPod(access, "CreateRecord", payload);
            return created.getJSONObject("Response").getString("RecordId");
        }
        payload.put("RecordId", Long.parseLong(recordId));
        dnsPod(access, "ModifyRecord", payload);
        return recordId;
    }

    private List<LineRoutingRecordState> inspectDnsPodLineRecords(ProviderAccess access, String zone,
                                                                   String fqdn, String type) {
        String sub = relativeName(fqdn, zone);
        JSONObject result;
        try {
            result = dnsPod(access, "DescribeRecordList",
                    Map.of("Domain", zone, "Subdomain", sub, "RecordType", type, "Limit", 3000));
        } catch (IllegalStateException e) {
            if (isDnsPodNoRecordError(e.getMessage())) return List.of();
            throw e;
        }
        JSONArray records = result.getJSONObject("Response").getJSONArray("RecordList");
        List<LineRoutingRecordState> states = new ArrayList<>();
        if (records == null) return states;
        for (int index = 0; index < records.size(); index++) {
            JSONObject item = records.getJSONObject(index);
            String carrier = providerLineCarrier("dnspod", null, item.getString("Line"));
            if (carrier == null) continue;
            states.add(new LineRoutingRecordState(carrier, item.getString("RecordId"), item.getString("Value"),
                    item.getIntValue("TTL"), providerRecordEnabled(item.getString("Status")), item.getString("Line")));
        }
        return states;
    }

    private LineRoutingRecord updateDnsPodLine(ProviderAccess access, String zone, String fqdn, String type,
                                               String value, int ttl, String knownRecordId, String line) {
        String sub = relativeName(fqdn, zone);
        String recordId = StringUtils.trimToNull(knownRecordId);
        String originalValue = null;
        Integer originalTtl = null;
        if (recordId == null) {
            JSONObject result;
            try {
                result = dnsPod(access, "DescribeRecordList",
                        Map.of("Domain", zone, "Subdomain", sub, "RecordType", type, "Limit", 3000));
            } catch (IllegalStateException e) {
                if (!isDnsPodNoRecordError(e.getMessage())) throw e;
                result = JSON.parseObject("{\"Response\":{\"RecordList\":[]}}");
            }
            JSONArray records = result.getJSONObject("Response").getJSONArray("RecordList");
            if (records != null) {
                for (int index = 0; index < records.size(); index++) {
                    JSONObject item = records.getJSONObject(index);
                    if (line.equals(item.getString("Line"))) {
                        recordId = item.getString("RecordId");
                        originalValue = item.getString("Value");
                        originalTtl = item.getInteger("TTL");
                        break;
                    }
                }
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("Domain", zone);
        payload.put("SubDomain", sub);
        payload.put("RecordType", type);
        payload.put("RecordLine", line);
        payload.put("Value", value);
        payload.put("TTL", ttl);
        if (recordId == null) {
            JSONObject created = dnsPod(access, "CreateRecord", payload);
            return new LineRoutingRecord(created.getJSONObject("Response").getString("RecordId"), true, null, null);
        }
        payload.put("RecordId", Long.parseLong(recordId));
        dnsPod(access, "ModifyRecord", payload);
        return new LineRoutingRecord(recordId, false, originalValue, originalTtl);
    }

    private JSONObject dnsPod(ProviderAccess access, String action, Map<String, Object> payload) {
        try {
            long timestamp = Instant.now().getEpochSecond();
            String date = Instant.ofEpochSecond(timestamp).atZone(ZoneOffset.UTC).toLocalDate().toString();
            String body = JSON.toJSONString(payload);
            String canonicalHeaders = "content-type:application/json; charset=utf-8\nhost:dnspod.tencentcloudapi.com\n";
            String signedHeaders = "content-type;host";
            String canonicalRequest = "POST\n/\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + sha256Hex(body);
            String scope = date + "/dnspod/tc3_request";
            String stringToSign = "TC3-HMAC-SHA256\n" + timestamp + "\n" + scope + "\n" + sha256Hex(canonicalRequest);
            byte[] secretDate = hmac(("TC3" + access.keyB).getBytes(StandardCharsets.UTF_8), date);
            byte[] secretService = hmac(secretDate, "dnspod");
            byte[] secretSigning = hmac(secretService, "tc3_request");
            String signature = hex(hmac(secretSigning, stringToSign));
            String authorization = "TC3-HMAC-SHA256 Credential=" + access.keyA + "/" + scope
                    + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/json; charset=utf-8"));
            headers.set("Host", "dnspod.tencentcloudapi.com"); headers.set("X-TC-Action", action);
            headers.set("X-TC-Version", "2021-03-23"); headers.set("X-TC-Timestamp", Long.toString(timestamp));
            headers.set("Authorization", authorization);
            String response = restTemplate.postForObject(DNSPOD_API, new HttpEntity<>(body, headers), String.class);
            JSONObject json = JSON.parseObject(response);
            JSONObject error = json == null ? null : json.getJSONObject("Response").getJSONObject("Error");
            if (error != null) {
                throw new IllegalStateException("DNSPod [" + error.getString("Code") + "]: " + error.getString("Message"));
            }
            return json;
        } catch (RestClientException e) { throw new IllegalStateException("DNSPod API 请求失败"); }
        catch (Exception e) { if (e instanceof IllegalStateException) throw (IllegalStateException) e; throw new IllegalStateException("DNSPod 请求签名失败"); }
    }

    private List<String> listDnsPodDomains(ProviderAccess access) {
        List<String> domains = new ArrayList<>();
        int offset = 0;
        int limit = 3000;
        while (domains.size() < MAX_PROVIDER_DOMAINS) {
            JSONObject result = dnsPod(access, "DescribeDomainList", Map.of("Offset", offset, "Limit", limit));
            JSONObject response = result.getJSONObject("Response");
            List<String> page = extractDnsPodDomainNames(response);
            domains.addAll(page);
            int total = response == null ? 0 : response.getIntValue("TotalCount");
            offset += page.size();
            if (page.isEmpty() || page.size() < limit || (total > 0 && offset >= total)) break;
        }
        return domains;
    }

    private String updateAliyun(ProviderAccess access, String zone, String fqdn, String type,
                                String value, int ttl, String knownRecordId) {
        String rr = relativeName(fqdn, zone);
        String recordId = StringUtils.trimToNull(knownRecordId);
        if (recordId == null) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("DomainName", zone); params.put("RRKeyWord", rr); params.put("TypeKeyWord", type);
            JSONObject records = aliyun(access, "DescribeDomainRecords", params);
            JSONArray list = records.getJSONObject("DomainRecords").getJSONArray("Record");
            if (list != null && !list.isEmpty()) recordId = list.getJSONObject(0).getString("RecordId");
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("RR", rr); params.put("Type", type); params.put("Value", value); params.put("TTL", Integer.toString(Math.max(600, ttl)));
        if (recordId == null) {
            params.put("DomainName", zone);
            return aliyun(access, "AddDomainRecord", params).getString("RecordId");
        }
        params.put("RecordId", recordId);
        aliyun(access, "UpdateDomainRecord", params);
        return recordId;
    }

    private LineRoutingRecord updateAliyunLine(ProviderAccess access, String zone, String fqdn, String type,
                                               String value, int ttl, String knownRecordId, String line) {
        String rr = relativeName(fqdn, zone);
        String recordId = StringUtils.trimToNull(knownRecordId);
        String originalValue = null;
        Integer originalTtl = null;
        if (recordId == null) {
            JSONObject existing = findAliyunLineRecord(access, zone, rr, type, line);
            if (existing != null) {
                recordId = existing.getString("RecordId");
                originalValue = existing.getString("Value");
                originalTtl = existing.getInteger("TTL");
            }
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("RR", rr);
        params.put("Type", type);
        params.put("Value", value);
        params.put("TTL", Integer.toString(ttl));
        params.put("Line", line);
        if (recordId == null) {
            params.put("DomainName", zone);
            try {
                return new LineRoutingRecord(aliyun(access, "AddDomainRecord", params).getString("RecordId"), true, null, null);
            } catch (IllegalStateException e) {
                if (!StringUtils.contains(e.getMessage(), "DomainRecordDuplicate")) throw e;
                JSONObject existing = findAliyunLineRecord(access, zone, rr, type, line);
                if (existing == null) throw e;
                recordId = existing.getString("RecordId");
                originalValue = existing.getString("Value");
                originalTtl = existing.getInteger("TTL");
                params.remove("DomainName");
            }
        }
        params.put("RecordId", recordId);
        try {
            aliyun(access, "UpdateDomainRecord", params);
        } catch (IllegalStateException e) {
            if (!StringUtils.contains(e.getMessage(), "DomainRecordDuplicate")) throw e;
            JSONObject existing = findAliyunLineRecord(access, zone, rr, type, line);
            if (!aliyunLineRecordMatches(existing, value, ttl)) throw e;
            recordId = existing.getString("RecordId");
        }
        return new LineRoutingRecord(recordId, false, originalValue, originalTtl);
    }

    private List<LineRoutingRecordState> inspectAliyunLineRecords(ProviderAccess access, String zone,
                                                                  String fqdn, String type) {
        String rr = relativeName(fqdn, zone);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("DomainName", zone);
        query.put("RRKeyWord", rr);
        query.put("TypeKeyWord", type);
        query.put("PageSize", "500");
        JSONObject result = aliyun(access, "DescribeDomainRecords", query);
        JSONObject container = result == null ? null : result.getJSONObject("DomainRecords");
        JSONArray records = container == null ? null : container.getJSONArray("Record");
        List<LineRoutingRecordState> states = new ArrayList<>();
        if (records == null) return states;
        for (int index = 0; index < records.size(); index++) {
            JSONObject item = records.getJSONObject(index);
            if (!rr.equalsIgnoreCase(item.getString("RR")) || !type.equalsIgnoreCase(item.getString("Type"))) continue;
            String carrier = providerLineCarrier("aliyun", item.getString("LineCode"), item.getString("Line"));
            if (carrier == null) continue;
            states.add(new LineRoutingRecordState(carrier, item.getString("RecordId"), item.getString("Value"),
                    item.getIntValue("TTL"), providerRecordEnabled(item.getString("Status")),
                    StringUtils.defaultIfBlank(item.getString("LineCode"), item.getString("Line"))));
        }
        return states;
    }

    private JSONObject findAliyunLineRecord(ProviderAccess access, String zone, String rr, String type, String line) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("DomainName", zone);
        query.put("RRKeyWord", rr);
        query.put("TypeKeyWord", type);
        query.put("PageSize", "500");
        JSONObject records = aliyun(access, "DescribeDomainRecords", query);
        JSONArray list = records.getJSONObject("DomainRecords").getJSONArray("Record");
        if (list == null) return null;
        for (int index = 0; index < list.size(); index++) {
            JSONObject item = list.getJSONObject(index);
            if (rr.equalsIgnoreCase(item.getString("RR"))
                    && type.equalsIgnoreCase(item.getString("Type"))
                    && aliyunLineMatches(item, line)) {
                return item;
            }
        }
        return null;
    }

    static boolean aliyunLineMatches(JSONObject record, String expectedLine) {
        String actualLine = StringUtils.defaultIfBlank(record.getString("LineCode"), record.getString("Line"));
        return expectedLine.equalsIgnoreCase(StringUtils.defaultIfBlank(actualLine, "default"));
    }

    static boolean aliyunLineRecordMatches(JSONObject record, String expectedValue, int expectedTtl) {
        return record != null
                && expectedValue.equals(record.getString("Value"))
                && expectedTtl == record.getIntValue("TTL");
    }

    static String providerLineCarrier(String provider, String lineCode, String lineName) {
        String value = StringUtils.defaultIfBlank(lineCode, lineName);
        String normalized = StringUtils.defaultString(value).trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "default", "默认", "0" -> "default";
            case "telecom", "电信", "中国电信" -> "telecom";
            case "unicom", "联通", "中国联通" -> "unicom";
            case "mobile", "移动", "中国移动" -> "mobile";
            default -> null;
        };
    }

    static boolean providerRecordEnabled(String status) {
        String normalized = StringUtils.defaultString(status).trim().toUpperCase(Locale.ROOT);
        return normalized.isEmpty() || List.of("ENABLE", "ENABLED", "NORMAL").contains(normalized);
    }

    static boolean isDnsPodNoRecordError(String message) {
        String normalized = StringUtils.defaultString(message).toLowerCase(Locale.ROOT);
        return normalized.contains("nodataofrecord") || normalized.contains("no data of record")
                || normalized.contains("没有记录") || normalized.contains("暂无记录");
    }

    static PublicDnsProbe parsePublicDnsProbe(String carrier, String recordType, String responseBody) {
        try {
            JSONObject body = JSON.parseObject(responseBody);
            if (body == null || body.getIntValue("Status") != 0) {
                return new PublicDnsProbe(carrier, List.of(), null, false,
                        "公共 DNS 返回状态 " + (body == null ? "未知" : body.getIntValue("Status")));
            }
            int expectedType = "AAAA".equalsIgnoreCase(recordType) ? 28 : 1;
            JSONArray answers = body.getJSONArray("Answer");
            List<String> values = new ArrayList<>();
            Integer minimumTtl = null;
            if (answers != null) {
                for (int index = 0; index < answers.size(); index++) {
                    JSONObject answer = answers.getJSONObject(index);
                    if (answer.getIntValue("type") != expectedType) continue;
                    String value = StringUtils.removeEnd(StringUtils.trimToEmpty(answer.getString("data")), ".");
                    if (StringUtils.isBlank(value) || values.contains(value)) continue;
                    values.add(value);
                    int ttl = answer.getIntValue("TTL");
                    minimumTtl = minimumTtl == null ? ttl : Math.min(minimumTtl, ttl);
                }
            }
            return new PublicDnsProbe(carrier, values, minimumTtl, true, null);
        } catch (RuntimeException e) {
            return new PublicDnsProbe(carrier, List.of(), null, false, "公共 DNS 响应无法解析");
        }
    }

    private String carrierProbeSubnet(String carrier) {
        return switch (StringUtils.defaultIfBlank(carrier, "default").toLowerCase(Locale.ROOT)) {
            case "telecom" -> "202.96.128.0/24";
            case "unicom" -> "123.125.0.0/24";
            case "mobile" -> "120.196.0.0/24";
            default -> null;
        };
    }

    private String normalizeCarrierLine(String provider, String carrier) {
        String normalized = StringUtils.defaultIfBlank(carrier, "default").toLowerCase(Locale.ROOT);
        if (!List.of("default", "telecom", "unicom", "mobile").contains(normalized)) {
            throw new IllegalArgumentException("不支持的运营商线路");
        }
        if ("aliyun".equals(provider)) return normalized;
        return switch (normalized) {
            case "telecom" -> "电信";
            case "unicom" -> "联通";
            case "mobile" -> "移动";
            default -> "默认";
        };
    }

    private JSONObject aliyun(ProviderAccess access, String action, Map<String, String> actionParams) {
        try {
            Map<String, String> params = new TreeMap<>();
            params.put("Format", "JSON"); params.put("Version", "2015-01-09"); params.put("AccessKeyId", access.keyA);
            params.put("SignatureMethod", "HMAC-SHA1"); params.put("Timestamp", formatAliyunTimestamp(Instant.now()));
            params.put("SignatureVersion", "1.0"); params.put("SignatureNonce", UUID.randomUUID().toString()); params.put("Action", action);
            params.putAll(actionParams);
            String canonical = params.entrySet().stream().map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                    .reduce((a, b) -> a + "&" + b).orElse("");
            String signature = java.util.Base64.getEncoder().encodeToString(hmacSha1((access.keyB + "&").getBytes(StandardCharsets.UTF_8),
                    "GET&%2F&" + encode(canonical)));
            String response = restTemplate.getForObject(buildAliyunRequestUri(canonical, encode(signature)), String.class);
            JSONObject json = JSON.parseObject(response);
            if (json != null && json.containsKey("Code")) throw new IllegalStateException("阿里云 DNS: " + json.getString("Message"));
            return json;
        } catch (HttpStatusCodeException e) {
            throw new IllegalStateException(formatAliyunApiError(e.getResponseBodyAsString()));
        } catch (RestClientException e) {
            throw new IllegalStateException("阿里云 DNS API 连接失败");
        }
        catch (Exception e) { if (e instanceof IllegalStateException) throw (IllegalStateException) e; throw new IllegalStateException("阿里云 DNS 请求签名失败"); }
    }

    private List<String> listAliyunDomains(ProviderAccess access) {
        List<String> domains = new ArrayList<>();
        int pageNumber = 1;
        int pageSize = 100;
        while (domains.size() < MAX_PROVIDER_DOMAINS) {
            JSONObject result = aliyun(access, "DescribeDomains", Map.of(
                    "PageNumber", Integer.toString(pageNumber), "PageSize", Integer.toString(pageSize)));
            List<String> page = extractAliyunDomainNames(result);
            domains.addAll(page);
            int total = result == null ? 0 : result.getIntValue("TotalCount");
            if (page.isEmpty() || page.size() < pageSize || (total > 0 && domains.size() >= total)) break;
            pageNumber++;
        }
        return domains;
    }

    static List<String> extractDnsPodDomainNames(JSONObject response) {
        List<String> domains = new ArrayList<>();
        JSONArray list = response == null ? null : response.getJSONArray("DomainList");
        if (list == null) return domains;
        for (int index = 0; index < list.size(); index++) {
            String name = StringUtils.trimToNull(list.getJSONObject(index).getString("Name"));
            if (name != null) domains.add(name);
        }
        return domains;
    }

    static List<String> extractAliyunDomainNames(JSONObject response) {
        List<String> domains = new ArrayList<>();
        JSONObject container = response == null ? null : response.getJSONObject("Domains");
        JSONArray list = container == null ? null : container.getJSONArray("Domain");
        if (list == null) return domains;
        for (int index = 0; index < list.size(); index++) {
            String name = StringUtils.trimToNull(list.getJSONObject(index).getString("DomainName"));
            if (name != null) domains.add(name);
        }
        return domains;
    }

    private List<String> normalizeProviderDomains(List<String> domains) {
        return new LinkedHashSet<>(domains.stream()
                .map(value -> StringUtils.trimToEmpty(value).toLowerCase(Locale.ROOT))
                .filter(this::validDomain)
                .sorted()
                .limit(MAX_PROVIDER_DOMAINS)
                .toList()).stream().toList();
    }

    static String formatAliyunApiError(String responseBody) {
        try {
            JSONObject body = JSON.parseObject(responseBody);
            String code = body == null ? null : StringUtils.trimToNull(body.getString("Code"));
            String message = body == null ? null : StringUtils.trimToNull(body.getString("Message"));
            if (code != null && message != null) return "阿里云 DNS：" + code + " - " + message;
            if (code != null) return "阿里云 DNS：" + code;
            if (message != null) return "阿里云 DNS：" + message;
        } catch (RuntimeException ignored) {
            // Provider gateway pages must not be copied into the administrator UI.
        }
        return "阿里云 DNS API 请求失败";
    }

    static String formatAliyunTimestamp(Instant instant) {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
                .withZone(ZoneOffset.UTC)
                .format(instant);
    }

    static URI buildAliyunRequestUri(String canonical, String encodedSignature) {
        return URI.create(ALIYUN_API + "?" + canonical + "&Signature=" + encodedSignature);
    }

    private void addHistory(long ruleId, String oldIp, String newIp, String status, String error, long now) {
        jdbcTemplate.update("INSERT INTO dynamic_dns_history (rule_id,old_ip,new_ip,status,error,created_time) VALUES (?,?,?,?,?,?)",
                ruleId, oldIp, newIp, status, error, now);
        jdbcTemplate.update("DELETE FROM dynamic_dns_history WHERE rule_id=? AND id NOT IN (SELECT id FROM (SELECT id FROM dynamic_dns_history WHERE rule_id=? ORDER BY created_time DESC LIMIT 200) keep_rows)",
                ruleId, ruleId);
    }

    private String normalizeProvider(String value) {
        String provider = StringUtils.defaultIfBlank(value, "cloudflare").toLowerCase(Locale.ROOT);
        if (!List.of("cloudflare", "dnspod", "aliyun").contains(provider)) throw new IllegalArgumentException("仅支持 Cloudflare、DNSPod 和阿里云 DNS");
        return provider;
    }

    private String normalizeSourceType(String value) {
        String sourceType = StringUtils.defaultIfBlank(value, "node").trim().toLowerCase(Locale.ROOT);
        if (!List.of("node", "connector").contains(sourceType)) throw new IllegalArgumentException("动态 DNS 检测来源不受支持");
        return sourceType;
    }

    private String providerCredentialHint(String provider) {
        return switch (provider) {
            case "cloudflare" -> "请填写 Cloudflare API Token";
            case "dnspod" -> "请填写腾讯云 SecretId 和 SecretKey";
            default -> "请填写阿里云 AccessKey ID 和 AccessKey Secret";
        };
    }

    private String normalizeRecord(String input, String zone) {
        String value = StringUtils.trimToEmpty(input).toLowerCase(Locale.ROOT);
        if (value.isEmpty() || "@".equals(value)) return zone;
        String fqdn = value.contains(".") ? value : value + "." + zone;
        if (!fqdn.equals(zone) && !fqdn.endsWith("." + zone)) throw new IllegalArgumentException("记录不属于主域名 " + zone);
        if (!validDomain(fqdn)) throw new IllegalArgumentException("记录名称格式不正确");
        return fqdn;
    }

    private boolean validDomain(String value) {
        return value != null && value.length() <= 253 && value.matches("(?i)^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    }

    private String relativeName(String fqdn, String zone) {
        return fqdn.equals(zone) ? "@" : fqdn.substring(0, fqdn.length() - zone.length() - 1);
    }

    private void validateIp(String type, String value) {
        try {
            InetAddress address = InetAddress.getByName(value);
            if (("A".equals(type) && !(address instanceof Inet4Address)) || ("AAAA".equals(type) && !(address instanceof Inet6Address))) {
                throw new IllegalArgumentException();
            }
        } catch (Exception e) { throw new IllegalStateException("Agent 返回的公网地址与记录类型不匹配"); }
    }

    private byte[] hmac(byte[] key, String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }
    private byte[] hmacSha1(byte[] key, String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1"); mac.init(new SecretKeySpec(key, "HmacSHA1"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }
    private String sha256Hex(String value) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
    private String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format("%02x", item & 0xff));
        return value.toString();
    }
    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }
    private String encrypt(String value) { return new AESCrypto(encryptionSecret).encrypt(value); }
    private String decrypt(String value) { return new AESCrypto(encryptionSecret).decryptString(value); }
    private long number(Object value) { return value == null ? 0 : ((Number) value).longValue(); }
    private Long nullableLong(Object value) { return value == null ? null : ((Number) value).longValue(); }
    private boolean truth(Object value) { return value != null && ("1".equals(value.toString()) || Boolean.parseBoolean(value.toString())); }

    public record LineRoutingRecord(String recordId, boolean created, String originalValue, Integer originalTtl) { }
    public record LineRoutingRecordState(String carrier, String recordId, String value, int ttl,
                                         boolean enabled, String providerLine) { }
    public record PublicDnsProbe(String carrier, List<String> answers, Integer ttl, boolean successful, String error) { }

    private static class ProviderAccess {
        final String provider;
        final String keyA;
        final String keyB;
        final String zoneId;
        final String zoneName;
        ProviderAccess(String provider, String keyA, String keyB, String zoneId, String zoneName) {
            this.provider = provider; this.keyA = keyA; this.keyB = keyB; this.zoneId = zoneId; this.zoneName = zoneName;
        }
    }
}
