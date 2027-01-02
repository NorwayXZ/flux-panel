package com.admin.service;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamicDnsServiceTests {
    @Test
    void pendingPublicRecordCleanupKeepsOriginalProviderAvailableAfterLocalConversion() {
        var jdbc = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var service = new DynamicDnsService(jdbc, org.mockito.Mockito.mock(org.springframework.web.client.RestTemplate.class),
                org.mockito.Mockito.mock(TelegramNotificationService.class));
        org.mockito.Mockito.when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("JSON_EXTRACT"),
                org.mockito.ArgumentMatchers.eq(Integer.class), org.mockito.ArgumentMatchers.eq(5L))).thenReturn(1);
        org.junit.jupiter.api.Assertions.assertNotEquals(0, service.deleteProvider(5L).getCode());
        org.mockito.Mockito.verify(jdbc, org.mockito.Mockito.never()).update(org.mockito.ArgumentMatchers.startsWith("DELETE FROM dynamic_dns_provider"), org.mockito.ArgumentMatchers.anyLong());
    }
    @Test
    void pausesRulesWhoseDetectionNodeWasDeleted() {
        var jdbc = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var service = new DynamicDnsService(jdbc, org.mockito.Mockito.mock(org.springframework.web.client.RestTemplate.class),
                org.mockito.Mockito.mock(TelegramNotificationService.class));
        org.mockito.Mockito.when(jdbc.queryForObject("SELECT COUNT(*) FROM node WHERE id=?", Integer.class, 12L)).thenReturn(0);
        org.mockito.Mockito.when(jdbc.queryForObject("SELECT COUNT(*) FROM node WHERE id=?", Integer.class, 13L)).thenReturn(1);
        org.mockito.Mockito.when(jdbc.queryForList("SELECT * FROM dynamic_dns_rule WHERE id=?", 9L)).thenReturn(List.of(
                new java.util.HashMap<>(java.util.Map.of("id", 9L, "name", "PQS", "source_type", "node", "node_id", 12L, "last_status", "error"))));

        assertEquals(null, service.missingSource(java.util.Map.of("source_type", "node", "node_id", 13L)));
        org.junit.jupiter.api.Assertions.assertTrue(service.missingSource(java.util.Map.of("source_type", "node", "node_id", 12L)).contains("已被删除"));
        org.junit.jupiter.api.Assertions.assertNotEquals(0, service.runNow(9L).getCode());
        org.mockito.Mockito.verify(jdbc).update(org.mockito.ArgumentMatchers.startsWith("UPDATE dynamic_dns_rule SET enabled=0"),
                org.mockito.ArgumentMatchers.contains("已被删除"), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.eq(9L));
    }

    @Test
    void formatsAliyunApiErrorsWithoutDroppingTheProviderCode() {
        assertEquals(
                "阿里云 DNS：Forbidden.RAM - User not authorized to operate on the specified resource",
                DynamicDnsService.formatAliyunApiError("{\"Code\":\"Forbidden.RAM\",\"Message\":\"User not authorized to operate on the specified resource\"}"));
    }

    @Test
    void hidesUnexpectedGatewayBodies() {
        assertEquals("阿里云 DNS API 请求失败", DynamicDnsService.formatAliyunApiError("<html>bad gateway</html>"));
    }

    @Test
    void formatsAliyunTimestampsWithoutFractionalSeconds() {
        assertEquals("2026-07-28T07:19:50Z", DynamicDnsService.formatAliyunTimestamp(
                Instant.parse("2026-07-28T07:19:50.123456Z")));
    }

    @Test
    void keepsAliyunQueryParametersEncodedExactlyOnce() {
        String rawQuery = DynamicDnsService.buildAliyunRequestUri(
                "Timestamp=2026-07-28T07%3A19%3A50Z", "abc%2Bdef%3D").getRawQuery();
        assertEquals("Timestamp=2026-07-28T07%3A19%3A50Z&Signature=abc%2Bdef%3D", rawQuery);
    }

    @Test
    void identifiesAliyunCarrierRecordsByLineCode() {
        JSONObject record = JSONObject.parseObject("{\"Line\":\"中国电信\",\"LineCode\":\"telecom\"}");
        assertEquals(true, DynamicDnsService.aliyunLineMatches(record, "telecom"));
    }

    @Test
    void acceptsAliyunDuplicateOnlyWhenTheExistingRecordAlreadyMatches() {
        JSONObject record = JSONObject.parseObject("{\"Value\":\"34.150.15.102\",\"TTL\":600}");
        assertEquals(true, DynamicDnsService.aliyunLineRecordMatches(record, "34.150.15.102", 600));
        assertEquals(false, DynamicDnsService.aliyunLineRecordMatches(record, "8.218.90.244", 600));
    }

    @Test
    void givesEveryCloudflareZoneAUniqueSelectorKey() {
        assertEquals("dns:7:101", DynamicDnsService.providerOptionKey("dns", 7L, 101L));
        assertEquals("dns:7:102", DynamicDnsService.providerOptionKey("dns", 7L, 102L));
        assertEquals("dynamic:9", DynamicDnsService.providerOptionKey("dynamic", 9L, null));
    }

    @Test
    void extractsDnsPodAccountDomains() {
        JSONObject response = JSONObject.parseObject("{\"DomainList\":[{\"Name\":\"766733.xyz\"},{\"Name\":\"example.com\"}]}");
        assertEquals(List.of("766733.xyz", "example.com"), DynamicDnsService.extractDnsPodDomainNames(response));
    }

    @Test
    void extractsAliyunAccountDomains() {
        JSONObject response = JSONObject.parseObject("{\"Domains\":{\"Domain\":[{\"DomainName\":\"766733.xyz\"},{\"DomainName\":\"example.com\"}]}}");
        assertEquals(List.of("766733.xyz", "example.com"), DynamicDnsService.extractAliyunDomainNames(response));
    }

    @Test
    void acceptsEmptyProviderDomainResponses() {
        assertEquals(List.of(), DynamicDnsService.extractDnsPodDomainNames(new JSONObject()));
        assertEquals(List.of(), DynamicDnsService.extractAliyunDomainNames(new JSONObject()));
    }

    @Test
    void mapsProviderLineNamesToStableCarrierKeys() {
        assertEquals("default", DynamicDnsService.providerLineCarrier("dnspod", null, "默认"));
        assertEquals("telecom", DynamicDnsService.providerLineCarrier("dnspod", null, "电信"));
        assertEquals("unicom", DynamicDnsService.providerLineCarrier("aliyun", "unicom", "中国联通"));
        assertEquals("mobile", DynamicDnsService.providerLineCarrier("aliyun", "mobile", "中国移动"));
    }

    @Test
    void usesProviderMinimumTtlInsteadOfPretendingAliyunSupportsSixtySeconds() {
        assertEquals(60, DynamicDnsService.lineRoutingMinimumTtl("dnspod"));
        assertEquals(600, DynamicDnsService.lineRoutingMinimumTtl("aliyun"));
    }

    @Test
    void parsesPublicDnsAnswersAndTheirRemainingTtl() {
        DynamicDnsService.PublicDnsProbe probe = DynamicDnsService.parsePublicDnsProbe(
                "mobile", "A", "{\"Status\":0,\"Answer\":[{\"type\":1,\"data\":\"8.218.90.244.\",\"TTL\":47}]}" );
        assertEquals(List.of("8.218.90.244"), probe.answers());
        assertEquals(47, probe.ttl());
        assertEquals(true, probe.successful());
    }

    @Test
    void treatsDnsPodNoRecordResponsesAsAnEmptyRecordSet() {
        assertEquals(true, DynamicDnsService.isDnsPodNoRecordError(
                "DNSPod [ResourceNotFound.NoDataOfRecord]: 暂无记录"));
        assertEquals(false, DynamicDnsService.isDnsPodNoRecordError(
                "DNSPod [AuthFailure.SignatureFailure]: 签名错误"));
    }

    @Test
    void syncDetectedNodeIpUpdatesNodeTunnelAssetAndNotifiesFailover() {
        var jdbc = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var failover = org.mockito.Mockito.mock(CrossEntryFailoverService.class);
        var service = new DynamicDnsService(jdbc, org.mockito.Mockito.mock(org.springframework.web.client.RestTemplate.class),
                org.mockito.Mockito.mock(TelegramNotificationService.class));
        service.setCrossEntryFailoverService(failover);

        java.util.Map<String, Object> rule = java.util.Map.of(
                "id", 15L,
                "source_type", "node",
                "node_id", 21L,
                "record_name", "ali1.example.com",
                "sync_node_ip", 1
        );
        service.syncDetectedNodeIp(rule, "A", "47.242.88.99", 5000L);

        org.mockito.Mockito.verify(jdbc).update(
                "UPDATE node SET ip=?,updated_time=? WHERE id=? AND (ip IS NULL OR ip<>?)",
                "47.242.88.99", 5000L, 21L, "47.242.88.99");
        org.mockito.Mockito.verify(jdbc).update(
                "UPDATE tunnel SET in_ip=?,updated_time=? WHERE in_node_id=? AND (in_ip IS NULL OR in_ip<>?)",
                "47.242.88.99", 5000L, 21L, "47.242.88.99");
        org.mockito.Mockito.verify(jdbc).update(
                "UPDATE server_asset SET ipv4=?,updated_time=? WHERE node_id=? AND (ipv4 IS NULL OR ipv4<>?)",
                "47.242.88.99", 5000L, 21L, "47.242.88.99");
        org.mockito.Mockito.verify(failover).notifyNodePublicIp(21L, "ali1.example.com", "A", "47.242.88.99");
    }

    @Test
    void syncAppliedNodeDomainBindsServerIpAndTunnelOutIpOnlyWhenSyncEnabled() {
        var jdbc = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var service = new DynamicDnsService(jdbc, org.mockito.Mockito.mock(org.springframework.web.client.RestTemplate.class),
                org.mockito.Mockito.mock(TelegramNotificationService.class));

        service.syncAppliedNodeDomain(java.util.Map.of(
                "source_type", "node",
                "node_id", 21L,
                "record_name", "ali1.example.com",
                "sync_node_ip", 0
        ), "A", 6000L);
        org.mockito.Mockito.verifyNoInteractions(jdbc);

        service.syncAppliedNodeDomain(java.util.Map.of(
                "source_type", "node",
                "node_id", 21L,
                "record_name", "ali1.example.com",
                "sync_node_ip", 1
        ), "A", 6000L);
        org.mockito.Mockito.verify(jdbc).update(
                "UPDATE node SET server_ip=?,updated_time=? WHERE id=? AND (server_ip IS NULL OR server_ip<>?)",
                "ali1.example.com", 6000L, 21L, "ali1.example.com");
        org.mockito.Mockito.verify(jdbc).update(
                "UPDATE tunnel SET out_ip=?,updated_time=? WHERE out_node_id=? AND (out_ip IS NULL OR out_ip<>?)",
                "ali1.example.com", 6000L, 21L, "ali1.example.com");
    }
}
