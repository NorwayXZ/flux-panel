package com.admin.service;

import com.admin.common.utils.AESCrypto;
import com.alibaba.fastjson2.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lightweight IP reputation client retained solely for residential exit pool fraud-score filtering.
 * Standalone node IP-quality scanning, blacklists and background worker threads were removed.
 */
@Service
public class IpQualityService {
    private final JdbcTemplate jdbcTemplate;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final AESCrypto crypto;

    public IpQualityService(JdbcTemplate jdbcTemplate, @Value("${jwt-secret}") String secret) {
        this.jdbcTemplate = jdbcTemplate;
        this.crypto = new AESCrypto(secret + ":ip-quality");
    }

    public Map<String, Object> providerStatus() {
        Map<String, Object> row = providerRow();
        return Map.of(
                "ipqsConfigured", StringUtils.isNotBlank(Objects.toString(row.get("ipqs_api_key"), "")),
                "abuseipdbConfigured", StringUtils.isNotBlank(Objects.toString(row.get("abuseipdb_api_key"), "")));
    }

    public Map<String, Object> saveProviders(Map<String, Object> input) {
        Map<String, Object> safe = input == null ? Map.of() : input;
        Map<String, Object> current = providerRow();
        String ipqs = secretValue(safe.get("ipqsApiKey"), Boolean.TRUE.equals(safe.get("clearIpqs")), current.get("ipqs_api_key"));
        String abuse = secretValue(safe.get("abuseipdbApiKey"), Boolean.TRUE.equals(safe.get("clearAbuseipdb")), current.get("abuseipdb_api_key"));
        jdbcTemplate.update(
                "INSERT INTO ip_quality_provider_setting(id,ipqs_api_key,abuseipdb_api_key,updated_time) VALUES(1,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE ipqs_api_key=VALUES(ipqs_api_key),abuseipdb_api_key=VALUES(abuseipdb_api_key),updated_time=VALUES(updated_time)",
                ipqs, abuse, System.currentTimeMillis());
        return providerStatus();
    }

    public boolean reputationConfigured() {
        Map<String, Object> status = providerStatus();
        return Boolean.TRUE.equals(status.get("ipqsConfigured")) || Boolean.TRUE.equals(status.get("abuseipdbConfigured"));
    }

    public JSONObject reputation(String ip) {
        JSONObject sources = new JSONObject();
        Integer ipqs = queryIpqs(ip, sources);
        Integer abuse = queryAbuse(ip, sources);
        JSONObject result = new JSONObject();
        Map<String, Object> status = providerStatus();
        result.put("configured", Boolean.TRUE.equals(status.get("ipqsConfigured")) || Boolean.TRUE.equals(status.get("abuseipdbConfigured")));
        result.put("ipqsScore", ipqs);
        result.put("abuseScore", abuse);
        result.put("sources", sources);
        return result;
    }

    private Integer queryIpqs(String ip, JSONObject sources) {
        String key = decrypt(providerRow().get("ipqs_api_key"));
        JSONObject source = new JSONObject();
        source.put("name", "IPQualityScore");
        source.put("configured", StringUtils.isNotBlank(key));
        if (StringUtils.isBlank(key)) {
            source.put("status", "not_configured");
            sources.put("ipqualityscore", source);
            return null;
        }
        try {
            JSONObject data = queryJson(HttpRequest.newBuilder(
                    URI.create("https://www.ipqualityscore.com/api/json/ip/" + key + "/" + ip
                            + "?strictness=1&allow_public_access_points=true&lighter_penalties=true&mobile=true"))
                    .timeout(Duration.ofSeconds(8)).GET().build());
            if (!data.getBooleanValue("success")) {
                throw new IllegalStateException(StringUtils.defaultIfBlank(data.getString("message"), "服务返回失败"));
            }
            int score = data.getIntValue("fraud_score");
            source.put("status", "success");
            source.put("score", score);
            source.put("proxy", data.getBoolean("proxy"));
            source.put("vpn", data.getBoolean("vpn"));
            source.put("tor", data.getBoolean("tor"));
            source.put("recentAbuse", data.getBoolean("recent_abuse"));
            source.put("bot", data.getBoolean("bot_status"));
            sources.put("ipqualityscore", source);
            return score;
        } catch (Exception e) {
            source.put("status", "failed");
            source.put("error", concise(e.getMessage()));
            sources.put("ipqualityscore", source);
            return null;
        }
    }

    private Integer queryAbuse(String ip, JSONObject sources) {
        String key = decrypt(providerRow().get("abuseipdb_api_key"));
        JSONObject source = new JSONObject();
        source.put("name", "AbuseIPDB");
        source.put("configured", StringUtils.isNotBlank(key));
        if (StringUtils.isBlank(key)) {
            source.put("status", "not_configured");
            sources.put("abuseipdb", source);
            return null;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("https://api.abuseipdb.com/api/v2/check?ipAddress=" + ip + "&maxAgeInDays=90&verbose=true"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Key", key)
                    .header("Accept", "application/json")
                    .GET().build();
            JSONObject root = queryJson(request);
            JSONObject data = root.getJSONObject("data");
            if (data == null) throw new IllegalStateException("服务未返回 data");
            int score = data.getIntValue("abuseConfidenceScore");
            source.put("status", "success");
            source.put("score", score);
            source.put("totalReports", data.getIntValue("totalReports"));
            source.put("lastReportedAt", data.getString("lastReportedAt"));
            source.put("usageType", data.getString("usageType"));
            sources.put("abuseipdb", source);
            return score;
        } catch (Exception e) {
            source.put("status", "failed");
            source.put("error", concise(e.getMessage()));
            sources.put("abuseipdb", source);
            return null;
        }
    }

    private JSONObject queryJson(HttpRequest request) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + response.statusCode());
        }
        return JSONObject.parseObject(response.body());
    }

    private Map<String, Object> providerRow() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT ipqs_api_key,abuseipdb_api_key FROM ip_quality_provider_setting WHERE id=1");
        return rows.isEmpty() ? Map.of("ipqs_api_key", "", "abuseipdb_api_key", "") : rows.get(0);
    }

    private String secretValue(Object value, boolean clear, Object existing) {
        if (clear) return null;
        String raw = value == null ? "" : String.valueOf(value).trim();
        return raw.isEmpty() ? Objects.toString(existing, null) : crypto.encrypt(raw);
    }

    private String decrypt(Object encrypted) {
        if (encrypted == null || StringUtils.isBlank(String.valueOf(encrypted))) return null;
        try {
            return crypto.decryptString(String.valueOf(encrypted));
        } catch (Exception e) {
            return null;
        }
    }

    private static String concise(String value) {
        if (StringUtils.isBlank(value)) return "未知错误";
        String trimmed = value.trim();
        return trimmed.length() > 480 ? trimmed.substring(0, 480) : trimmed;
    }
}
