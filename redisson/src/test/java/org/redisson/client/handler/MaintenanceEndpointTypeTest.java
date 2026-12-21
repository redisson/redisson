package org.redisson.client.handler;

import io.netty.channel.local.LocalAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.redisson.config.MaintenanceEndpointType;

import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceEndpointTypeTest {

    @ParameterizedTest
    @CsvSource({
            "127.0.0.1, false, INTERNAL_IP",
            "127.0.0.1, true, INTERNAL_FQDN",
            "10.1.2.3, false, INTERNAL_IP",
            "172.16.0.1, false, INTERNAL_IP",
            "192.168.10.20, true, INTERNAL_FQDN",
            "169.254.1.1, false, INTERNAL_IP",
            "::1, false, INTERNAL_IP",
            "fe80::1, false, INTERNAL_IP",
            "fd12:3456::1, true, INTERNAL_FQDN",
            "fc00::1, false, INTERNAL_IP",
            "8.8.8.8, false, EXTERNAL_IP",
            "8.8.8.8, true, EXTERNAL_FQDN",
            "172.32.0.1, false, EXTERNAL_IP",
            "100.64.0.1, false, EXTERNAL_IP",
            "2001:4860:4860::8888, true, EXTERNAL_FQDN",
    })
    void testResolve(String ip, boolean ssl, MaintenanceEndpointType expected) {
        assertThat(BaseConnectionHandler.resolveEndpointType(new InetSocketAddress(ip, 6379), ssl)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"false, EXTERNAL_IP", "true, EXTERNAL_FQDN"})
    void testResolveWithoutInetAddress(boolean ssl, MaintenanceEndpointType expected) {
        assertThat(BaseConnectionHandler.resolveEndpointType(new LocalAddress("test"), ssl)).isEqualTo(expected);
        assertThat(BaseConnectionHandler.resolveEndpointType(InetSocketAddress.createUnresolved("redis.example.com", 6379), ssl))
                .isEqualTo(expected);
    }

}
