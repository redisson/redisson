/**
 * Copyright (c) 2013-2026 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.connection;

import io.netty.channel.ChannelFuture;
import org.redisson.api.NodeType;
import org.redisson.api.RFuture;
import org.redisson.client.RedisClient;
import org.redisson.client.RedisConnection;
import org.redisson.client.RedisException;
import org.redisson.client.RedisPubSubConnection;
import org.redisson.client.protocol.CommandData;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.misc.WrappedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class ClientConnectionsEntry {

    final Logger log = LoggerFactory.getLogger(getClass());

    private final ConnectionsHolder<RedisConnection> connectionsHolder;

    private final ConnectionsHolder<RedisPubSubConnection> pubSubConnectionsHolder;

    private final TrackedConnectionsHolder trackedConnectionsHolder;

    public enum FreezeReason {MANAGER, RECONNECT}

    private volatile FreezeReason freezeReason;
    final RedisClient client;

    private final NodeType nodeType;
    private final IdleConnectionWatcher idleConnectionWatcher;
    private final ConnectionManager connectionManager;
    private final MasterSlaveServersConfig config;

    private volatile boolean initialized = false;

    private volatile String availabilityZone;

    private volatile CompletableFuture<Void> availabilityZoneRead = CompletableFuture.completedFuture(null);

    private final WrappedLock lock = new WrappedLock();

    private final Map<RedisConnection, ConnectionsHolder<?>> connection2holder = new ConcurrentHashMap<>();

    public ClientConnectionsEntry(RedisClient client, int poolMinSize, int poolMaxSize,
                                  ConnectionManager connectionManager, NodeType nodeType, MasterSlaveServersConfig config) {
        this.client = client;
        this.config = config;
        this.connectionsHolder = new ConnectionsHolder<>(client, poolMaxSize,
                r -> reportFailure(r.connectAsync()),
                connectionManager.getServiceManager(), true);
        this.idleConnectionWatcher = connectionManager.getServiceManager().getConnectionWatcher();
        this.connectionManager = connectionManager;
        this.nodeType = nodeType;
        this.pubSubConnectionsHolder = new ConnectionsHolder<>(client, config.getSubscriptionConnectionPoolSize(),
                r -> reportFailure(r.connectPubSubAsync()),
                connectionManager.getServiceManager(), false);

        if (config.getSubscriptionConnectionPoolSize() > 0) {
            idleConnectionWatcher.add(this, config.getSubscriptionConnectionMinimumIdleSize(),
                                                config.getSubscriptionConnectionPoolSize(), pubSubConnectionsHolder);
        }
        idleConnectionWatcher.add(this, poolMinSize, poolMaxSize, connectionsHolder);

        this.trackedConnectionsHolder = new TrackedConnectionsHolder(connectionsHolder);
    }

    private <C extends RedisConnection> CompletionStage<C> reportFailure(CompletionStage<C> connectFuture) {
        if (nodeType == NodeType.SLAVE) {
            connectFuture.whenComplete((c, e) -> {
                if (e == null) {
                    return;
                }
                try {
                    client.getConfig().getFailedNodeDetector().onConnectFailed(e, client.getAddr());
                } catch (Exception ex) {
                    log.error("Unable to report connection failure of {}", client.getAddr(), ex);
                }
            });
        }
        return connectFuture;
    }

    public CompletableFuture<Void> initConnections(int minimumIdleSize) {
        return connectionsHolder.initConnections(minimumIdleSize);
    }

    public CompletableFuture<Void> initPubSubConnections(int minimumIdleSize) {
        return pubSubConnectionsHolder.initConnections(minimumIdleSize);
    }

    public boolean isInitialized() {
        return this.initialized;
    }

    public void setInitialized(boolean isInited) {
        this.initialized = isInited;
    }
    
    public NodeType getNodeType() {
        return nodeType;
    }

    public String getAvailabilityZone() {
        return availabilityZone;
    }

    public CompletableFuture<Void> getAvailabilityZoneRead() {
        return availabilityZoneRead;
    }

    public void discoverAvailabilityZone() {
        if (config.getClientAvailabilityZone() == null || config.isSlaveNotUsed()) {
            return;
        }

        CompletableFuture<Void> read = new CompletableFuture<>();
        availabilityZoneRead = read;
        readAvailabilityZone(read, 1);
    }

    private void readAvailabilityZone(CompletableFuture<Void> read, int attempt) {
        if (isAvailabilityZoneReadOver(read)) {
            read.complete(null);
            return;
        }

        connectionsHolder.acquireConnection(RedisCommands.INFO_SERVER_AVAILABILITY_ZONE)
                .whenComplete((connection, e) -> {
                    if (e != null) {
                        scheduleAvailabilityZoneRead(read, attempt, e);
                        return;
                    }

                    if (isAvailabilityZoneReadOver(read)) {
                        connectionsHolder.releaseConnection(this, connection);
                        read.complete(null);
                        return;
                    }

                    RFuture<String> infoFuture = connection.async(RedisCommands.INFO_SERVER_AVAILABILITY_ZONE);
                    infoFuture.whenComplete((zone, ex) -> {
                        connectionsHolder.releaseConnection(this, connection);

                        if (ex != null) {
                            String message = ex.getMessage();
                            if (ex instanceof RedisException && message != null
                                    && (message.startsWith("NOPERM") || message.startsWith("ERR unknown command"))) {
                                log.warn("Unable to read availability zone of {}. The node keeps the zone {}, and without "
                                                + "one the availability zone read modes use it only after nodes in the "
                                                + "client's zone; it isn't read again until the node is added or unfreezed. "
                                                + "The node answered: {}",
                                        client.getAddr(), getAvailabilityZone(), message);
                                read.complete(null);
                                return;
                            }
                            scheduleAvailabilityZoneRead(read, attempt, ex);
                            return;
                        }

                        if (availabilityZoneRead == read) {
                            availabilityZone = zone;
                            if (zone == null) {
                                log.warn("{} reports no availability zone (Valkey 8.0+ reports its availability-zone config), "
                                        + "so the availability zone read modes use it only after nodes in the client's zone", client.getAddr());
                            } else if (attempt > 1) {
                                log.info("{} reports availability zone {}, read on try {}", client.getAddr(), zone, attempt);
                            } else {
                                log.debug("{} reports availability zone {}", client.getAddr(), zone);
                            }
                        }
                        read.complete(null);
                    });
                });
    }

    private void scheduleAvailabilityZoneRead(CompletableFuture<Void> read, int attempt, Throwable cause) {
        if (isAvailabilityZoneReadOver(read)) {
            read.complete(null);
            return;
        }

        long interval = config.getFailedSlaveReconnectionInterval();
        if (attempt == 1) {
            log.warn("Unable to read availability zone of {}, keeping zone: {}, trying again every {} ms",
                    client.getAddr(), getAvailabilityZone(), interval, cause);
        } else {
            log.debug("Unable to read availability zone of {} on try {}", client.getAddr(), attempt, cause);
        }
        connectionManager.getServiceManager().newTimeout(t -> readAvailabilityZone(read, attempt + 1),
                interval, TimeUnit.MILLISECONDS);
    }

    private boolean isAvailabilityZoneReadOver(CompletableFuture<Void> read) {
        return availabilityZoneRead != read
                || isFreezed()
                || client.isShutdown()
                || connectionManager.getServiceManager().isShuttingDown();
    }

    public CompletableFuture<Void> shutdownAsync() {
        idleConnectionWatcher.remove(this);
        availabilityZoneRead.complete(null);
        return client.shutdownAsync().toCompletableFuture();
    }

    public RedisClient getClient() {
        return client;
    }

    public boolean isFreezed() {
        return freezeReason != null;
    }

    public void setFreezeReason(FreezeReason freezeReason) {
        this.freezeReason = freezeReason;
        if (freezeReason != null) {
            this.initialized = false;
        }
    }

    public FreezeReason getFreezeReason() {
        return freezeReason;
    }

    public WrappedLock getLock() {
        return lock;
    }

    public void reattachPubSub() {
        pubSubConnectionsHolder.getFreeConnectionsCounter().removeListeners();

        for (RedisPubSubConnection connection : pubSubConnectionsHolder.getAllConnections()) {
            connection.closeAsync();
            connectionManager.getSubscribeService().reattachPubSub(connection);
        }

        log.debug("{} PubSub connections to {} have been closed", pubSubConnectionsHolder.getAllConnections().size(), client.getAddr());

        pubSubConnectionsHolder.getFreeConnections().clear();
        pubSubConnectionsHolder.getAllConnections().clear();
    }

    public void nodeDown() {
        nodeDown(connectionsHolder);
        reattachPubSub();
    }

    /**
     * Closes the connections of a node that is being replaced without failing the commands sent to them.
     * Pub/sub subscriptions move to the new node at once. The other connections stay open for the grace
     * period, so a command that is waiting for its reply gets it, a blocking command included. When the grace
     * period ends, the node is taken down as a removed master is, which sends the blocking commands still
     * waiting to the new node, and the client shuts down.
     *
     * @param gracePeriod time in milliseconds the node keeps serving the connections
     * @return future completed when the client has been shut down
     */
    public CompletableFuture<Void> retireAsync(long gracePeriod) {
        reattachPubSub();

        CompletableFuture<Void> result = new CompletableFuture<>();
        connectionManager.getServiceManager().newTimeout(t -> {
            if (!connectionManager.getServiceManager().isShuttingDown()) {
                nodeDown();
            }
            shutdownAsync().whenComplete((r, e) -> result.complete(null));
        }, gracePeriod, TimeUnit.MILLISECONDS);
        return result;
    }

    protected final void nodeDown(ConnectionsHolder<RedisConnection> connectionsHolder) {
        connectionsHolder.getFreeConnectionsCounter().removeListeners();

        for (RedisConnection connection : connectionsHolder.getAllConnections()) {
            connection.closeAsync();
            reattachBlockingQueue(connection.getCurrentCommand());
        }

        log.debug("{} connections to {} have been closed", connectionsHolder.getAllConnections().size(), client.getAddr());

        connectionsHolder.getFreeConnections().clear();
        connectionsHolder.getAllConnections().clear();
    }

    void reattachBlockingQueue(CommandData<?, ?> commandData) {
        if (commandData == null
                || !commandData.isBlockingCommand()
                || commandData.getPromise().isDone()) {
            return;
        }

        String key = getKey(commandData);

        MasterSlaveEntry entry = connectionManager.getEntry(key);
        if (entry == null) {
            log.debug("Unable to get entry for {} during blocking command reattach {}", key, commandData);
            connectionManager.getServiceManager().newTimeout(timeout ->
                    reattachBlockingQueue(commandData), 1, TimeUnit.SECONDS);
            return;
        }

        CompletableFuture<RedisConnection> newConnectionFuture = entry.connectionWriteOp(commandData.getCommand());
        newConnectionFuture.whenComplete((newConnection, e) -> {
            if (e != null) {
                log.debug("Unable to acquire connection during blocking command reattach {}", commandData, e);
                connectionManager.getServiceManager().newTimeout(timeout ->
                        reattachBlockingQueue(commandData), 1, TimeUnit.SECONDS);
                return;
            }

            commandData.getPromise().whenComplete((r, ex) -> {
                entry.releaseWrite(newConnection);
            });

            ChannelFuture channelFuture = newConnection.send(commandData);
            channelFuture.addListener(future -> {
                if (!future.isSuccess()) {
                    log.debug("Unable to send a command during blocking command reattach {}", commandData, future.cause());
                    connectionManager.getServiceManager().newTimeout(timeout ->
                            reattachBlockingQueue(commandData), 1, TimeUnit.SECONDS);
                    return;
                }
                log.info("command '{}' has been resent to '{}'", commandData, newConnection.getRedisClient());
            });
        });
    }

    private String getKey(CommandData<?, ?> commandData) {
        String key = null;
        for (int i = 0; i < commandData.getParams().length; i++) {
            Object param = commandData.getParams()[i];
            if ("STREAMS".equals(param)) {
                Object k = commandData.getParams()[i+1];
                if (k instanceof byte[]) {
                    key = new String((byte[]) k, StandardCharsets.UTF_8);
                } else {
                    key = (String) k;
                }
                break;
            }
        }
        if (key == null) {
            int index = 0;
            String name = commandData.getCommand().getName();
            if (RedisCommands.BLMPOP.getName().equals(name)
                    || RedisCommands.BZMPOP.getName().equals(name)) {
                index = 2;
            }
            Object k = commandData.getParams()[index];
            if (k instanceof byte[]) {
                key = new String((byte[]) k, StandardCharsets.UTF_8);
            } else {
                key = (String) k;
            }
        }
        return key;
    }

    public ConnectionsHolder<RedisConnection> getConnectionsHolder() {
        return connectionsHolder;
    }

    public TrackedConnectionsHolder getTrackedConnectionsHolder() {
        return trackedConnectionsHolder;
    }

    public ConnectionsHolder<RedisPubSubConnection> getPubSubConnectionsHolder() {
        return pubSubConnectionsHolder;
    }

    public void addHandler(RedisConnection connection, ConnectionsHolder<?> handler) {
        connection2holder.put(connection, handler);
    }

    public <T extends RedisConnection> void returnConnection(T connection) {
        ConnectionsHolder<T> handler;
        if (connection.getUsage() > 1) {
            handler = (ConnectionsHolder<T>) connection2holder.get(connection);
        } else {
            handler = (ConnectionsHolder<T>) connection2holder.remove(connection);
        }
        if (handler != null) {
            handler.releaseConnection(this, connection);
        }
    }

    @Override
    public String toString() {
        return "ClientConnectionsEntry{" +
                "connectionsHolder=" + connectionsHolder +
                ", pubSubConnectionsHolder=" + pubSubConnectionsHolder +
                ", freezeReason=" + freezeReason +
                ", client=" + client +
                ", nodeType=" + nodeType +
                ", availabilityZone=" + availabilityZone +
                ", initialized=" + initialized +
                '}';
    }
}
