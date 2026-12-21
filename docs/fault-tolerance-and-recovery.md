When building applications that use Valkey or Redis, ensuring reliable command execution is crucial for maintaining data consistency and application stability. Redisson handles command failures, Valkey or Redis deployment topology changes, network interruptions, and connection issues through configurable retry and reconnection strategies.

Redisson implements a multi-layered approach to command execution reliability that addresses different types of failures:

- **Command-Level Retries**: When a Valkey or Redis command fails due to network issues or temporary server unavailability, Redisson can automatically retry the operation based on configured parameters.

- **Connection-Level Recovery**: When connections are broken or become unavailable, Redisson handles reconnection attempts to restore connectivity to Valkey or Redis servers. Applied to any type of Valkey and Redis nodes.

- **Server-Level Recovery**: Redisson allows to implement a custom logic via `failedSlaveNodeDetector` to mark replica node as failed. Redisson handles reconnection attempts to restore connectivity to failed Valkey or Redis servers.

- **Timeout Management**: Commands that exceed specified time limits are handled gracefully with configurable timeout policies.

## Retry Settings

**timeout**

Defines the Valkey or Redis server response timeout. The countdown starts once a command has been successfully sent. The default value is `3000` milliseconds.

**retryAttempts**  

Defines the maximum number of retry attempts for failed commands. The default value is `4` attempts. This parameter determines how many times Redisson re-attempts a failed command before throwing an exception.

**retryDelay**  

Defines the delay strategy for a new attempt to send a command. The default value is `EqualJitterDelay(Duration.ofSeconds(1), Duration.ofSeconds(2))`. This creates a delay between consecutive retry attempts to avoid overwhelming the Valkey or Redis server.

Available implementations:

- `org.redisson.config.DecorrelatedJitterDelay` - Decorrelated jitter strategy that increases delay exponentially while introducing randomness influenced by the previous backoff duration.
- `org.redisson.config.EqualJitterDelay` - Equal jitter strategy that introduces moderate randomness while maintaining some stability of delay value.
- `org.redisson.config.FullJitterDelay` - Full jitter strategy that applies complete randomization to the exponential backoff delay.
- `org.redisson.config.ConstantDelay` - A constant delay strategy that returns the same delay duration for every retry attempt.

Settings above can be overridden per Redisson object instance. These settings apply to each method of a given Redisson object instance.

Below is the example with `RBucket` object:
```java
Config config = new Config();
config.useSingleServer()
        .setRetryAttempts(2)
        .setRetryDelay(new EqualJitterDelay(Duration.ofSeconds(1), Duration.ofSeconds(2)))
        .setTimeout(5000)
        .setAddress("redis://127.0.0.1:6789");

RedissonClient client = Redisson.create(config);

// instance uses the global retryAttempts, retryDelay and timeout parameters
RBucket<MyObject> bucket = client.getBucket("myObject");

// instance with overridden retryDelay and timeout parameters
RBucket<MyObject> bucket2 = client.getBucket(PlainOptions.name("myObject")
        .timeout(Duration.ofSeconds(3))
        .retryDelay(new EqualJitterDelay(Duration.ofSeconds(1), Duration.ofSeconds(2))));
```

## Reconnection Settings

**reconnectionDelay**

Defines the delay strategy for a new attempt to reconnect a broken connection. The default value is `EqualJitterDelay(Duration.ofMillis(100), Duration.ofSeconds(10))`.

Available implementations:

- `org.redisson.config.DecorrelatedJitterDelay` - Decorrelated jitter strategy that increases delay exponentially while introducing randomness influenced by the previous backoff duration.
- `org.redisson.config.EqualJitterDelay` - Equal jitter strategy that introduces moderate randomness while maintaining some stability of delay value.
- `org.redisson.config.FullJitterDelay` - Full jitter strategy that applies complete randomization to the exponential backoff delay.
- `org.redisson.config.ConstantDelay` - A constant delay strategy that returns the same delay duration for every retry attempt.

## Maintenance Notifications

