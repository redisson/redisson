package io.quarkus.redisson.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.netty.channel.uring.IoUring;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.WithTestResource;
import org.redisson.api.RedissonClient;
import org.redisson.config.TransportMode;

/**
 * The IO_URING transport mode works with the Netty transport the extension brings.
 */
@WithTestResource(RedisTestResource.class)
public class IoUringTransportTest {

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .overrideConfigKey("quarkus.redisson.transport-mode", "IO_URING");

    // looked up after the check below: the client can only be created where the kernel allows io_uring
    @Inject
    Instance<RedissonClient> redisson;

    @Test
    public void testClientWorksOverIoUring() {
        // IoUring resolves only if the extension brought the transport; whether the kernel allows io_uring depends
        // on the machine running the test
        assumeTrue(IoUring.isAvailable(), () -> "io_uring isn't available: " + IoUring.unavailabilityCause());

        RedissonClient client = redisson.get();
        assertEquals(TransportMode.IO_URING, client.getConfig().getTransportMode());
        client.getBucket("ioUring").set("value");
        assertEquals("value", client.getBucket("ioUring").get());
    }

}
