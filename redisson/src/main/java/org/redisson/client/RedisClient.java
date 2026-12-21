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
package org.redisson.client;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOption;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.ChannelGroupFuture;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.kqueue.KQueueDatagramChannel;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioChannelOption;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.channel.unix.DomainSocketChannel;
import io.netty.channel.uring.IoUringChannelOption;
import io.netty.channel.uring.IoUringSocketChannel;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsServerAddressStreamProviders;
import io.netty.util.HashedWheelTimer;
import io.netty.util.NetUtil;
import io.netty.util.Timer;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.FutureListener;
import org.redisson.api.RFuture;
import org.redisson.client.handler.RedisChannelInitializer;
import org.redisson.client.handler.RedisChannelInitializer.Type;
import org.redisson.config.MaintenanceNotificationsMode;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.misc.RedisURI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * Low-level Redis client
 * 
 * @author Nikita Koksharov
 *
 */
public final class RedisClient {

    private static final Logger log = LoggerFactory.getLogger(RedisClient.class);

    private final AtomicReference<CompletableFuture<InetSocketAddress>> resolvedAddrFuture = new AtomicReference<>();
    private final Bootstrap bootstrap;
    private final Bootstrap pubSubBootstrap;
    private final RedisURI uri;
    private SocketAddress resolvedAddr;
    private final ChannelGroup channels;

    private final ExecutorService executor;
    private final long commandTimeout;
    private final Timer timer;
    private final RedisClientConfig config;

    private boolean hasOwnTimer;
    private boolean hasOwnExecutor;
    private boolean hasOwnGroup;
    private boolean hasOwnResolver;
    private volatile boolean shutdown;

    private final MaintenanceWindow maintenanceWindow = new MaintenanceWindow(System::nanoTime);

    public static RedisClient create(RedisClientConfig config) {
        return new RedisClient(config);
    }
    
    private RedisClient(RedisClientConfig config) {
        RedisClientConfig copy = new RedisClientConfig(config);
        if (copy.getTimer() == null) {
            copy.setTimer(new HashedWheelTimer());
            hasOwnTimer = true;
        }
        if (copy.getGroup() == null) {
            copy.setGroup(new NioEventLoopGroup());
            hasOwnGroup = true;
        }
        if (copy.getExecutor() == null) {
            copy.setExecutor(Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors() * 2));
            hasOwnExecutor = true;
        }
        if (copy.getResolverGroup() == null) {
            if (config.getSocketChannelClass() == EpollSocketChannel.class) {
                copy.setResolverGroup(new DnsAddressResolverGroup(EpollDatagramChannel.class, DnsServerAddressStreamProviders.platformDefault()));
            } else if (config.getSocketChannelClass() == KQueueSocketChannel.class) {
                copy.setResolverGroup(new DnsAddressResolverGroup(KQueueDatagramChannel.class, DnsServerAddressStreamProviders.platformDefault()));
            } else {
                copy.setResolverGroup(new DnsAddressResolverGroup(NioDatagramChannel.class, DnsServerAddressStreamProviders.platformDefault()));
            }
            hasOwnResolver = true;
        }

        this.config = copy;
        this.executor = copy.getExecutor();
        this.timer = copy.getTimer();
        
        uri = copy.getAddress();
        resolvedAddr = copy.getAddr();

        if (uri.isUDS()) {
            resolvedAddr = new DomainSocketAddress(uri.getHost());
        }
        if (resolvedAddr != null) {
            resolvedAddrFuture.set(CompletableFuture.completedFuture(getAddr()));
        }

        channels = new DefaultChannelGroup(copy.getGroup().next());
        bootstrap = createBootstrap(copy, Type.PLAIN);
        pubSubBootstrap = createBootstrap(copy, Type.PUBSUB);
        
