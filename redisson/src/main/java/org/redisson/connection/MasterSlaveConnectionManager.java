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

import io.netty.buffer.ByteBuf;
import org.redisson.config.DefaultNameMapper;
import org.redisson.api.NodeType;
import org.redisson.client.*;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.cluster.ClusterSlotRange;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.*;
import org.redisson.liveobject.core.RedissonObjectBuilder;
import org.redisson.misc.RedisURI;
import org.redisson.pubsub.PublishSubscribeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class MasterSlaveConnectionManager implements ConnectionManager {

    public static final int MAX_SLOT = 16384;

    private static final FailedNodeDetector DEFAULT_FAILED_NODE_DETECTOR = new FailedConnectionDetector();

    protected final ClusterSlotRange singleSlotRange = new ClusterSlotRange(0, MAX_SLOT-1);

    private final Logger log = LoggerFactory.getLogger(getClass());

    protected DNSMonitor dnsMonitor;

    protected MasterSlaveServersConfig config;

    private MasterSlaveEntry masterSlaveEntry;

    protected final PublishSubscribeService subscribeService;

    protected final ServiceManager serviceManager;

    private final Map<RedisURI, RedisConnection> nodeConnections = new ConcurrentHashMap<>();

    protected final AtomicReference<CompletableFuture<Void>> lazyConnectLatch = new AtomicReference<>();

    // Owns lazyConnectLatch: a synchronous entry teardown during doConnect re-enters lazyConnect on
    // this same thread, which must not join() the latch it holds.
    private volatile Thread connectingThread;

    private boolean lastAttempt;

    protected final AtomicInteger rrCounter = new AtomicInteger(0);

    protected StorageMemoryUsageMonitor storageMemoryUsageMonitor;

    MasterSlaveConnectionManager(BaseMasterSlaveServersConfig<?> cfg, Config configCopy) {
        if (cfg instanceof MasterSlaveServersConfig) {
            this.config = (MasterSlaveServersConfig) cfg;
            ReadMode readMode = this.config.getReadMode();
            if (this.config.getSlaveAddresses().isEmpty()
                    && (readMode == ReadMode.SLAVE || readMode == ReadMode.MASTER_SLAVE
                        || (readMode != null && readMode.isAvailabilityZoneAware()))) {
                throw new IllegalArgumentException("Slaves aren't defined. readMode can't be " + readMode);
            }
        } else {
            this.config = create(cfg);
        }

        String clientAvailabilityZone = this.config.getClientAvailabilityZone();
        if (clientAvailabilityZone != null && clientAvailabilityZone.trim().isEmpty()) {
            throw new IllegalArgumentException("clientAvailabilityZone can't be blank");
        }

        if (configCopy.getMaintenanceNotifications() == MaintenanceNotificationsMode.ON
                && configCopy.getProtocol() != Protocol.RESP3) {
            throw new IllegalArgumentException("maintenanceNotifications ON requires RESP3 protocol");
        }

        serviceManager = new ServiceManager(this.config, configCopy);
        serviceManager.checkClientAvailabilityZone(this.config, this.config.getReadMode());
        subscribeService = new PublishSubscribeService(this);
    }

    @Override
    public ServiceManager getServiceManager() {
        return serviceManager;
    }

    protected void closeNodeConnections() {
        nodeConnections.values().stream()
                .map(c -> c.getRedisClient().shutdownAsync())
                .forEach(f -> f.toCompletableFuture().join());
    }

    protected CompletableFuture<Void> closeNodeConnectionsAsync() {
        List<CompletableFuture<Void>> futures = nodeConnections.values().stream()
                .map(c -> c.getRedisClient().shutdownAsync().toCompletableFuture())
                .collect(Collectors.toList());
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    protected void closeNodeConnection(RedisConnection conn) {
        if (nodeConnections.values().removeAll(Arrays.asList(conn))) {
            conn.closeAsync();
        }
    }

    protected final void disconnectNode(RedisURI addr) {
        RedisConnection conn = nodeConnections.remove(addr);
        if (conn != null) {
            nodeConnections.values().removeAll(Arrays.asList(conn));
            conn.closeAsync();
        }
    }

    protected final CompletionStage<RedisConnection> connectToNode(BaseConfig<?> cfg, RedisURI addr, String sslHostname) {
        return connectToNode(NodeType.MASTER, cfg, addr, sslHostname);
    }

    protected final CompletionStage<RedisConnection> connectToNode(NodeType type, BaseConfig<?> cfg, RedisURI addr, String sslHostname) {
        RedisConnection conn = nodeConnections.get(addr);
        if (conn != null) {
            if (!conn.isActive()) {
                closeNodeConnection(conn);
            } else {
                return CompletableFuture.completedFuture(conn);
            }
        }

        RedisClient client = createClient(type, addr, cfg.getConnectTimeout(), cfg.getTimeout(), sslHostname);
        CompletionStage<RedisConnection> future = client.connectAsync();
        return future.thenCompose(connection -> {
            if (connection.isActive()) {
                if (!addr.isIP()) {
                    RedisURI address = new RedisURI(addr.getScheme()
                                 + "://" + connection.getRedisClient().getAddr().getAddress().getHostAddress()
                                 + ":" + connection.getRedisClient().getAddr().getPort());
                    nodeConnections.put(address, connection);
                }
                nodeConnections.put(addr, connection);
                return CompletableFuture.completedFuture(connection);
            } else {
                connection.closeAsync();
                CompletableFuture<RedisConnection> f = new CompletableFuture<>();
                f.completeExceptionally(new RedisException("Connection to " + connection.getRedisClient().getAddr() + " is not active!"));
                return f;
            }
        });
    }

    @Override
    public Collection<MasterSlaveEntry> getEntrySet() {
        lazyConnect();

        if (masterSlaveEntry != null) {
            return Collections.singletonList(masterSlaveEntry);
        }
        return Collections.emptyList();
    }

    /**
     * Selects the next master entry using round-robin strategy.
     * In single-server mode returns the single master; in cluster mode
     * distributes across all cluster masters.
     */
    public MasterSlaveEntry getNextEntry() {
        lazyConnect();

        if (masterSlaveEntry != null) {
            return masterSlaveEntry;
        }

        Collection<MasterSlaveEntry> entries = getEntrySet();
        if (entries.isEmpty()) {
            return null;
        }

        List<MasterSlaveEntry> list = new ArrayList<>(entries);
        int index = Math.floorMod(rrCounter.getAndIncrement(), list.size());
        return list.get(index);
    }

    protected final void lazyConnect() {
        if (isInitialized()) {
            return;
        }

        // Re-entry by the connecting thread itself: return rather than join() the latch it holds,
        // which would self-deadlock.
        if (Thread.currentThread() == connectingThread) {
            return;
        }

        CompletableFuture<Void> newFuture = new CompletableFuture<>();
        if (!lazyConnectLatch.compareAndSet(null, newFuture)) {
            CompletableFuture<Void> currentFuture = lazyConnectLatch.get();
            if (currentFuture.isCompletedExceptionally()) {
                if (!lazyConnectLatch.compareAndSet(currentFuture, newFuture)) {
                    lazyConnectLatch.get().join();
                    return;
                }
            } else {
                lazyConnectLatch.get().join();
                return;
            }
        }

        // This thread now owns the latch; mark it so a synchronous re-entry into lazyConnect
        // returns instead of join()ing the latch only it can complete.
        connectingThread = Thread.currentThread();
        try {
            connect();
            newFuture.complete(null);
        } catch (Exception e) {
            newFuture.completeExceptionally(e);
            throw e;
        } finally {
            connectingThread = null;
        }
    }

    @Override
    public final void connect() {
        int attempt = config.getRetryAttempts() + 1;
        for (int i = 0; i < attempt; i++) {
            try {
                if (i == attempt - 1) {
                    lastAttempt = true;
                }
                doConnect(u -> null);

                detectCluster();

                startDStorageMemoryUsageMonitoring();
                return;
            } catch (IllegalArgumentException e) {
                shutdown();
                throw e;
            } catch (Exception e) {
                if (i == attempt - 1) {
                    lastAttempt = false;
                    throw e;
                }
                Throwable cause = e.getCause();
                if (cause instanceof InterruptedException) {
                    throw e;
                }
                try {
                    Duration timeout = config.getRetryDelay().calcDelay(attempt);
                    Thread.sleep(timeout.toMillis());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RedisConnectionException(ex);
                }
            }
        }
    }

    private void startDStorageMemoryUsageMonitoring() {
        if (serviceManager.getCfg().getStorageStatisticsInterval() > 0L) {
            storageMemoryUsageMonitor = new StorageMemoryUsageMonitor(this, serviceManager.getCfg().getStorageStatisticsInterval());
            storageMemoryUsageMonitor.start();
        }
    }

    private void detectCluster() {
        if (masterSlaveEntry == null) {
            return;
        }

        CompletableFuture<RedisConnection> c = masterSlaveEntry.connectionReadOp(RedisCommands.EVAL_VOID, false);
        RedisConnection cc = c.join();
        try {
            String script = "redis.call('get', KEYS[1]) " +
                            "redis.call('get', KEYS[2])";

            cc.sync(RedisCommands.EVAL_VOID, script, 2, "test1", "test2");
        } catch (Exception e) {
            if (e.getMessage().startsWith("CROSSSLOT")) {
                log.info("Cluster setup detected");
                serviceManager.setClusterDetected(true);
            }
        } finally {
            masterSlaveEntry.releaseRead(cc);
        }
    }

    protected void doConnect(Function<RedisURI, String> hostnameMapper) {
        try {
            if (config.isSlaveNotUsed()) {
                masterSlaveEntry = new SingleEntry(this, config);
            } else {
                masterSlaveEntry = new MasterSlaveEntry(this, config);
            }

            RedisURI uri = new RedisURI(config.getMasterAddress());
            String hostname = hostnameMapper.apply(uri);
            CompletableFuture<RedisClient> masterFuture = masterSlaveEntry.setupMasterEntry(uri, hostname);
            try {
                // bound the wait even when minimumIdleSize == 0; an unbounded join() never completes the lazyConnect latch if master entry setup stalls, parking all callers
                masterFuture.get((long) config.getConnectTimeout() * Math.max(1, config.getMasterConnectionMinimumIdleSize()), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RedisConnectionException(e);
            } catch (ExecutionException | TimeoutException e) {
                throw new RedisConnectionException(e);
            }

            if (!config.isSlaveNotUsed()) {
                CompletableFuture<Void> fs = masterSlaveEntry.initSlaveBalancer(hostnameMapper);
                try {
                    // bound the wait even when minimumIdleSize == 0; an unbounded join() never completes the lazyConnect latch if the slave balancer stalls, parking all callers
                    fs.get((long) config.getConnectTimeout() * Math.max(1, config.getSlaveConnectionMinimumIdleSize()), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RedisConnectionException(e);
                } catch (ExecutionException | TimeoutException e) {
                    throw new RedisConnectionException(e);
                }
            }

            startDNSMonitoring(masterFuture.getNow(null));
        } catch (Exception e) {
            internalShutdown();
            if (e instanceof CompletionException) {
                if (e.getCause() instanceof RuntimeException) {
                    throw (RuntimeException) e.getCause();
                }
                throw new RedisConnectionException(e.getCause());
            }
            throw e;
        }
    }

    protected void startDNSMonitoring(RedisClient masterHost) {
        if (masterHost.getConfig().getAddress().isIP()) {
            return;
        }

        if (config.getDnsMonitoringInterval() != -1) {
            Set<RedisClient> slaveAddresses = masterSlaveEntry.getAllEntries().stream().filter(e -> e.getNodeType().equals(NodeType.SLAVE)).map(ClientConnectionsEntry::getClient).collect(Collectors.toSet());
            dnsMonitor = new DNSMonitor(this, masterHost,
                    slaveAddresses, config.getDnsMonitoringInterval(), config.getDnsMonitoringTimes());
            dnsMonitor.start();
        }
    }

    protected MasterSlaveServersConfig create(BaseMasterSlaveServersConfig<?> cfg) {
        MasterSlaveServersConfig c = new MasterSlaveServersConfig();
        
        if (cfg.getUsername() != null) {
            c.setUsername(cfg.getUsername());
        }
        if (cfg.getPassword() != null) {
            c.setPassword(cfg.getPassword());
        }
        if (!(cfg.getNameMapper() instanceof DefaultNameMapper)) {
            c.setNameMapper(cfg.getNameMapper());
        }
        if (!(cfg.getCommandMapper() instanceof DefaultCommandMapper)) {
            c.setCommandMapper(cfg.getCommandMapper());
        }
        if (!(cfg.getCredentialsResolver() instanceof DefaultCredentialsResolver)) {
            c.setCredentialsResolver(cfg.getCredentialsResolver());
        }
        
        if (cfg.getSslVerificationMode() != SslVerificationMode.STRICT) {
            c.setSslVerificationMode(cfg.getSslVerificationMode());
        }
        if (cfg.getSslKeystoreType() != null) {
            c.setSslKeystoreType(cfg.getSslKeystoreType());
        }
        if (cfg.getSslProvider() != SslProvider.JDK) {
            c.setSslProvider(cfg.getSslProvider());
        }
        if (cfg.getSslTruststore() != null) {
            c.setSslTruststore(cfg.getSslTruststore());
        }
        if (cfg.getSslTruststorePassword() != null) {
            c.setSslTruststorePassword(cfg.getSslTruststorePassword());
        }
        if (cfg.getSslKeystore() != null) {
            c.setSslKeystore(cfg.getSslKeystore());
        }
        if (cfg.getSslKeystorePassword() != null) {
            c.setSslKeystorePassword(cfg.getSslKeystorePassword());
        }
        if (cfg.getSslProtocols() != null) {
            c.setSslProtocols(cfg.getSslProtocols());
        }
        if (cfg.getSslCiphers() != null) {
            c.setSslCiphers(cfg.getSslCiphers());
        }
        if (cfg.getSslKeyManagerFactory() != null) {
            c.setSslKeyManagerFactory(cfg.getSslKeyManagerFactory());
        }
        if (cfg.getSslTrustManagerFactory() != null) {
            c.setSslTrustManagerFactory(cfg.getSslTrustManagerFactory());
        }
        
        if (cfg.isKeepAlive()) {
            c.setKeepAlive(cfg.isKeepAlive());
        }
        if (cfg.getTcpKeepAliveCount() != 0) {
            c.setTcpKeepAliveCount(cfg.getTcpKeepAliveCount());
        }
        if (cfg.getTcpKeepAliveIdle() != 0) {
            c.setTcpKeepAliveIdle(cfg.getTcpKeepAliveIdle());
        }
        if (cfg.getTcpKeepAliveInterval() != 0) {
            c.setTcpKeepAliveInterval(cfg.getTcpKeepAliveInterval());
        }
        if (cfg.getTcpUserTimeout() != 0) {
            c.setTcpUserTimeout(cfg.getTcpUserTimeout());
        }
        if (!cfg.isTcpNoDelay()) {
            c.setTcpNoDelay(cfg.isTcpNoDelay());
        }
        
        c.setPingConnectionInterval(cfg.getPingConnectionInterval());
        c.setRetryDelay(cfg.getRetryDelay());
        c.setReconnectionDelay(cfg.getReconnectionDelay());
        c.setRetryAttempts(cfg.getRetryAttempts());
        c.setTimeout(cfg.getTimeout());
        c.setLoadBalancer(cfg.getLoadBalancer());
        c.setClientName(cfg.getClientName());
        c.setMasterConnectionPoolSize(cfg.getMasterConnectionPoolSize());
        c.setSlaveConnectionPoolSize(cfg.getSlaveConnectionPoolSize());
        c.setSubscriptionConnectionPoolSize(cfg.getSubscriptionConnectionPoolSize());
        c.setSubscriptionsPerConnection(cfg.getSubscriptionsPerConnection());
        c.setConnectTimeout(cfg.getConnectTimeout());
        c.setIdleConnectionTimeout(cfg.getIdleConnectionTimeout());
        
        c.setFailedSlaveReconnectionInterval(cfg.getFailedSlaveReconnectionInterval());
        c.setFailedSlaveNodeDetector(cfg.getFailedSlaveNodeDetector());
        c.setMasterConnectionMinimumIdleSize(cfg.getMasterConnectionMinimumIdleSize());
        c.setSlaveConnectionMinimumIdleSize(cfg.getSlaveConnectionMinimumIdleSize());
        c.setSubscriptionConnectionMinimumIdleSize(cfg.getSubscriptionConnectionMinimumIdleSize());
        c.setReadMode(cfg.getReadMode());
        c.setClientAvailabilityZone(cfg.getClientAvailabilityZone());
        c.setSubscriptionMode(cfg.getSubscriptionMode());
        c.setDnsMonitoringInterval(cfg.getDnsMonitoringInterval());
        c.setDnsMonitoringTimes(cfg.getDnsMonitoringTimes());
        c.setSubscriptionTimeout(cfg.getSubscriptionTimeout());
        
        return c;
    }

    @Override
    public RedisClient createClient(NodeType type, RedisURI address, String sslHostname) {
        RedisClient client = createClient(type, address, config.getConnectTimeout(), config.getTimeout(), sslHostname);
        return client;
    }

    @Override
    public RedisClient createClient(NodeType type, InetSocketAddress address, RedisURI uri, String sslHostname) {
        RedisClient client = createClient(type, address, uri, config.getConnectTimeout(), config.getTimeout(), sslHostname);
        return client;
    }

    protected RedisClient createClient(NodeType type, RedisURI address, int timeout, int commandTimeout, String sslHostname) {
        RedisClientConfig redisConfig = createRedisConfig(type, address, timeout, commandTimeout, sslHostname);
        return RedisClient.create(redisConfig);
    }

    private RedisClient createClient(NodeType type, InetSocketAddress address, RedisURI uri, int timeout, int commandTimeout, String sslHostname) {
        RedisClientConfig redisConfig = createRedisConfig(type, null, timeout, commandTimeout, sslHostname);
        redisConfig.setAddress(address, uri);
        return RedisClient.create(redisConfig);
    }

    protected RedisClientConfig createRedisConfig(NodeType type, RedisURI address, int timeout, int commandTimeout, String sslHostname) {
        Config serviceCfg = serviceManager.getCfg();
        RedisClientConfig redisConfig = new RedisClientConfig();
        FailedNodeDetector failedNodeDetector = DEFAULT_FAILED_NODE_DETECTOR;
        if (type == NodeType.SLAVE) {
            failedNodeDetector = config.getFailedSlaveNodeDetector();
        }
        redisConfig.setAddress(address)
                .setTimer(serviceManager.getTimer())
                .setExecutor(serviceManager.getExecutor())
                .setResolverGroup(serviceManager.getResolverGroup())
                .setGroup(serviceManager.getGroup())
                .setSocketChannelClass(serviceManager.getSocketChannelClass())
                .setConnectTimeout(timeout)
                .setCommandTimeout(commandTimeout)
                .setSslHostname(sslHostname)
                .setSslVerificationMode(serviceCfg.getSslVerificationMode())
                .setSslProvider(serviceCfg.getSslProvider())
                .setSslKeystoreType(Objects.toString(serviceCfg.getSslKeystoreType(), config.getSslKeystoreType()))
                .setSslTruststore(Optional.ofNullable(serviceCfg.getSslTruststore()).orElse(config.getSslTruststore()))
                .setSslTruststorePassword(Objects.toString(serviceCfg.getSslTruststorePassword(), config.getSslTruststorePassword()))
                .setSslKeystore(Optional.ofNullable(serviceCfg.getSslKeystore()).orElse(config.getSslKeystore()))
                .setSslKeystorePassword(Objects.toString(serviceCfg.getSslKeystorePassword(), config.getSslKeystorePassword()))
                .setSslProtocols(Optional.ofNullable(serviceCfg.getSslProtocols()).orElse(config.getSslProtocols()))
                .setSslCiphers(Optional.ofNullable(serviceCfg.getSslCiphers()).orElse(config.getSslCiphers()))
                .setSslKeyManagerFactory(Optional.ofNullable(serviceCfg.getSslKeyManagerFactory()).orElse(config.getSslKeyManagerFactory()))
                .setSslTrustManagerFactory(Optional.ofNullable(serviceCfg.getSslTrustManagerFactory()).orElse(config.getSslTrustManagerFactory()))
                .setClientName(config.getClientName())
                .setKeepPubSubOrder(serviceCfg.isKeepPubSubOrder())
                .setPingConnectionInterval(config.getPingConnectionInterval())
                .setUsername(Objects.toString(serviceCfg.getUsername(), config.getUsername()))
                .setPassword(Objects.toString(serviceCfg.getPassword(), config.getPassword()))
                .setNettyHook(serviceManager.getNettyHook())
                .setFailedNodeDetector(failedNodeDetector)
                .setProtocol(serviceCfg.getProtocol())
                .setCapabilities(serviceCfg.getValkeyCapabilities())
                .setReconnectionDelay(config.getReconnectionDelay())
                .setCommandMapper(serviceManager.getCommandMapper())
                .setCredentialsResolver(serviceCfg.getCredentialsResolver())
                .setMaintenanceEndpointType(serviceCfg.getMaintenanceEndpointType())
                .setMaintenanceRelaxedTimeout(serviceCfg.getMaintenanceRelaxedTimeout())
                .setMaintenanceListener((client, event) -> {
                    // during a lazy connect getEntry() would park the executor thread on the connect latch
                    if (isInitialized()) {
                        onMaintenanceEvent(client, event);
                    }
                })
                .setConnectedListener(addr -> {
                    if (!serviceManager.isShuttingDown()) {
                        NodeType nt = getNodeType(type, addr);
                        serviceManager.getConnectionEventsHub().fireConnect(addr, nt);
                    }
                })
                .setDisconnectedListener(addr -> {
                    if (!serviceManager.isShuttingDown()) {
                        NodeType nt = getNodeType(type, addr);
                        serviceManager.getConnectionEventsHub().fireDisconnect(addr, nt);
                    }
                });
        
        if (redisConfig.getCredentialsResolver() instanceof DefaultCredentialsResolver) {
            redisConfig.setCredentialsResolver(config.getCredentialsResolver());
        }
        if (redisConfig.getSslVerificationMode() == SslVerificationMode.STRICT && config.getSslVerificationMode() != SslVerificationMode.STRICT) {
            redisConfig.setSslVerificationMode(config.getSslVerificationMode());
        }
        if (redisConfig.getSslProvider() == SslProvider.JDK && config.getSslProvider() != SslProvider.JDK) {
            redisConfig.setSslProvider(config.getSslProvider());
        }
        
        if (config.isKeepAlive()) {
            redisConfig.setKeepAlive(config.isKeepAlive());
        } else {
            redisConfig.setKeepAlive(serviceCfg.isTcpKeepAlive());
        }
        if (config.getTcpKeepAliveCount() != 0) {
            redisConfig.setTcpKeepAliveCount(config.getTcpKeepAliveCount());
        } else {
            redisConfig.setTcpKeepAliveCount(serviceCfg.getTcpKeepAliveCount());
        }
        if (config.getTcpKeepAliveIdle() != 0) {
            redisConfig.setTcpKeepAliveIdle(config.getTcpKeepAliveIdle());
        } else {
            redisConfig.setTcpKeepAliveIdle(serviceCfg.getTcpKeepAliveIdle());
        }
        if (config.getTcpKeepAliveInterval() != 0) {
            redisConfig.setTcpKeepAliveInterval(config.getTcpKeepAliveInterval());
        } else {
            redisConfig.setTcpKeepAliveInterval(serviceCfg.getTcpKeepAliveInterval());
        }
        if (config.getTcpUserTimeout() != 0) {
            redisConfig.setTcpUserTimeout(config.getTcpUserTimeout());
        } else {
            redisConfig.setTcpUserTimeout(serviceCfg.getTcpUserTimeout());
        }
        if (!config.isTcpNoDelay()) {
            redisConfig.setTcpNoDelay(config.isTcpNoDelay());
        } else {
            redisConfig.setTcpNoDelay(serviceCfg.isTcpNoDelay());
        }
        
        if (type != NodeType.SENTINEL) {
            redisConfig.setDatabase(config.getDatabase());
            // a sentinel has no maintenance notifications, with ON it would refuse every connection
            redisConfig.setMaintenanceNotifications(serviceCfg.getMaintenanceNotifications());
        }
        
        return redisConfig;
    }

    protected void onMaintenanceEvent(RedisClient client, MaintenanceEvent event) {
    }

    private NodeType getNodeType(NodeType type, InetSocketAddress address) {
        if (!isInitialized()) {
            // pre-init getEntry() can trigger lazyConnect and park the caller on the latch held by the connecting thread.
            return type;
        }
        if (getServiceManager().getCfg().isSingleConfig()) {
            return NodeType.MASTER;
        }

        if (type != NodeType.SENTINEL) {
            MasterSlaveEntry entry = getEntry(address);
            if (entry != null) {
                if (!entry.isInit()) {
                    return type;
                }
                InetSocketAddress addr = entry.getClient().getAddr();
                if (addr.getAddress().equals(address.getAddress())
                        && addr.getPort() == address.getPort()) {
                    return NodeType.MASTER;
                }
            }
            return NodeType.SLAVE;
        }
        return type;
    }

    @Override
    public int calcSlot(String key) {
        return serviceManager.calcSlot(key);
    }

    @Override
    public int calcSlot(byte[] key) {
        return serviceManager.calcSlot(key);
    }

    @Override
    public int calcSlot(ByteBuf key) {
        return serviceManager.calcSlot(key);
    }

    @Override
    public MasterSlaveEntry getEntry(InetSocketAddress address) {
        lazyConnect();

        return masterSlaveEntry;
    }

    @Override
    public MasterSlaveEntry getEntry(RedisURI addr) {
        lazyConnect();

        return masterSlaveEntry;
    }

    @Override
    public MasterSlaveEntry getEntry(RedisClient redisClient) {
        lazyConnect();

        return masterSlaveEntry;
    }

    @Override
    public MasterSlaveEntry getEntry(String name) {
        int slot = calcSlot(name);
        return getEntry(slot);
    }

    public MasterSlaveEntry getEntry(int slot) {
        lazyConnect();

        return masterSlaveEntry;
    }

    @Override
    public MasterSlaveEntry getWriteEntry(int slot) {
        return getEntry(slot);
    }

    @Override
    public MasterSlaveEntry getReadEntry(int slot) {
        return getEntry(slot);
    }

    protected CompletableFuture<RedisClient> changeMaster(int slot, RedisURI address) {
        MasterSlaveEntry entry = getEntry(slot);
        return entry.changeMaster(address);
    }

    protected void internalShutdown() {
        if (lazyConnectLatch.get() == null && lastAttempt) {
            shutdown();
        }
    }

    @Override
    public void shutdown() {
        shutdown(0, 10, TimeUnit.SECONDS); //default netty value
    }

    @Override
    public CompletionStage<Void> shutdownAsync(long quietPeriod, long timeout, TimeUnit unit) {
        if (dnsMonitor != null) {
            dnsMonitor.stop();
        }

        if (storageMemoryUsageMonitor != null) {
            storageMemoryUsageMonitor.stop();
        }

        long timeoutInNanos = unit.toNanos(timeout);

        serviceManager.close();
        serviceManager.getConnectionWatcher().stop();
        serviceManager.getResolverGroup().close();

        return serviceManager.shutdownFuturesAsync(timeout, unit)
                .thenCompose(v -> {
                    if (!isInitialized()) {
                        return CompletableFuture.completedFuture(null);
                    }
                    List<CompletableFuture<Void>> futures = new ArrayList<>();
                    for (MasterSlaveEntry entry : getEntrySet()) {
                        futures.add(entry.shutdownAsync());
                    }
                    CompletableFuture<Void> allEntries = CompletableFuture.allOf(
                            futures.toArray(new CompletableFuture[0]));
                    serviceManager.newTimeout(t -> allEntries.completeExceptionally(new TimeoutException()),
                            timeoutInNanos, TimeUnit.NANOSECONDS);
                    return allEntries.exceptionally(e -> null);
                })
                .thenCompose(v -> {
                    if (serviceManager.getCfg().getExecutor() == null) {
                        serviceManager.getExecutor().shutdown();
                        return CompletableFuture.runAsync(() -> {
                            try {
                                serviceManager.getExecutor().awaitTermination(timeoutInNanos, TimeUnit.NANOSECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        });
                    }
                    return CompletableFuture.completedFuture(null);
                })
                .thenCompose(v -> {
                    serviceManager.getTimer().stop();
                    if (serviceManager.getCfg().getEventLoopGroup() == null) {
                        long quietPeriodNanos = unit.toNanos(quietPeriod);
                        if (timeoutInNanos < quietPeriodNanos) {
                            quietPeriodNanos = 0;
                        }
                        io.netty.util.concurrent.Future<?> nettyFuture = serviceManager.getGroup()
                                .shutdownGracefully(quietPeriodNanos, timeoutInNanos, TimeUnit.NANOSECONDS);
                        CompletableFuture<Void> cf = new CompletableFuture<>();
                        nettyFuture.addListener(f -> {
                            if (f.isSuccess()) {
                                cf.complete(null);
                            } else {
                                cf.completeExceptionally(f.cause());
                            }
                        });
                        return cf;
                    }
                    return CompletableFuture.completedFuture(null);
                });
    }

    @Override
    public void shutdown(long quietPeriod, long timeout, TimeUnit unit) {
        if (dnsMonitor != null) {
            dnsMonitor.stop();
        }

        if (storageMemoryUsageMonitor != null) {
            storageMemoryUsageMonitor.stop();
        }

        long timeoutInNanos = unit.toNanos(timeout);

        serviceManager.close();
        serviceManager.getConnectionWatcher().stop();
        serviceManager.getResolverGroup().close();

        long startTime = System.nanoTime();
        serviceManager.shutdownFutures(timeout, unit);
        timeoutInNanos = Math.max(0, timeoutInNanos - (System.nanoTime() - startTime));

        if (isInitialized()) {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (MasterSlaveEntry entry : getEntrySet()) {
                futures.add(entry.shutdownAsync());
            }
            CompletableFuture<Void> future = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));

            try {
                startTime = System.nanoTime();
                future.get(timeoutInNanos, TimeUnit.NANOSECONDS);
                timeoutInNanos = Math.max(0, timeoutInNanos - (System.nanoTime() - startTime));
            } catch (Exception e) {
                // skip
            }
        }

        if (serviceManager.getCfg().getExecutor() == null) {
            serviceManager.getExecutor().shutdown();
            try {
                startTime = System.nanoTime();
                serviceManager.getExecutor().awaitTermination(timeoutInNanos, TimeUnit.NANOSECONDS);
                timeoutInNanos = Math.max(0, timeoutInNanos - (System.nanoTime() - startTime));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        serviceManager.getTimer().stop();

        if (serviceManager.getCfg().getEventLoopGroup() == null) {
            if (timeoutInNanos < quietPeriod) {
                quietPeriod = 0;
            }
            serviceManager.getGroup()
                    .shutdownGracefully(unit.toNanos(quietPeriod), timeoutInNanos, TimeUnit.NANOSECONDS)
                    .syncUninterruptibly();
        }
    }

    private boolean isInitialized() {
        return !serviceManager.getCfg().isLazyInitialization()
                    || (lazyConnectLatch.get() != null
                            && lazyConnectLatch.get().isDone()
                                && !lazyConnectLatch.get().isCompletedExceptionally());
    }

    @Override
    public PublishSubscribeService getSubscribeService() {
        return subscribeService;
    }

    @Override
    public RedisURI getLastClusterNode() {
        return null;
    }

    @Override
    public CommandAsyncExecutor createCommandExecutor(RedissonObjectBuilder objectBuilder, RedissonObjectBuilder.ReferenceType referenceType) {
        return CommandAsyncExecutor.create(this, objectBuilder, referenceType);
    }
}
