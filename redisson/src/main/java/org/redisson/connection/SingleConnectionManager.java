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

import org.redisson.client.MaintenanceEvent;
import org.redisson.client.RedisClient;
import org.redisson.config.DefaultNameMapper;
import org.redisson.client.DefaultCredentialsResolver;
import org.redisson.config.*;
import org.redisson.misc.RedisURI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public class SingleConnectionManager extends MasterSlaveConnectionManager {

    /**
     * A MOVING notification that is followed. Known by its sequence number and endpoint, which all its copies
     * share; the time differs in a copy sent later. Two moves are told apart by identity.
     */
    private static final class Move {

        private final long sequence;
        // null with the none endpoint type
        private final String endpoint;
        // System.nanoTime() value at which the grace period ends
        private final long deadline;

        Move(long sequence, String endpoint, long deadline) {
            this.sequence = sequence;
            this.endpoint = endpoint;
            this.deadline = deadline;
        }

        long getSequence() {
            return sequence;
        }

        String getEndpoint() {
            return endpoint;
        }

        long getDeadline() {
            return deadline;
        }

    }

    // time in milliseconds between two attempts to hand the master over
    private static final long HANDOFF_RETRY_INTERVAL = 1000;

    private final Logger log = LoggerFactory.getLogger(getClass());

    // The move followed last. Every connection to the master receives a copy of the notification, and
    // a connection opened during the move may receive one too, with the time that is left: without this
    // a move to the address in use would start again with each connection it opens.
    private final AtomicReference<Move> lastMove = new AtomicReference<>();

    SingleConnectionManager(SingleServerConfig cfg, Config configCopy) {
        super(create(cfg), configCopy);
    }

    @Override
    protected void onMaintenanceEvent(RedisClient client, MaintenanceEvent event) {
        if (event.getType() != MaintenanceEvent.Type.MOVING) {
            return;
        }

        MasterSlaveEntry entry = getEntry(client);
        if (entry == null || !entry.isInit() || entry.getClient() != client) {
            return;
        }
        Move last = lastMove.get();
        if (last != null
                && last.getSequence() == event.getSequence()
                    && Objects.equals(last.getEndpoint(), event.getEndpoint())) {
            return;
        }
        long gracePeriod = TimeUnit.SECONDS.toMillis(event.getTime());
        Move move = new Move(event.getSequence(), event.getEndpoint(),
                                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(gracePeriod));
        if (!lastMove.compareAndSet(last, move)) {
            return;
        }

        RedisURI configured = new RedisURI(config.getMasterAddress());
        if (event.getEndpoint() == null) {
            // None endpoint type: the connections are made again to the configured address after half of the grace
            // period. By then it leads to the new node, through its DNS record or the load balancer behind it,
            // so the address may well be the one in use.
            serviceManager.newTimeout(t -> handoff(entry, client, move, configured),
                                        gracePeriod / 2, TimeUnit.MILLISECONDS);
            return;
        }

        RedisURI target;
        try {
            target = new RedisURI(configured.getScheme() + "://" + event.getEndpoint());
        } catch (IllegalArgumentException e) {
            log.error("Unable to parse the endpoint of maintenance notification {} received from {}", event, client, e);
            return;
        }
        handoff(entry, client, move, target);
    }

    private void handoff(MasterSlaveEntry entry, RedisClient client, Move move, RedisURI target) {
        // The master may have changed, or a later notification may have been followed, during the delay
        // of the none endpoint type or since the last attempt.
        if (entry.getClient() != client
                || lastMove.get() != move
                    || serviceManager.isShuttingDown()) {
            return;
        }

        long gracePeriod = Math.max(0, TimeUnit.NANOSECONDS.toMillis(move.getDeadline() - System.nanoTime()));
        RedisURI configured = new RedisURI(config.getMasterAddress());

        CompletableFuture.completedFuture(target)
                .thenCompose(serviceManager::resolve)
                .thenCompose(address -> {
                    log.info("Master {} is moving to {}, its connections are handed over within {} ms",
                            client.getAddr(), address, gracePeriod);
                    return entry.handoffMaster(address, configured, gracePeriod);
                })
                .whenComplete((master, e) -> {
                    if (e == null) {
                        // The move isn't over for the new endpoint either. Its connections are new, so they
                        // haven't received the notification that relaxes the timeouts for the grace period.
                        master.extendMaintenance(gracePeriod);
                        return;
                    }

                    // The endpoint may not take connections yet, or another change of the master may be in
                    // progress. A master that stays loses its connections when the old endpoint goes, with
                    // nothing left to connect to, so the handoff is tried again while the grace period lasts.
                    if (move.getDeadline() - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(HANDOFF_RETRY_INTERVAL)) {
                        log.error("Unable to hand master {} over to {}", client.getAddr(), target, e);
                        return;
                    }
                    log.warn("Unable to hand master {} over to {}, next attempt in {} ms",
                            client.getAddr(), target, HANDOFF_RETRY_INTERVAL, e);
                    serviceManager.newTimeout(t -> handoff(entry, client, move, target),
                                                HANDOFF_RETRY_INTERVAL, TimeUnit.MILLISECONDS);
                });
    }

    private static MasterSlaveServersConfig create(SingleServerConfig cfg) {
        MasterSlaveServersConfig newconfig = new MasterSlaveServersConfig();
        
        if (cfg.getUsername() != null) {
            newconfig.setUsername(cfg.getUsername());
        }
        if (cfg.getPassword() != null) {
            newconfig.setPassword(cfg.getPassword());
        }
        if (!(cfg.getNameMapper() instanceof DefaultNameMapper)) {
            newconfig.setNameMapper(cfg.getNameMapper());
        }
        if (!(cfg.getCommandMapper() instanceof DefaultCommandMapper)) {
            newconfig.setCommandMapper(cfg.getCommandMapper());
        }
        if (!(cfg.getCredentialsResolver() instanceof DefaultCredentialsResolver)) {
            newconfig.setCredentialsResolver(cfg.getCredentialsResolver());
        }
        
        if (cfg.getSslVerificationMode() != SslVerificationMode.STRICT) {
            newconfig.setSslVerificationMode(cfg.getSslVerificationMode());
        }
        if (cfg.getSslKeystoreType() != null) {
            newconfig.setSslKeystoreType(cfg.getSslKeystoreType());
        }
        if (cfg.getSslProvider() != SslProvider.JDK) {
            newconfig.setSslProvider(cfg.getSslProvider());
        }
        if (cfg.getSslTruststore() != null) {
            newconfig.setSslTruststore(cfg.getSslTruststore());
        }
        if (cfg.getSslTruststorePassword() != null) {
            newconfig.setSslTruststorePassword(cfg.getSslTruststorePassword());
        }
        if (cfg.getSslKeystore() != null) {
            newconfig.setSslKeystore(cfg.getSslKeystore());
        }
        if (cfg.getSslKeystorePassword() != null) {
            newconfig.setSslKeystorePassword(cfg.getSslKeystorePassword());
        }
        if (cfg.getSslProtocols() != null) {
            newconfig.setSslProtocols(cfg.getSslProtocols());
        }
        if (cfg.getSslCiphers() != null) {
            newconfig.setSslCiphers(cfg.getSslCiphers());
        }
        if (cfg.getSslKeyManagerFactory() != null) {
            newconfig.setSslKeyManagerFactory(cfg.getSslKeyManagerFactory());
        }
        if (cfg.getSslTrustManagerFactory() != null) {
            newconfig.setSslTrustManagerFactory(cfg.getSslTrustManagerFactory());
        }
        
        if (cfg.isKeepAlive()) {
            newconfig.setKeepAlive(cfg.isKeepAlive());
        }
        if (cfg.getTcpKeepAliveCount() != 0) {
            newconfig.setTcpKeepAliveCount(cfg.getTcpKeepAliveCount());
        }
        if (cfg.getTcpKeepAliveIdle() != 0) {
            newconfig.setTcpKeepAliveIdle(cfg.getTcpKeepAliveIdle());
        }
        if (cfg.getTcpKeepAliveInterval() != 0) {
            newconfig.setTcpKeepAliveInterval(cfg.getTcpKeepAliveInterval());
        }
        if (cfg.getTcpUserTimeout() != 0) {
            newconfig.setTcpUserTimeout(cfg.getTcpUserTimeout());
        }
        if (!cfg.isTcpNoDelay()) {
            newconfig.setTcpNoDelay(cfg.isTcpNoDelay());
        }
        
        newconfig.setPingConnectionInterval(cfg.getPingConnectionInterval());
        newconfig.setRetryAttempts(cfg.getRetryAttempts());
        newconfig.setRetryDelay(cfg.getRetryDelay());
        newconfig.setReconnectionDelay(cfg.getReconnectionDelay());
        newconfig.setTimeout(cfg.getTimeout());
        newconfig.setDatabase(cfg.getDatabase());
        newconfig.setClientName(cfg.getClientName());
        newconfig.setMasterAddress(cfg.getAddress());
        newconfig.setMasterConnectionPoolSize(cfg.getConnectionPoolSize());
        newconfig.setSubscriptionsPerConnection(cfg.getSubscriptionsPerConnection());
        newconfig.setSubscriptionConnectionPoolSize(cfg.getSubscriptionConnectionPoolSize());
        newconfig.setConnectTimeout(cfg.getConnectTimeout());
        newconfig.setIdleConnectionTimeout(cfg.getIdleConnectionTimeout());
        newconfig.setDnsMonitoringInterval(cfg.getDnsMonitoringInterval());
        newconfig.setDnsMonitoringTimes(cfg.getDnsMonitoringTimes());
        newconfig.setMasterConnectionMinimumIdleSize(cfg.getConnectionMinimumIdleSize());
        newconfig.setSubscriptionConnectionMinimumIdleSize(cfg.getSubscriptionConnectionMinimumIdleSize());
        newconfig.setReadMode(ReadMode.MASTER);
        newconfig.setSubscriptionMode(SubscriptionMode.MASTER);
        newconfig.setSubscriptionTimeout(cfg.getSubscriptionTimeout());
        
        return newconfig;
    }

}
