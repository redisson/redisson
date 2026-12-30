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
package org.redisson.misc;

import io.netty.util.NetUtil;

import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public final class RedisURI {

    public static final String REDIS_PROTOCOL= "redis://";
    public static final String REDIS_SSL_PROTOCOL = "rediss://";
    public static final String REDIS_UDS_PROTOCOL= "redis+uds://";

    public static final String VALKEY_PROTOCOL= "valkey://";
    public static final String VALKEY_SSL_PROTOCOL = "valkeys://";
    public static final String VALKEY_UDS_PROTOCOL= "valkey+uds://";

    private final String scheme;
    private final String host;
    private final int port;
    private String username;
    private String password;
    private int hashCode;

    public static boolean isValid(String url) {
        return url.startsWith(REDIS_PROTOCOL)
                || url.startsWith(REDIS_SSL_PROTOCOL)
                    || url.startsWith(VALKEY_PROTOCOL)
                        || url.startsWith(VALKEY_SSL_PROTOCOL)
                            || url.startsWith(REDIS_UDS_PROTOCOL)
                                || url.startsWith(VALKEY_UDS_PROTOCOL);
    }

    public RedisURI(String scheme, String host, int port) {
        this.scheme = scheme;
        this.host = host;
        this.port = port;
        this.hashCode = Objects.hash(isSsl(), host, port);
    }

    public RedisURI(String username, String password, RedisURI baseUri) {
        this.scheme = baseUri.scheme;
        this.host = baseUri.host;
        this.port = baseUri.port;
        this.username = username;
        this.password = password;
        this.hashCode = Objects.hash(isSsl(), host, port);
    }

    public RedisURI(String uri) {
        if (!isValid(uri)) {
            throw new IllegalArgumentException("Redis url should start with redis:// or rediss:// (for SSL connection) or valkey:// or valkeys:// (for SSL connection)");
        }

        scheme = uri.split("://")[0];

        try {
            if (isUDS()) {
                host = uri.split("://")[1];
                port = 0;
                return;
            }

            if (uri.split(":").length < 3) {
                throw new IllegalArgumentException("Redis url doesn't contain a port");
            }

            String urlHost = parseUrl(uri);

            URL url = new URL(urlHost);
            if (url.getUserInfo() != null) {
                String[] details = url.getUserInfo().split(":", 2);
                if (details.length == 1) {
                    // According to RFC 1738 section 3.1, the password can be omitted.
                    // However, Redis CLI extends this URL semantic and uses the single auth component as password
                    password = decode(details[0]);
                } else if (details.length == 2) {
                    if (!details[0].isEmpty()) {
                        username = decode(details[0]);
                    }
                    password = decode(details[1]);
                }
            }
            if (url.getHost().isEmpty()) {
                throw new IllegalArgumentException("Redis host can't be parsed");
            }

            host = url.getHost();
            port = url.getPort();
        } catch (MalformedURLException | UnsupportedEncodingException e) {
            throw new IllegalArgumentException(e);
        }
        this.hashCode = Objects.hash(isSsl(), host, port);
    }

    private static String decode(String value) throws UnsupportedEncodingException {
        // URLDecoder implements form decoding and turns '+' into a space,
        // but userinfo is only percent-encoded, so '+' must stay literal.
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.toString());
    }

    private String parseUrl(String uri) {
        int hostStartIndex = uri.indexOf("://") + 3;
        String urlHost = "http://" + uri.substring(hostStartIndex);
        String ipV6Host = uri.substring(hostStartIndex, uri.lastIndexOf(":"));
        if (ipV6Host.contains("@")) {
            ipV6Host = ipV6Host.split("@")[1];
        }
        if (ipV6Host.contains(":") && !ipV6Host.startsWith("[")) {
            urlHost = urlHost.replace(ipV6Host, "[" + ipV6Host + "]");
        }
        return urlHost;
    }

    public String getScheme() {
        return scheme;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public boolean isSsl() {
        return "rediss".equals(scheme) || "valkeys".equals(scheme);
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isUDS() {
        return "redis+uds".equals(scheme) || "valkey+uds".equals(scheme);
    }

    public boolean isIP() {
        return NetUtil.createByteArrayFromIpAddressString(host) != null;
    }

    private String trimIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
    
    public boolean equals(InetSocketAddress entryAddr) {
        if (entryAddr == null) {
            return false;
        }
        String ip = trimIpv6Brackets(getHost());
        // getAddress() is null for an unresolved address, in which case only the host name can match
        boolean hostMatches = ip.equals(entryAddr.getHostName())
                || (entryAddr.getAddress() != null && ip.equals(entryAddr.getAddress().getHostAddress()));
        return hostMatches && entryAddr.getPort() == getPort();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        RedisURI redisURI = (RedisURI) o;
        return isSsl() == redisURI.isSsl() && port == redisURI.port && Objects.equals(host, redisURI.host);
    }

    @Override
    public int hashCode() {
        return hashCode;
    }

    public String toURIString() {
        if (username != null && password != null) {
            return getScheme() + "://" + username + ":" + password + "@" + trimIpv6Brackets(host) + ":" + port;
        } else if (password != null) {
            return getScheme() + "://" + password + "@" + trimIpv6Brackets(host) + ":" + port;
        }
        return getScheme() + "://" + trimIpv6Brackets(host) + ":" + port;
    }

    @Override
    public String toString() {
        if (username != null && password != null) {
            return getScheme() + "://***:***@" + trimIpv6Brackets(host) + ":" + port;
        } else if (password != null) {
            return getScheme() + "://***@" + trimIpv6Brackets(host) + ":" + port;
        }
        return getScheme() + "://" + trimIpv6Brackets(host) + ":" + port;
    }
    
}