Redis Software and Redis Cloud can announce a planned maintenance to the client shortly before it starts. Redis calls this feature [smart client handoffs](https://redis.io/docs/latest/develop/clients/sch/) (SCH).

Requires **Redis Cloud** or **Redis Software 8.0.2+**, and the `RESP3` protocol. Redis Open Source and Valkey don't support the notifications.

| Server | Minimal version | Notifications are enabled |
| --- | --- | --- |
| Redis Cloud | - | by default |
| Redis Software, databases with standard routing | 8.0.2 | with the `client_maint_notifications` cluster option |
| Redis Software, databases with the OSS Cluster API | 8.0.16 | with the `oss_cluster_client_maint_notifications` cluster option |
| Redis Software for Kubernetes | 8.2.6-21 | with the `clientMaintenanceNotifications` field of the `RedisEnterpriseCluster` resource |
| Redis Open Source, Valkey | not supported | |

The notifications are RESP3 push messages, so the protocol has to be set to `RESP3`:

```java
Config config = new Config();
config.setProtocol(Protocol.RESP3);
config.useSingleServer()
        .setAddress("rediss://redis-12000.example.com:12000");
```

Redis Software sends the notifications only after a cluster administrator has set the cluster options, which are off by default, with the [cluster REST API](https://redis.io/docs/latest/operate/rs/references/rest-api/requests/cluster/):

```bash
curl -k -u "<user>:<password>" -X PUT https://<cluster host>:9443/v1/cluster \
     -H "content-type: application/json" \
     -d '{"client_maint_notifications": true, "oss_cluster_client_maint_notifications": true}'
```

Which notifications a database sends depends on the deployment, the connection method and the kind of maintenance. The Redis documentation linked above has the details.

With the default `maintenanceNotifications` setting `AUTO`, Redisson sends `CLIENT MAINT_NOTIFICATIONS ON` over each connection and continues without notifications if the server doesn't support them. Such a server answers each request with an error, which it counts in `total_error_replies` of `INFO stats`. The `OFF` setting avoids the request. Pub/sub connections and Sentinel connections don't request notifications.

Redisson reacts to the notifications as follows:

- `MIGRATING`, `FAILING_OVER`, `SMIGRATING` - the node is under maintenance. The response timeout of non-blocking commands sent to it is raised to `maintenanceRelaxedTimeout`, also for commands already waiting for a reply. If the closing notification doesn't arrive, the maintenance ends after 60 seconds.
- `MIGRATED`, `FAILED_OVER`, `SMIGRATED` - the maintenance ends after one more `maintenanceRelaxedTimeout`. In cluster mode `SMIGRATED` starts a cluster state check at once instead of waiting for `scanInterval`.
- `MOVING` - the node is under maintenance for the announced grace period. In single server mode Redisson moves to the announced endpoint: it connects to the new endpoint and sends all new commands there, while the commands already sent to the old endpoint get their replies. If the new endpoint doesn't accept the connections, Redisson tries again every second until the grace period ends. The old connections are closed when the grace period ends. Pub/sub subscriptions move to the new endpoint at once. The new endpoint is under maintenance for the rest of the grace period too. With the `NONE` endpoint type the notification names no endpoint: Redisson connects to the configured address again after half of the grace period, also if the address is the same, as it is behind a load balancer. In other modes the topology discovery follows the move.

!!! note
    Redis doesn't support smart client handoffs for blocking commands, such as `BLPOP`, and for pub/sub subscriptions. The timeout of a blocking command isn't raised during a maintenance. On a move Redisson subscribes again on the new endpoint, so messages published in between can be missed. A blocking command stays on the old endpoint until it's answered. If it's still waiting when the grace period ends, Redisson sends it again to the new endpoint, as it does on a failover.

For TLS connections the hostname of the configured address is kept for hostname verification after a move.

**maintenanceNotifications**

Defines whether to request maintenance notifications. Available values: `AUTO`, `ON`, `OFF`. The default value is `AUTO`.

**maintenanceEndpointType**

Defines the endpoint format of `MOVING` notifications. Available values: `AUTO`, `INTERNAL_IP`, `INTERNAL_FQDN`, `EXTERNAL_IP`, `EXTERNAL_FQDN`, `NONE`. The default value is `AUTO`.

**maintenanceRelaxedTimeout**

Defines the response timeout in milliseconds of non-blocking commands sent to a node under maintenance. Applied only if greater than `timeout`. The default value is `10000` milliseconds.

## Replica Node Failure Detection Settings

**failedSlaveReconnectionInterval**

Defines the interval, in milliseconds, between attempts to reconnect to a replica node that the `failedSlaveNodeDetector` has marked as failed. Once the interval has elapsed, Redisson attempts to reconnect to the failed Valkey or Redis node. The default value is `3000` milliseconds.

**failedSlaveNodeDetector**

Defines the failed Valkey or Redis secondary node detector object which implements failed node detection logic via `org.redisson.client.FailedNodeDetector` interface. The default value is `org.redisson.client.FailedConnectionDetector`

Available implementations:

- `org.redisson.client.FailedConnectionDetector` - marks the Redis or Valkey node as failed if it has ongoing connection errors in the defined checkInterval interval (in milliseconds). Default is 180000 milliseconds.
- `org.redisson.client.FailedCommandsDetector` - marks the Redis or Valkey node as failed if it has certain amount of command execution errors defined by failedCommandsLimit in the defined checkInterval interval (in milliseconds).
- `org.redisson.client.FailedCommandsTimeoutDetector` - marks the Redis or Valkey node as failed if it has a certain amount of command execution timeout errors defined by failedCommandsLimit in the defined checkInterval interval in milliseconds.