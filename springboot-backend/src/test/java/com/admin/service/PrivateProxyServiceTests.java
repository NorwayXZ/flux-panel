package com.admin.service;

import com.admin.entity.PrivateProxy;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PrivateProxyServiceTests {

    @Test
    void duplicateChecksReturnBusyWithoutWaitingForTheActiveProbe() throws Exception {
        var mapper = org.mockito.Mockito.mock(com.admin.mapper.PrivateProxyMapper.class);
        var service = new PrivateProxyService(mapper, null, null, null, null, null, null,
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class), null, null, null, null, null, "test-secret");
        var proxy = new PrivateProxy();
        proxy.setId(32L);
        var lock = new java.util.concurrent.locks.ReentrantLock();
        @SuppressWarnings("unchecked")
        var locks = (java.util.Map<Long, java.util.concurrent.locks.ReentrantLock>)
                org.springframework.test.util.ReflectionTestUtils.getField(service, "checkLocks");
        locks.put(proxy.getId(), lock);
        var acquired = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            executor.submit(() -> {
                lock.lock();
                try {
                    acquired.countDown();
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    lock.unlock();
                }
            });
            assertTrue(acquired.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var duplicate = executor.submit(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    service, "runCheck", proxy, new com.admin.entity.Node()));
            assertNull(duplicate.get(1, java.util.concurrent.TimeUnit.SECONDS));
            org.mockito.Mockito.verifyNoInteractions(mapper);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void assignsUniqueDatabaseSafeRuntimeNamesBeforeInsert() {
        PrivateProxy first = new PrivateProxy();
        PrivateProxy second = new PrivateProxy();

        PrivateProxyService.assignRuntimeNames(first, true);
        PrivateProxyService.assignRuntimeNames(second, true);

        assertTrue(first.getServiceName().startsWith("private-proxy-"));
        assertTrue(first.getAdmissionName().startsWith("private-proxy-admission-"));
        assertFalse(first.getServiceName().isBlank());
        assertTrue(first.getServiceName().length() <= 120);
        assertTrue(first.getAdmissionName().length() <= 120);
        assertNotEquals(first.getServiceName(), second.getServiceName());
        assertNotEquals(first.getAdmissionName(), second.getAdmissionName());
    }

    @Test
    void omitsAdmissionNameWhenNoSourceAllowlistExists() {
        PrivateProxy proxy = new PrivateProxy();

        PrivateProxyService.assignRuntimeNames(proxy, false);

        assertFalse(proxy.getServiceName().isBlank());
        assertNull(proxy.getAdmissionName());
    }

    @Test
    void resetsGrantedProxyFlowOnlyAfterMonthlyThreshold() {
        ZoneId zone = ZoneId.systemDefault();
        long before = LocalDate.of(2026, 8, 10).atStartOfDay(zone).plusHours(23).toInstant().toEpochMilli();
        long threshold = LocalDate.of(2026, 8, 11).atStartOfDay(zone).toInstant().toEpochMilli();
        long previousMonth = LocalDate.of(2026, 7, 11).atStartOfDay(zone).toInstant().toEpochMilli();
        long twoMonthsAgo = LocalDate.of(2026, 6, 11).atStartOfDay(zone).toInstant().toEpochMilli();

        assertFalse(PrivateProxyService.shouldResetFlow(11, previousMonth, before));
        assertTrue(PrivateProxyService.shouldResetFlow(11, twoMonthsAgo, before));
        assertTrue(PrivateProxyService.shouldResetFlow(11, previousMonth, threshold));
        assertFalse(PrivateProxyService.shouldResetFlow(11, threshold, threshold + 60_000L));
        assertFalse(PrivateProxyService.shouldResetFlow(0, previousMonth, threshold));
    }

    @Test
    void hidesInternalLimiterPolicyFromOrdinaryUsers() {
        PrivateProxy proxy = new PrivateProxy();
        proxy.setSpeedLimitMbps(100);
        proxy.setSpeedLimitSupported(true);

        PrivateProxyService.hideInternalGrantPolicy(proxy, false);

        assertNull(proxy.getSpeedLimitMbps());
        assertNull(proxy.getSpeedLimitSupported());
    }

    @Test
    void keepsInternalLimiterPolicyForAdministrators() {
        PrivateProxy proxy = new PrivateProxy();
        proxy.setSpeedLimitMbps(100);
        proxy.setSpeedLimitSupported(true);

        PrivateProxyService.hideInternalGrantPolicy(proxy, true);

        assertTrue(proxy.getSpeedLimitMbps() == 100);
        assertTrue(proxy.getSpeedLimitSupported());
    }

    @Test
    void calculatesRuntimeTrafficDeltaAcrossProcessRestart() {
        assertEquals(300L, PrivateProxyService.runtimeTrafficDelta(1_300L, 1_000L));
        assertEquals(200L, PrivateProxyService.runtimeTrafficDelta(200L, 1_000L));
        assertEquals(0L, PrivateProxyService.runtimeTrafficDelta(-1L, 500L));
    }

    @Test void classicShadowsocksCanUseMysteriumRoutingAndReturnToDirect() {
        PrivateProxy proxy = new PrivateProxy();
        proxy.setProxyType("shadowsocks");
        proxy.setExitType("mysterium");
        assertTrue(ProxyRoutingService.supports("shadowsocks"));
        ProxyRoutingService routing = new ProxyRoutingService(null, null, null, null, null, null);
        assertTrue(routing.active(proxy));
        proxy.setExitType("node");
        assertFalse(routing.active(proxy));
        proxy.setRouteRules("[{\"match\":\"domain_suffix\",\"values\":[\"example.com\"],\"exit\":\"mysterium:US\"}]");
        assertTrue(routing.active(proxy));
        assertFalse(ProxyRoutingService.supports("wireguard"));
        assertFalse(ProxyRoutingService.supports("tsubasa"));
        assertTrue(PrivateProxyService.isUdpAdvancedRuntime("tsubasa"));
        assertEquals("Tsubasa", PrivateProxyService.protocolLabel("tsubasa"));
    }

    @Test void existingRemoteTokenCanSwitchMysteriumWithoutResettingTheLink() {
        var mapper = org.mockito.Mockito.mock(com.admin.mapper.PrivateProxyMapper.class);
        var mysterium = org.mockito.Mockito.mock(MysteriumService.class);
        var service = new PrivateProxyService(mapper, null, null, null, null, null, null,
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class), null, null, null, null, mysterium, "test-secret");
        PrivateProxy proxy = new PrivateProxy();
        proxy.setNodeId(7L); proxy.setExitType("mysterium"); proxy.setExitCountry("US"); proxy.setState("active");
        proxy.setExitSwitchToken("a".repeat(48));
        org.mockito.Mockito.when(mapper.selectOne(org.mockito.ArgumentMatchers.any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(proxy);
        org.mockito.Mockito.when(mysterium.reconnect(7L, "US", "远程切换", 0L)).thenReturn(com.admin.common.lang.R.ok(java.util.Map.of("exitIp", "192.0.2.2")));
        assertEquals(0, service.switchExitByToken(proxy.getExitSwitchToken()).getCode());
        assertEquals("a".repeat(48), proxy.getExitSwitchToken());
        org.mockito.Mockito.verify(mysterium).reconnect(7L, "US", "远程切换", 0L);
        proxy.setId(42L); proxy.setMysteriumIndependent(true);
        org.mockito.Mockito.when(mysterium.reconnect(7L, "US", "远程切换", 42L)).thenReturn(com.admin.common.lang.R.ok());
        assertEquals(0, service.switchExitByToken(proxy.getExitSwitchToken()).getCode());
        org.mockito.Mockito.verify(mysterium).reconnect(7L, "US", "远程切换", 42L);
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).update(org.mockito.ArgumentMatchers.<PrivateProxy>any(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.clearInvocations(mapper);
        assertNotEquals(0, service.switchExitByToken("bad-token").getCode());
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }
}
