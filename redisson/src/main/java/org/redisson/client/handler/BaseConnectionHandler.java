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
package org.redisson.client.handler;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import org.redisson.client.*;
import org.redisson.client.protocol.QueueCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.MaintenanceEndpointType;
import org.redisson.config.MaintenanceNotificationsMode;
import org.redisson.config.Protocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public abstract class BaseConnectionHandler<C extends RedisConnection> extends ChannelInboundHandlerAdapter {

    private static final Logger log = LoggerFactory.getLogger(BaseConnectionHandler.class);

    final RedisClient redisClient;
    final CompletableFuture<C> connectionPromise = new CompletableFuture<>();
    C connection;

    public BaseConnectionHandler(RedisClient redisClient) {
        super();
        this.redisClient = redisClient;
    }

    @Override
    public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
        if (connection == null) {
            connection = createConnection(ctx);
        }
        super.channelRegistered(ctx);
    }

    abstract C createConnection(ChannelHandlerContext ctx);

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        RedisClientConfig config = redisClient.getConfig();
        CompletableFuture<Void> future = authWithCredential()
                .thenCompose(ignored -> initializeConnection(config, ctx.channel()));

        future.whenComplete((res, e) -> {
            if (e != null) {
                Throwable cause = cause(future);
                if (cause instanceof RedisRetryException) {
                    ctx.executor().schedule(() -> {
                        channelActive(ctx);
                    }, 1, TimeUnit.SECONDS);
                    return;
                }
                connection.closeAsync();
                connectionPromise.completeExceptionally(cause);
                return;
            }

            startRenewal(ctx, config);

            ctx.fireChannelActive();
            connectionPromise.complete(connection);
        });
    }

    private CompletableFuture<Void> initializeConnection(RedisClientConfig config, Channel channel) {
        List<CompletableFuture<?>> futures = new ArrayList<>(5);

        if (config.getProtocol() == Protocol.RESP3) {
            CompletionStage<Object> f1 = connection.async(RedisCommands.HELLO, "3");
            futures.add(f1.toCompletableFuture());
        }

        if (config.getDatabase() != 0) {
            CompletionStage<Object> future = connection.async(RedisCommands.SELECT, config.getDatabase());
            futures.add(future.toCompletableFuture());
        }
        if (config.getClientName() != null) {
            CompletionStage<Object> future = connection.async(RedisCommands.CLIENT_SETNAME, config.getClientName());
            futures.add(future.toCompletableFuture());
        }
        if (!config.getCapabilities().isEmpty()) {
            CompletionStage<Object> future = connection.async(RedisCommands.CLIENT_CAPA, config.getCapabilities().toArray());
            futures.add(future.toCompletableFuture());
        }
        if (config.isReadOnly()) {
            CompletionStage<Object> future = connection.async(RedisCommands.READONLY);
            futures.add(future.toCompletableFuture());
        }
        if (config.getProtocol() == Protocol.RESP3
                && config.getMaintenanceNotifications() != MaintenanceNotificationsMode.OFF
                    && !(connection instanceof RedisPubSubConnection)) {
            MaintenanceEndpointType endpointType = config.getMaintenanceEndpointType();
            if (endpointType == MaintenanceEndpointType.AUTO) {
                endpointType = resolveEndpointType(channel.remoteAddress(), config.getAddress().isSsl());
            }
            CompletableFuture<Object> future = connection.async(RedisCommands.CLIENT_MAINT_NOTIFICATIONS,
                                                    "ON", "moving-endpoint-type", endpointType.getValue())
                                                    .toCompletableFuture();
            if (config.getMaintenanceNotifications() == MaintenanceNotificationsMode.AUTO) {
                future = future.exceptionally(e -> {
                    log.debug("Maintenance notifications aren't enabled for channel: {}", channel, e);
                    return null;
                });
            }
            futures.add(future);
        }
        if (config.getPingConnectionInterval() > 0) {
            CompletionStage<Object> future = connection.async(RedisCommands.PING);
            futures.add(future.toCompletableFuture());
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    private CompletionStage<Void> startRenewal(ChannelHandlerContext ctx, RedisClientConfig config) {
        if (isClosed(ctx, connection)) {
            return CompletableFuture.completedFuture(null);
        }

        return config.getCredentialsResolver()
                .nextRenewal()
                .thenCompose(r -> {
                    QueueCommand currentCommand = connection.getCurrentCommandData();
                    if (currentCommand != null && currentCommand.isBlockingCommand()) {
                        return connection.forceFastReconnectAsync();
                    }
                    return authWithCredential();
                })
                .thenCompose(r -> startRenewal(ctx, config))
                .exceptionally(cause -> {
                    if (isClosed(ctx, connection)) {
                        return null;
                    }

                    if (!(cause instanceof RedisRetryException)) {
                        log.error("Unable to send AUTH command over channel: {}", ctx.channel(), cause);

                        log.debug("channel: {} closed due to AUTH error response", ctx.channel());
                        ctx.channel().close();
                        return null;
                    }

                    log.warn("Renewal cycle failed, retrying", cause);

                    config.getTimer().newTimeout(t -> {
                        startRenewal(ctx, config);
                    }, 1, TimeUnit.SECONDS);

                    return null;
                });
    }

    protected CompletableFuture<Void> authWithCredential() {
        RedisClientConfig config = redisClient.getConfig();
        InetSocketAddress addr = redisClient.resolveAddr().getNow(null);
        CompletionStage<Void> f = config.getCredentialsResolver().resolve(addr)
                .thenCompose(credentials -> {
                    String password = Objects.toString(config.getAddress().getPassword(),
                            Objects.toString(credentials.getPassword(), config.getPassword()));
                    if (password != null) {
                        CompletionStage<Void> future;
                        String username = Objects.toString(config.getAddress().getUsername(),
                                Objects.toString(credentials.getUsername(), config.getUsername()));
                        if (username != null) {
                            future = connection.async(RedisCommands.AUTH, username, password);
                        } else {
                            future = connection.async(RedisCommands.AUTH, password);
                        }
                        return future;
                    }
                    return CompletableFuture.completedFuture(null);
                });

        return f.toCompletableFuture();
    }

    protected Throwable cause(CompletableFuture<?> future) {
        try {
            future.toCompletableFuture().getNow(null);
            return null;
        } catch (CompletionException ex2) {
            return ex2.getCause();
        } catch (CancellationException ex1) {
            return ex1;
        }
    }

    static MaintenanceEndpointType resolveEndpointType(SocketAddress remoteAddress, boolean ssl) {
        boolean internal = false;
        if (remoteAddress instanceof InetSocketAddress
                && ((InetSocketAddress) remoteAddress).getAddress() != null) {
            InetAddress address = ((InetSocketAddress) remoteAddress).getAddress();
            // the IPv6 unique local range fc00::/7 has no InetAddress method
            internal = address.isLoopbackAddress()
                        || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress()
                        || (address instanceof Inet6Address && (address.getAddress()[0] & 0xfe) == 0xfc);
        }

        if (internal) {
            if (ssl) {
                return MaintenanceEndpointType.INTERNAL_FQDN;
            }
            return MaintenanceEndpointType.INTERNAL_IP;
        }
        if (ssl) {
            return MaintenanceEndpointType.EXTERNAL_FQDN;
        }
        return MaintenanceEndpointType.EXTERNAL_IP;
    }

    private static boolean isClosed(ChannelHandlerContext ctx, RedisConnection connection) {
        return connection.isClosed()
                || !ctx.channel().equals(connection.getChannel())
                || ctx.isRemoved()
                || connection.getRedisClient().isShutdown();
    }
    
}
