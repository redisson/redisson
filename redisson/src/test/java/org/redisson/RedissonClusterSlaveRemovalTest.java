package org.redisson;

import nl.altindag.log.LogCaptor;
import org.junit.jupiter.api.Test;
import org.redisson.RedissonMaintenanceNotificationsTest.FakeRedis;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.ConstantDelay;
import org.redisson.config.Protocol;
import org.redisson.connection.MasterSlaveEntry;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class RedissonClusterSlaveRemovalTest {

    private static final String MASTER_ID = "0000000000000000000000000000000000000001";
    private static final String SLAVE_ID = "0000000000000000000000000000000000000002";
    private static final String REPLACED_SLAVE_ID = "0000000000000000000000000000000000000003";

    private static String master(FakeRedis server) {
        return MASTER_ID + " 127.0.0.1:" + server.port() + "@" + (server.port() + 10000)
                + " master - 0 0 1 connected 0-16383\n";
    }

    private static String slave(String id, FakeRedis server, String flags) {
        String linkState = flags.contains("fail") ? "disconnected" : "connected";
        return id + " 127.0.0.1:" + server.port() + "@" + (server.port() + 10000)
                + " " + flags + " " + MASTER_ID + " 0 0 1 " + linkState + "\n";
    }

    private static void clusterNodes(String value, FakeRedis... nodes) {
        for (FakeRedis node : nodes) {
            node.clusterNodes = value;
        }
    }

    private static long scans(FakeRedis... nodes) {
        return Arrays.stream(nodes).mapToLong(node -> node.count("CLUSTER", "NODES")).sum();
    }

    // a scan is scheduled once the previous one is processed
    private static void awaitScans(int amount, FakeRedis... nodes) {
        long current = scans(nodes);
        await().atMost(Duration.ofSeconds(10)).until(() -> scans(nodes) >= current + amount);
    }

    @Test
    void testRemovedSlaveListedAsFailedAgainIsNotUnfrozen() throws Exception {
        LogCaptor entryLog = LogCaptor.forClass(MasterSlaveEntry.class);
        try (FakeRedis master = new FakeRedis(new ConcurrentHashMap<>());
             FakeRedis slave = new FakeRedis(new ConcurrentHashMap<>());
             FakeRedis replacedSlave = new FakeRedis(new ConcurrentHashMap<>())) {
            FakeRedis[] nodes = {master, slave, replacedSlave};
            String topology = master(master) + slave(SLAVE_ID, slave, "slave");
            String withFailedSlave = topology + slave(REPLACED_SLAVE_ID, replacedSlave, "slave,fail");
            clusterNodes(topology + slave(REPLACED_SLAVE_ID, replacedSlave, "slave"), nodes);

            Config config = new Config();
            config.setProtocol(Protocol.RESP3);
            config.useClusterServers()
                    .addNodeAddress(master.address())
                    .setScanInterval(50)
                    .setConnectTimeout(300)
                    .setTimeout(300)
                    .setRetryAttempts(1)
                    .setRetryDelay(new ConstantDelay(Duration.ofMillis(10)))
                    .setMasterConnectionMinimumIdleSize(1)
                    .setSlaveConnectionMinimumIdleSize(1)
                    .setSubscriptionConnectionMinimumIdleSize(1)
                    .setSubscriptionConnectionPoolSize(1);
            RedissonClient redisson = Redisson.create(config);
            try {
                await().atMost(Duration.ofSeconds(5)).until(() -> !replacedSlave.openConnections().isEmpty());

                // the node is replaced, nothing accepts connections at its address anymore
                replacedSlave.helloFails = true;
                clusterNodes(withFailedSlave, nodes);
                await().atMost(Duration.ofSeconds(5)).until(() -> replacedSlave.openConnections().isEmpty());

                // forgotten by the node a scan reads, then listed as failed by a node that hasn't forgotten it yet,
                // like while the nodes of a cluster are replaced one by one
                clusterNodes(topology, nodes);
                awaitScans(3, nodes);
                clusterNodes(withFailedSlave, nodes);
                awaitScans(3, nodes);

                // forgotten by every node
                clusterNodes(topology, nodes);
                awaitScans(2, nodes);

                int connections = replacedSlave.connections.size();
                entryLog.clearLogs();
                awaitScans(5, nodes);

                assertThat(replacedSlave.connections).hasSize(connections);
                assertThat(entryLog.getErrorLogs()).noneMatch(log -> log.startsWith("Unable to unfreeze entry"));
            } finally {
                redisson.shutdown();
            }
        }
    }

}
