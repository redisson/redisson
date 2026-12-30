package org.redisson.misc;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

public class RedisURITest {

    @Test
    public void testIPv6() {
        RedisURI uri1 = new RedisURI("redis://2001:db8::1:6379");
        assertThat(uri1.getHost()).isEqualTo("[2001:db8::1]");
        assertThat(uri1.getPort()).isEqualTo(6379);

        RedisURI uri2 = new RedisURI("redis://2001:0db8:0000:0000:0000:ff00:0042:8329:6379");
        assertThat(uri2.getHost()).isEqualTo("[2001:0db8:0000:0000:0000:ff00:0042:8329]");
        assertThat(uri2.getPort()).isEqualTo(6379);
    }

    @Test
    public void testIPv6Braces() {
        RedisURI uri1 = new RedisURI("redis://[2001:db8::1]:6379");
        assertThat(uri1.getHost()).isEqualTo("[2001:db8::1]");
        assertThat(uri1.getPort()).isEqualTo(6379);

        RedisURI uri2 = new RedisURI("redis://[2001:0db8:0000:0000:0000:ff00:0042:8329]:6379");
        assertThat(uri2.getHost()).isEqualTo("[2001:0db8:0000:0000:0000:ff00:0042:8329]");
        assertThat(uri2.getPort()).isEqualTo(6379);
    }

    @Test
    public void testHostname() {
        Assertions.assertThrowsExactly(IllegalArgumentException.class, () -> {
            new RedisURI("redis:///localhost:15319");
        }, "Redis host can't be parsed");
    }

    @Test
    public void testUsernamePassword() {
        RedisURI uri1 = new RedisURI("redis://user:password@compute-1.amazonaws.com:15319");
        assertThat(uri1.getUsername()).isEqualTo("user");
        assertThat(uri1.getPassword()).isEqualTo("password");
    }

    @Test
    public void testToken() {
        RedisURI uri1 = new RedisURI("redis://my-token@compute-1.amazonaws.com:15319");
        assertThat(uri1.getUsername()).isEqualTo(null);
        assertThat(uri1.getPassword()).isEqualTo("my-token");
    }

    @Test
    public void testPasswordMasking() {
        RedisURI uri = new RedisURI("redis://secretPassword@localhost:6379");
        assertThat(uri.toString()).doesNotContain("secretPassword");
        assertThat(uri.toString()).contains("***");
    }

    @Test
    public void testUsernamePasswordMasking() {
        RedisURI uri = new RedisURI("redis://user:secretPassword@localhost:6379");
        assertThat(uri.toString()).doesNotContain("user");
        assertThat(uri.toString()).doesNotContain("secretPassword");
        assertThat(uri.toString()).contains("***");
    }

    @Test
    public void testNoCredentialsMasking() {
        RedisURI uri = new RedisURI("redis://localhost:6379");
        assertThat(uri.toString()).isEqualTo("redis://localhost:6379");
    }

    @Test
    public void testCredentialsCopyConstructor() {
        RedisURI base = new RedisURI("redis://192.168.0.10:6379");

        RedisURI uri = new RedisURI("alice", "secret", base);

        assertThat(uri.getUsername()).isEqualTo("alice");
        assertThat(uri.getPassword()).isEqualTo("secret");
        assertThat(uri.getScheme()).isEqualTo("redis");
        assertThat(uri.getHost()).isEqualTo("192.168.0.10");
        assertThat(uri.getPort()).isEqualTo(6379);
    }

    @Test
    public void testCredentialsCopyConstructorPasswordOnly() {
        RedisURI base = new RedisURI("rediss://192.168.0.10:6379");

        RedisURI uri = new RedisURI(null, "secret", base);

        assertThat(uri.getUsername()).isNull();
        assertThat(uri.getPassword()).isEqualTo("secret");
        assertThat(uri.getScheme()).isEqualTo("rediss");
        assertThat(uri.isSsl()).isTrue();
        assertThat(uri.getHost()).isEqualTo("192.168.0.10");
        assertThat(uri.getPort()).isEqualTo(6379);
    }

    @Test
    public void testEqualsUnresolvedAddress() {
        RedisURI uri = new RedisURI("redis://localhost:6379");

        // An unresolved address has no InetAddress, so comparing against a different
        // host must return false instead of throwing a NullPointerException
        assertThat(uri.equals(InetSocketAddress.createUnresolved("example.com", 6379))).isFalse();
        assertThat(uri.equals(InetSocketAddress.createUnresolved("localhost", 6379))).isTrue();
        assertThat(uri.equals(InetSocketAddress.createUnresolved("localhost", 6380))).isFalse();
    }

    @Test
    public void testPlusInCredentials() {
        RedisURI uri1 = new RedisURI("redis://abc+def==@localhost:6379");
        assertThat(uri1.getUsername()).isNull();
        assertThat(uri1.getPassword()).isEqualTo("abc+def==");

        RedisURI uri2 = new RedisURI("redis://us+er:pa+ss@localhost:6379");
        assertThat(uri2.getUsername()).isEqualTo("us+er");
        assertThat(uri2.getPassword()).isEqualTo("pa+ss");

        RedisURI uri3 = new RedisURI("redis://user:pa%2Bss%20word%40@localhost:6379");
        assertThat(uri3.getUsername()).isEqualTo("user");
        assertThat(uri3.getPassword()).isEqualTo("pa+ss word@");
    }

}