        this.commandTimeout = copy.getCommandTimeout();
    }

    private Bootstrap createBootstrap(RedisClientConfig config, Type type) {
        Bootstrap bootstrap = new Bootstrap()
                        .resolver(config.getResolverGroup())
                        .channel(config.getSocketChannelClass())
                        .group(config.getGroup());

        bootstrap.handler(new RedisChannelInitializer(bootstrap, config, this, channels, type));
        bootstrap.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.getConnectTimeout());

        if (!DomainSocketChannel.class.isAssignableFrom(config.getSocketChannelClass())) {
            applyTCPOptions(config, bootstrap);
        }

        config.getNettyHook().afterBoostrapInitialization(bootstrap);
        return bootstrap;
    }

    private void applyTCPOptions(RedisClientConfig config, Bootstrap bootstrap) {
        bootstrap.option(ChannelOption.SO_KEEPALIVE, config.isKeepAlive());
        bootstrap.option(ChannelOption.TCP_NODELAY, config.isTcpNoDelay());

        if (config.getSocketChannelClass() == NioSocketChannel.class) {
            SocketOption<Integer> countOption = null;
            SocketOption<Integer> idleOption = null;
            SocketOption<Integer> intervalOption = null;
            try {
                // fixes Intellij compilation issue with JDK 1.8
                Class<?> options = Class.forName("jdk.net.ExtendedSocketOptions");

                countOption = (SocketOption<Integer>) options.getDeclaredField("TCP_KEEPCOUNT").get(null);
                idleOption = (SocketOption<Integer>) options.getDeclaredField("TCP_KEEPIDLE").get(null);
                intervalOption = (SocketOption<Integer>) options.getDeclaredField("TCP_KEEPINTERVAL").get(null);
            } catch (ReflectiveOperationException e) {
                // skip
            }

            if (config.getTcpKeepAliveCount() > 0 && countOption != null) {
                bootstrap.option(NioChannelOption.of(countOption), config.getTcpKeepAliveCount());
            }
            if (config.getTcpKeepAliveIdle() > 0 && idleOption != null) {
                bootstrap.option(NioChannelOption.of(idleOption), config.getTcpKeepAliveIdle());
            }
            if (config.getTcpKeepAliveInterval() > 0 && intervalOption != null) {
                bootstrap.option(NioChannelOption.of(intervalOption), config.getTcpKeepAliveInterval());
            }
        } else if (config.getSocketChannelClass() == EpollSocketChannel.class) {
            if (config.getTcpKeepAliveCount() > 0) {
                bootstrap.option(EpollChannelOption.TCP_KEEPCNT, config.getTcpKeepAliveCount());
            }
            if (config.getTcpKeepAliveIdle() > 0) {
                bootstrap.option(EpollChannelOption.TCP_KEEPIDLE, config.getTcpKeepAliveIdle());
            }
            if (config.getTcpKeepAliveInterval() > 0) {
                bootstrap.option(EpollChannelOption.TCP_KEEPINTVL, config.getTcpKeepAliveInterval());
            }
            if (config.getTcpUserTimeout() > 0) {
                bootstrap.option(EpollChannelOption.TCP_USER_TIMEOUT, config.getTcpUserTimeout());
            }
        } else {
            applyIoUringSettings(config, bootstrap);
        }
    }

    // for Quarkus substitution
    private static void applyIoUringSettings(RedisClientConfig config, Bootstrap bootstrap) {
        if (config.getSocketChannelClass() == IoUringSocketChannel.class) {
            if (config.getTcpKeepAliveCount() > 0) {
                bootstrap.option(IoUringChannelOption.TCP_KEEPCNT, config.getTcpKeepAliveCount());
            }
            if (config.getTcpKeepAliveIdle() > 0) {
                bootstrap.option(IoUringChannelOption.TCP_KEEPIDLE, config.getTcpKeepAliveIdle());
            }
            if (config.getTcpKeepAliveInterval() > 0) {
                bootstrap.option(IoUringChannelOption.TCP_KEEPINTVL, config.getTcpKeepAliveInterval());
            }
            if (config.getTcpUserTimeout() > 0) {
                bootstrap.option(IoUringChannelOption.TCP_USER_TIMEOUT, config.getTcpUserTimeout());
            }
        }
    }

    public InetSocketAddress getAddr() {
        if (resolvedAddr instanceof DomainSocketAddress) {
            try {
                return new InetSocketAddress(InetAddress.getByAddress(((DomainSocketAddress) resolvedAddr).path(), new byte[]{127, 0, 0, 1}), uri.getPort()) {
                    @Override
                    public String toString() {
                        return ((DomainSocketAddress) resolvedAddr).path();
                    }
                };
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException(e);
            }
        }

        return (InetSocketAddress) resolvedAddr;
    }

    public long getCommandTimeout() {
        return commandTimeout;
    }

    public RedisClientConfig getConfig() {
        return config;
    }

    public Timer getTimer() {
        return timer;
    }
    
    public RedisConnection connect() {
        try {
            return connectAsync().toCompletableFuture().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RedisException) {
                throw (RedisException) e.getCause();
            } else {
                throw new RedisConnectionException("Unable to connect to: " + uri, e);
            }
        }
    }
    
    public CompletableFuture<InetSocketAddress> resolveAddr() {
        if (resolvedAddrFuture.get() != null) {
            return resolvedAddrFuture.get();
        }
        
        CompletableFuture<InetSocketAddress> promise = new CompletableFuture<>();
        if (!resolvedAddrFuture.compareAndSet(null, promise)) {
            return resolvedAddrFuture.get();
        }
        
        byte[] addr = NetUtil.createByteArrayFromIpAddressString(uri.getHost());
        if (addr != null) {
            try {
                resolvedAddr = new InetSocketAddress(InetAddress.getByAddress(uri.getHost(), addr), uri.getPort());
            } catch (UnknownHostException e) {
                // skip
            }
            promise.complete((InetSocketAddress) resolvedAddr);
            return promise;
        }
        
        AddressResolver<InetSocketAddress> resolver = (AddressResolver<InetSocketAddress>) bootstrap.config().resolver().getResolver(bootstrap.config().group().next());
        Future<InetSocketAddress> resolveFuture = resolver.resolve(InetSocketAddress.createUnresolved(uri.getHost(), uri.getPort()));
        resolveFuture.addListener((FutureListener<InetSocketAddress>) future -> {
            if (!future.isSuccess()) {
                promise.completeExceptionally(new RedisConnectionException(future.cause()));
                return;
            }

            InetSocketAddress resolved = future.getNow();
            byte[] addr1 = resolved.getAddress().getAddress();
            resolvedAddr = new InetSocketAddress(InetAddress.getByAddress(uri.getHost(), addr1), resolved.getPort());
            promise.complete((InetSocketAddress) resolvedAddr);
        });
        return promise;
    }

    public RFuture<RedisConnection> connectAsync() {
        CompletionStage<SocketAddress> addrFuture = resolveSocket();
        CompletionStage<RedisConnection> f = addrFuture.thenCompose(res -> {
            CompletableFuture<RedisConnection> r = new CompletableFuture<>();
            ChannelFuture channelFuture = bootstrap.connect(res);
            channelFuture.addListener((ChannelFutureListener) future -> {
                if (isShutdown()) {
                    RedisConnectionException cause = new RedisConnectionException("RedisClient is shutdown");
                    r.completeExceptionally(cause);
                    return;
                }

                if (future.isSuccess()) {
                    RedisConnection c = RedisConnection.getFrom(future.channel());
                    c.getConnectionPromise().whenComplete((res1, e) -> {
                        bootstrap.config().group().execute(() -> {
                            if (e == null) {
                                if (!r.complete(c)) {
                                    c.closeAsync();
                                } else {
                                    executor.execute(() -> {
                                        if (config.getConnectedListener() != null) {
                                            config.getConnectedListener().accept((InetSocketAddress) getAddr());
                                        }
                                    });
                                }
                            } else {
                                r.completeExceptionally(e);
                                c.closeAsync();
                            }
                        });
                    });
                } else {
                    bootstrap.config().group().execute(() -> r.completeExceptionally(future.cause()));
                }
            });
            return r;
        });
        return new CompletableFutureWrapper<>(f);
    }

    private CompletionStage<SocketAddress> resolveSocket() {
        if (uri.isUDS()) {
            return CompletableFuture.completedFuture(resolvedAddr);
        }
        return resolveAddr().thenApply(s -> s);
    }

    public RedisPubSubConnection connectPubSub() {
        try {
            return connectPubSubAsync().toCompletableFuture().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RedisException) {
                throw (RedisException) e.getCause();
            } else {
                throw new RedisConnectionException("Unable to connect to: " + uri, e);
            }
        }
    }

    public RFuture<RedisPubSubConnection> connectPubSubAsync() {
        CompletionStage<SocketAddress> nameFuture = resolveSocket();
        CompletionStage<RedisPubSubConnection> f = nameFuture.thenCompose(res -> {
            CompletableFuture<RedisPubSubConnection> r = new CompletableFuture<>();
            ChannelFuture channelFuture = pubSubBootstrap.connect(res);
            channelFuture.addListener((ChannelFutureListener) future -> {
                if (isShutdown()) {
                    RedisConnectionException cause = new RedisConnectionException("RedisClient is shutdown");
                    r.completeExceptionally(cause);
                    return;
                }

                if (future.isSuccess()) {
                    RedisPubSubConnection c = RedisPubSubConnection.getFrom(future.channel());
                    c.getConnectionPromise().whenComplete((res1, e) -> {
                        pubSubBootstrap.config().group().execute(() -> {
                            if (e == null) {
                                if (!r.complete(c)) {
                                    c.closeAsync();
                                }
                            } else {
                                r.completeExceptionally(e);
                                c.closeAsync();
                            }
                        });
                    });
                } else {
                    pubSubBootstrap.config().group().execute(() -> r.completeExceptionally(future.cause()));
                }
            });
            return r;
        });
        return new CompletableFutureWrapper<>(f);
    }

    public void shutdown() {
        shutdownAsync().toCompletableFuture().join();
    }

    public RFuture<Void> shutdownAsync() {
        shutdown = true;
        CompletableFuture<Void> result = new CompletableFuture<>();
        if (channels.isEmpty() || config.getGroup().isShuttingDown()) {
            shutdown(result);
            return new CompletableFutureWrapper<>(result);
        }

        for (Channel channel : channels) {
            RedisConnection connection = RedisConnection.getFrom(channel);
            if (connection != null) {
                connection.closeAsync();
            }
        }

        ChannelGroupFuture channelsFuture = channels.close();
        channelsFuture.addListener((FutureListener<Void>) future -> {
            if (!future.isSuccess()) {
                result.completeExceptionally(future.cause());
                return;
            }

            shutdown(result);
        });

        return new CompletableFutureWrapper<>(result);
    }

    public boolean isShutdown() {
        return shutdown || bootstrap.config().group().isShuttingDown();
    }

    /**
     * Returns whether the node is under maintenance according to its maintenance notifications.
     *
     * @return <code>true</code> if under maintenance
     */
    public boolean isMaintenanceInProgress() {
        return maintenanceWindow.isOpen();
    }

    /**
     * Keeps the node under maintenance for the given time, as a MOVING notification does for its grace period.
     * A connection manager calls it for the node which a MOVING notification has moved an endpoint to:
     * that node takes the endpoint over during the grace period, and no connection to it has received
     * the notification.
     *
     * @param time time in milliseconds
     */
    public void extendMaintenance(long time) {
        maintenanceWindow.openMoving(TimeUnit.MILLISECONDS.toNanos(time));
    }

    /**
     * Handles a maintenance notification received by a connection of this client.
     * Called in the connection's event loop.
     *
     * @param event maintenance notification
     */
    public void onMaintenanceEvent(MaintenanceEvent event) {
        // a server sends notifications only on request, but if one comes unrequested, nothing follows it
        if (config.getMaintenanceNotifications() == MaintenanceNotificationsMode.OFF) {
            log.debug("Maintenance notification {} received from {} is ignored, notifications are off", event, this);
            return;
        }

        // Every connection to the node receives a copy, so only a notification that starts a maintenance is
        // logged at info level. Not atomic with the update: copies handled at the same moment may all be logged.
        boolean started = !maintenanceWindow.isOpen();
        switch (event.getType()) {
            case MIGRATING:
            case FAILING_OVER:
            case SMIGRATING:
                maintenanceWindow.open();
                break;
            case MIGRATED:
            case FAILED_OVER:
            case SMIGRATED:
                maintenanceWindow.close(TimeUnit.MILLISECONDS.toNanos(config.getMaintenanceRelaxedTimeout()));
                started = false;
                break;
            case MOVING:
                maintenanceWindow.openMoving(TimeUnit.SECONDS.toNanos(event.getTime()));
                break;
            default:
                throw new AssertionError("unhandled " + event.getType());
        }

        if (started) {
            log.info("Maintenance notification {} received from {}, the node is under maintenance", event, this);
        } else {
            log.debug("Maintenance notification {} received from {}", event, this);
        }

        BiConsumer<RedisClient, MaintenanceEvent> listener = config.getMaintenanceListener();
        if (listener == null) {
            return;
        }
        // not in the event loop: a listener may close connections, including the one that decodes this event
        try {
            executor.execute(() -> {
                try {
                    listener.accept(this, event);
                } catch (Exception e) {
                    log.error("Unable to handle maintenance notification {} of {}", event, this, e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.debug("Maintenance notification {} of {} isn't handled, the executor is shut down", event, this);
        }
    }

    private void shutdown(CompletableFuture<Void> result) {
        if (!hasOwnTimer && !hasOwnExecutor && !hasOwnResolver && !hasOwnGroup) {
            result.complete(null);
        } else {
            Thread t = new Thread() {
                @Override
                public void run() {
                    try {
                        if (hasOwnTimer) {
                            timer.stop();
                        }
                        
                        if (hasOwnExecutor) {
                            executor.shutdown();
                            executor.awaitTermination(15, TimeUnit.SECONDS);
                        }
                        
                        if (hasOwnResolver) {
                            bootstrap.config().resolver().close();
                        }
                        if (hasOwnGroup) {
                            bootstrap.config().group().shutdownGracefully();
                        }
                    } catch (Exception e) {
                        result.completeExceptionally(e);
                        return;
                    }

                    result.complete(null);
                }
            };
            t.start();
        }
    }

    @Override
    public String toString() {
        return "[addr=" + uri + "," + resolvedAddr + "]";
    }

}
