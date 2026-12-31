/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContentDecompressor;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.proxy.HttpProxyHandler;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.handler.proxy.ProxyHandler;
import io.netty.handler.proxy.Socks5ProxyHandler;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.NotSslRecordException;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.resolver.NoopAddressResolverGroup;
import io.netty.util.AttributeKey;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.logging.Level;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import org.restlet.engine.connector.AddressFilters;
import org.restlet.engine.connector.AddressRefusedException;
import org.restlet.engine.connector.ClientHelper;
import org.restlet.engine.ssl.SslUtils;
import org.restlet.engine.util.ReferenceUtils;
import org.restlet.representation.Representation;

/**
 * Base class for the Netty HTTP client connector. Connections are pooled per origin (scheme, host
 * and port). HTTP/2 connections are shared by concurrent calls, one stream per call. Here is the
 * list of parameters that are supported. They should be set in the Client's context before it is
 * started:
 *
 * <table>
 * <caption>list of supported parameters</caption>
 * <tr>
 * <th>Parameter name</th>
 * <th>Value type</th>
 * <th>Default value</th>
 * <th>Description</th>
 * </tr>
 * <tr>
 * <td>addressFilter</td>
 * <td>String</td>
 * <td>none</td>
 * <td>The built-in address filter checking the resolved address of each new connection:
 * "globallyReachable" refuses loopback, unspecified, link-local, private (site-local), unique local
 * IPv6, shared (CGNAT), multicast and the other special-purpose addresses, also in their IPv4-mapped
 * forms (see {@link AddressFilters#isGloballyReachable(java.net.InetAddress)}), so that a client
 * calling URLs supplied by others can't reach internal services. Another filter, a
 * {@code Predicate<InetSocketAddress>}, can be set in the {@value AddressFilters#ATTRIBUTE}
 * context attribute instead, which takes precedence. The filter applies to every new connection,
 * so to each redirect followed: the connection is made to the address checked, so a host name
 * resolving elsewhere later (DNS rebinding) can't get around it. Through an HTTP or SOCKS proxy,
 * including HTTP/3 through CONNECT-UDP, the client resolves the host name of the origin server and
 * refuses the request if any of its addresses is refused or if it can't be resolved (the proxy
 * itself is not checked). The connections through a CONNECT, CONNECT-UDP or SOCKS5 tunnel are then
 * opened to the first address checked rather than to the host name, so that the proxy can't resolve
 * the name to another address (DNS rebinding), while the TLS server name (SNI), the certificate
 * check and the "Host" header keep the host name: see the "proxiedTargetPinning" parameter, which
 * also covers the forward proxy. Where the proxy is given the host name, the check is only
 * best-effort, and the proxy must enforce the egress rules itself. Over a {@link NettyClientTransport} route, the addresses that the route
 * resolves to IP addresses are checked, while the names that it resolves itself, such as those of
 * an overlay network, are not. A refused address fails the call at once with a
 * {@link Status#CONNECTOR_ERROR_CONNECTION} status holding an {@link AddressRefusedException},
 * without connecting.</td>
 * </tr>
 * <tr>
 * <td>bindAddress</td>
 * <td>String</td>
 * <td>null</td>
 * <td>The address to bind socket channels to. You must set <i>both</i> this and bindPort</td>
 * </tr>
 * <tr>
 * <td>bindPort</td>
 * <td>int</td>
 * <td>null</td>
 * <td>The port to bind socket channels to. You must set <i>both</i> this and bindAddress</td>
 * </tr>
 * <tr>
 * <td>connectTimeout</td>
 * <td>long</td>
 * <td>15000</td>
 * <td>The max time in milliseconds a connection can take to connect to destinations, including
 * the TLS handshake</td>
 * </tr>
 * <tr>
 * <td>eventLoop.workerThreads</td>
 * <td>int</td>
 * <td>0</td>
 * <td>Number of event loop threads doing network I/O. When 0, Netty uses twice the number of
 * available processors.</td>
 * </tr>
 * <tr>
 * <td>followRedirects</td>
 * <td>boolean</td>
 * <td>true</td>
 * <td>Whether to follow HTTP redirects (301, 302, 303, 307 and 308) of synchronous calls</td>
 * </tr>
 * <tr>
 * <td>hostnameVerification</td>
 * <td>boolean</td>
 * <td>true</td>
 * <td>Whether to check that the server certificate matches the host name (HTTPS endpoint
 * identification)</td>
 * </tr>
 * <tr>
 * <td>httpClientTransportMode</td>
 * <td>String</td>
 * <td>HTTP1_1</td>
 * <td>Indicate the HTTP client transport mode among the following options: "HTTP1_1", "HTTP2"
 * (HTTP/2 only: negotiated with ALPN over TLS, prior knowledge in cleartext, except through a
 * forward proxy where HTTP/1.1 is used), "DYNAMIC" (HTTP/2
 * when negotiated with ALPN over TLS, HTTP/1.1 otherwise), "HTTP3" (<b>experimental</b>: HTTP/3
 * over QUIC for HTTPS URIs without HTTP or SOCKS proxy, or through the HTTP proxy with
 * CONNECT-UDP when "proxyConnectUdp" is true, HTTP/1.1 otherwise; requires the optional {@code
 * io.netty:netty-codec-http3} dependency with its native QUIC library, and the {@link
 * org.restlet.engine.ssl.DefaultSslContextFactory}).</td>
 * </tr>
 * <tr>
 * <td>idleTimeout</td>
 * <td>long</td>
 * <td>30000</td>
 * <td>The max time in milliseconds a connection can be idle (that is, without traffic of bytes in
 * either direction). Also the max time to wait for a response.</td>
 * </tr>
 * <tr>
 * <td>maxConnectionsPerDestination</td>
 * <td>int</td>
 * <td>64</td>
 * <td>The max number of HTTP/1.1 connections to open to each destination</td>
 * </tr>
 * <tr>
 * <td>maxRedirects</td>
 * <td>int</td>
 * <td>8</td>
 * <td>The max number of HTTP redirects that are followed</td>
 * </tr>
 * <tr>
 * <td>maxResponseHeaderSize</td>
 * <td>int</td>
 * <td>8192</td>
 * <td>The max size in bytes of the response status line and headers.</td>
 * </tr>
 * <tr>
 * <td>nonProxyHosts</td>
 * <td>String</td>
 * <td>System property "http.nonProxyHosts" or "localhost|127.*|[::1]|0.0.0.0|[::0]"</td>
 * <td>The hosts to connect to directly, without HTTP or SOCKS proxy, separated by "|". A host name can start or
 * end with a "*" wildcard, e.g. "localhost|*.example.com|192.168.*", and is matched ignoring
 * case. As with the JDK, the loopback addresses are excluded by default, and an empty value
 * excludes no host.</td>
 * </tr>
 * <tr>
 * <td>proxyHost</td>
 * <td>String</td>
 * <td>System property "http.proxyHost" for HTTP requests, "https.proxyHost" for HTTPS
 * requests</td>
 * <td>The host name of the HTTP proxy, used for both HTTP and HTTPS requests when set.</td>
 * </tr>
 * <tr>
 * <td>proxyConnectUdp</td>
 * <td>boolean</td>
 * <td>false</td>
 * <td><b>Experimental</b>: in the "HTTP3" transport mode, whether to send the HTTPS requests that
 * go through the HTTP proxy over HTTP/3, in a CONNECT-UDP tunnel (MASQUE, RFC 9298) that the proxy
 * opens to the origin server. The proxy must accept HTTP/3 on its UDP port of the same number, and
 * advertise the extended CONNECT method and HTTP Datagrams in its settings. When it can't be
 * reached over HTTP/3, doesn't advertise them or refuses the tunnel, the requests use HTTP/1.1 in a
 * CONNECT tunnel over TCP, as when false; a refusal for lack of proxy credentials (407) is
 * returned as is. Such a fallback is remembered for 5 minutes, for the proxy, or for the origin
 * and the proxy credentials when only that origin was refused, before CONNECT-UDP is tried again.
 * The proxy credentials of the request are sent with the CONNECT-UDP request. As in direct HTTP/3,
 * the origin server must support HTTP/3: once the proxy opened the tunnel, a failure to connect to
 * the origin server fails the request.</td>
 * </tr>
 * <tr>
 * <td>proxyConnectUdpPath</td>
 * <td>String</td>
 * <td>/.well-known/masque/udp/{target_host}/{target_port}/</td>
 * <td>The path of the URI template of the CONNECT-UDP proxy, starting with "/" (the proxy is set
 * with "proxyHost" and "proxyPort"), which must use the "target_host" and
 * "target_port" variables (RFC 9298, section 2). This client only supports these two variables, in
 * "{var}", "{?var,...}" or "{&amp;var,...}" expressions, such as
 * "/masque{?target_host,target_port}". An invalid or unsupported template fails the start of the
 * client.</td>
 * </tr>
 * <tr>
 * <td>proxiedTargetPinning</td>
 * <td>String</td>
 * <td>tunnels</td>
 * <td>Which connections through a proxy are opened to the IP address of the origin server that the
 * address filter checked, rather than to its host name, when an address filter is set: "tunnels"
 * pins the CONNECT and CONNECT-UDP tunnels of the HTTP proxy (with the IP address in the request
 * target) and the SOCKS5 connections (with an IPv4 or IPv6 address instead of a domain name),
 * "all" also pins the requests sent to the forward proxy (with the IP address in their absolute
 * URI, and the host name kept in the "Host" header), and "none" pins nothing, leaving the host
 * name to the proxy, such as one allowing destinations by name. The forward proxy is not pinned by
 * default, as a proxy uses the host of an absolute URI for the "Host" header it forwards (RFC
 * 9112, section 3.2.2), which name-based virtual hosts of the origin server may not accept. The TLS
 * server name (SNI) and the certificate check keep the host name.</td>
 * </tr>
 * <tr>
 * <td>proxyPort</td>
 * <td>int</td>
 * <td>System property "http.proxyPort" for HTTP requests, "https.proxyPort" for HTTPS requests,
 * or "3128"</td>
 * <td>The port of the HTTP proxy.</td>
 * </tr>
 * <tr>
 * <td>requestBufferSize</td>
 * <td>int</td>
 * <td>8192</td>
 * <td>The size in bytes of the buffer used to write request entities</td>
 * </tr>
 * <tr>
 * <td>requestTimeout</td>
 * <td>long</td>
 * <td>0</td>
 * <td>The max time in milliseconds of a whole call, from the connection to the end of the
 * response entity, including the redirects followed, or 0 for no limit. Unlike the connect and
 * idle timeouts, it also bounds a response that keeps sending bytes slowly. When it elapses before
 * the response head, the call fails with a {@link Status#CONNECTOR_ERROR_COMMUNICATION} status
 * holding a {@link java.net.SocketTimeoutException}; after it, the connection is closed and
 * reading the rest of the response entity fails, as an asynchronous call is told with its
 * "onResponse" callback.</td>
 * </tr>
 * <tr>
 * <td>socksProxyHost</td>
 * <td>String</td>
 * <td>System property "socksProxyHost"</td>
 * <td>The host name of the SOCKS5 proxy, used for the requests without HTTP proxy. The SOCKS
 * proxy resolves the host names of the origin servers.</td>
 * </tr>
 * <tr>
 * <td>socksProxyPort</td>
 * <td>int</td>
 * <td>System property "socksProxyPort" or "1080"</td>
 * <td>The port of the SOCKS5 proxy.</td>
 * </tr>
 * <tr>
 * <td>socksProxyUsername</td>
 * <td>String</td>
 * <td>System property "java.net.socks.username"</td>
 * <td>The user name for the username/password authentication with the SOCKS5 proxy, if
 * required.</td>
 * </tr>
 * <tr>
 * <td>socksProxyPassword</td>
 * <td>String</td>
 * <td>System property "java.net.socks.password"</td>
 * <td>The password for the username/password authentication with the SOCKS5 proxy.</td>
 * </tr>
 * <tr>
 * <td>userAgentField</td>
 * <td>String</td>
 * <td>null</td>
 * <td>The "User-Agent" HTTP header string; when null, uses the Restlet default</td>
 * </tr>
 * <tr>
 * <td>sslContextFactory</td>
 * <td>String</td>
 * <td>org.restlet.engine.ssl.DefaultSslContextFactory</td>
 * <td>Let you specify a {@link org.restlet.engine.ssl.SslContextFactory} qualified class name as a
 * parameter, or an instance as an attribute for a more complete and flexible SSL context
 * setting</td>
 * </tr>
 * </table>
 *
 * @author Jerome Louvel
 */
public abstract class NettyClientHelper extends ClientHelper {

    /** The negotiated application protocol of a new connection. */
    private static final AttributeKey<Promise<String>> READY =
            AttributeKey.valueOf(NettyClientHelper.class, "ready");

    /** The hosts connected to directly by default, as with the JDK. */
    private static final String DEFAULT_NON_PROXY_HOSTS = "localhost|127.*|[::1]|0.0.0.0|[::0]";

    /** The pool owning a connection. */
    private static final AttributeKey<OriginPool> POOL =
            AttributeKey.valueOf(NettyClientHelper.class, "pool");

    /**
     * The checked IP address of the origin server that the requests sent on a forward proxy
     * connection target, instead of its host name (see the "proxiedTargetPinning" parameter).
     */
    static final AttributeKey<InetAddress> PINNED_TARGET =
            AttributeKey.valueOf(NettyClientHelper.class, "pinnedTarget");

    /**
     * The streams of an HTTP/2 connection, open or reserved, or -1 once it is retired to free its
     * permit.
     */
    private static final AttributeKey<AtomicInteger> STREAMS =
            AttributeKey.valueOf(NettyClientHelper.class, "streams");

    /** How often a call waiting for a connection permit looks for an idle connection to close. */
    private static final long PERMIT_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /** Supported transport modes. */
    protected enum TransportMode {
        HTTP1_1,
        HTTP2,
        HTTP3,
        DYNAMIC
    }

    /**
     * Connection pool of an origin. The tunnels opened with proxy credentials have a pool per
     * credentials, sharing the connection limit of the origin.
     */
    static final class OriginPool {

        /** The key of the pool. */
        final PoolKey key;

        /**
         * Indicates whether the pool is specific to proxy credentials or to a route, and dropped
         * once unused.
         */
        final boolean transientPool;

        final boolean secure;

        final String host;

        final int port;

        /** The transport route of the connections, or null for TCP and the proxies. */
        final NettyClientTransport.Route route;

        final Deque<Channel> idle = new ConcurrentLinkedDeque<>();

        /** The connection permits of the origin, shared by its pools. */
        final Semaphore permits;

        /** The number of connections of the pool, open or being opened. */
        final AtomicInteger connections = new AtomicInteger();

        /**
         * Serializes connection establishment when HTTP/2 may be negotiated, so that concurrent
         * first calls share a single HTTP/2 connection instead of opening one each.
         */
        final ReentrantLock connectLock = new ReentrantLock();

        volatile Channel http2;

        OriginPool(
                PoolKey key,
                boolean transientPool,
                boolean secure,
                String host,
                int port,
                NettyClientTransport.Route route,
                Semaphore permits) {
            this.key = key;
            this.transientPool = transientPool;
            this.secure = secure;
            this.host = host;
            this.port = port;
            this.route = route;
            this.permits = permits;
        }
    }

    /** Which connections through a proxy are pinned to the checked address of the origin server. */
    enum ProxiedTargetPinning {
        /** No connection: the proxy is given the host name. */
        NONE,

        /** The CONNECT, CONNECT-UDP and SOCKS5 tunnels. */
        TUNNELS,

        /** The tunnels and the requests sent to the forward proxy. */
        ALL;

        /**
         * Returns the value of a "proxiedTargetPinning" parameter.
         *
         * @param name The name: "none", "tunnels" or "all".
         * @return The value.
         * @throws IllegalArgumentException If the name is unknown.
         */
        static ProxiedTargetPinning of(String name) {
            for (ProxiedTargetPinning value : values()) {
                if (value.name().equalsIgnoreCase(name)) {
                    return value;
                }
            }
            throw new IllegalArgumentException(
                    "'"
                            + name
                            + "' is not a supported value of proxiedTargetPinning: tunnels, all,"
                            + " none");
        }
    }

    /** Resolves a host name to all its IP addresses. */
    @FunctionalInterface
    interface HostResolver {

        /**
         * Resolves a host name.
         *
         * @param host The host name, or an IP literal.
         * @return The IP addresses.
         * @throws UnknownHostException If the host name can't be resolved.
         */
        InetAddress[] resolveAll(String host) throws UnknownHostException;
    }

    /** The event loop group doing network I/O. */
    private volatile EventLoopGroup group;

    /** The address filter of the new connections, or null. */
    private volatile Predicate<InetSocketAddress> addressFilter;

    /** Which connections through a proxy are pinned to the checked address of the origin. */
    private volatile ProxiedTargetPinning proxiedTargetPinning = ProxiedTargetPinning.TUNNELS;

    /** Resolves the host names of the origin servers reached through a proxy, to check them. */
    private volatile HostResolver proxiedTargetResolver = InetAddress::getAllByName;

    /** All open connections. */
    private volatile ChannelGroup connections;

    /** The Netty SSL context, created on first use. */
    private volatile SslContext sslContext;

    /** The experimental HTTP/3 client, created on first use, or null. */
    private volatile Http3Support.Client http3Client;

    /** The QUIC connections, per origin, for the experimental HTTP/3 support. */
    private final Map<String, Channel> http3Connections = new ConcurrentHashMap<>();

    /** How long a CONNECT-UDP refusal is remembered, in nanoseconds. */
    private static final long CONNECT_UDP_REFUSAL_TTL = TimeUnit.MINUTES.toNanos(5);

    /**
     * The proxies ("host:port") that can't tunnel with CONNECT-UDP, and the origins they refused
     * per proxy credentials ("host:port host:port as identity"), whose requests go through the TCP
     * tunnel, with the {@link System#nanoTime()} when the refusal expires.
     */
    private final Map<String, Long> connectUdpRefused = new ConcurrentHashMap<>();

    /** The locks serializing the opening of the QUIC connections, per key of the connection. */
    private final Map<String, ReentrantLock> http3Locks = new ConcurrentHashMap<>();

    /** The connection pools, per origin, and per proxy credentials for tunnels. */
    private final Map<PoolKey, OriginPool> pools = new ConcurrentHashMap<>();

    /** The connection permits, per origin. */
    private final Map<String, Semaphore> permits = new ConcurrentHashMap<>();

    /**
     * Constructor.
     *
     * @param client The client to help.
     */
    protected NettyClientHelper(Client client) {
        super(client);
    }

    /**
     * Creates the exchange of a request.
     *
     * @param request The Restlet request.
     * @return The exchange.
     */
    NettyClientCall create(Request request) {
        return create(request, 0);
    }

    /**
     * Creates the exchange of a request.
     *
     * @param request The Restlet request.
     * @param deadline The {@link System#nanoTime()} by which the call must end, or 0 for none.
     * @return The exchange.
     */
    NettyClientCall create(Request request, long deadline) {
        Reference ref = ReferenceUtils.update(request.getResourceRef(), request);
        String scheme = ref.getSchemeProtocol() == null ? null : ref.getScheme();

        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Only HTTP or HTTPS resource URIs are allowed here");
        }

        boolean secure = "https".equalsIgnoreCase(scheme);
        // The route is chosen once per exchange: the request target, the proxy credentials and
        // the connection all follow from it.
        int port = ref.getHostPort();
        int defaultPort = secure ? 443 : 80;
        NettyClientTransport.Route route =
                getRoute(ref.getHostDomain(), (port == -1) ? defaultPort : port);
        boolean forwardProxy =
                (route == null) && !secure && (getProxy(false, ref.getHostDomain()) != null);
        String target = ReferenceUtils.format(request.getResourceRef(), forwardProxy, request);
        NettyClientCall result =
                new NettyClientCall(
                        this, request.getMethod().toString(), ref, target, secure, route);
        result.setDeadline(deadline);
        return result;
    }

    @Override
    public void handle(Request request, Response response) {
        // The deadline of the whole call, redirects included.
        long requestTimeout = getRequestTimeout();
        long deadline = 0;
        if (requestTimeout > 0) {
            // Never 0, which stands for no deadline.
            deadline = (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeout)) | 1L;
        }

        if (!isFollowRedirects() || request.isAsynchronous()) {
            try {
                handleOnce(request, response, deadline);
            } finally {
                request.getAttributes().remove(NettyClientCall.ASYNC_REQUEST_BODY_ATTRIBUTE);
            }
            return;
        }

        Request current = request;
        int redirects = 0;

        try {
            Request next = current;
            while (next != null) {
                current = next;
                handleOnce(current, response, deadline);
                next = (redirects < getMaxRedirects()) ? nextRedirect(current, response) : null;
                if (next != null) {
                    // The redirected exchange still belongs to the caller's logical request.
                    next.getDisconnectSignal().thenAccept(request::notifyDisconnect);
                    if (response.getEntity() != null) {
                        response.getEntity().release();
                    }
                    resetResponse(response, next);
                    redirects++;
                }
            }
        } finally {
            boolean entityReleasedByWriter =
                    Boolean.TRUE.equals(
                                    request.getAttributes()
                                            .remove(NettyClientCall.ASYNC_REQUEST_BODY_ATTRIBUTE))
                            && !response.getStatus().isRedirection();
            // A full-duplex HTTP/2 body writer releases the entity once it has finished writing.
            if (request.getEntity() != null && !entityReleasedByWriter) {
                request.getEntity().release();
            }
        }

        response.setRequest(request);
    }

    /**
     * Handles one exchange, without following redirects.
     *
     * @param request The Restlet request.
     * @param response The Restlet response.
     * @param deadline The {@link System#nanoTime()} by which the call must end, or 0 for none.
     */
    private void handleOnce(Request request, Response response, long deadline) {
        try {
            create(request, deadline).handle(request, response);
        } catch (RuntimeException e) {
            getLogger().log(Level.INFO, "Error while handling an HTTP client call", e);
            response.setStatus(Status.CONNECTOR_ERROR_INTERNAL, e);
        }
    }

    /**
     * Returns the request following a redirect response, or null if the response is not a redirect
     * that can be followed.
     */
    private static Request nextRedirect(Request current, Response response) {
        Status status = response.getStatus();
        Reference location = response.getLocationRef();
        if (!isRedirect(status) || location == null) {
            return null;
        }
        return newRedirectRequest(current, status, location);
    }

    private static boolean isRedirect(Status status) {
        return status.equals(Status.REDIRECTION_PERMANENT)
                || status.equals(Status.REDIRECTION_FOUND)
                || status.equals(Status.REDIRECTION_SEE_OTHER)
                || status.equals(Status.REDIRECTION_TEMPORARY)
                || status.getCode() == 308;
    }

    private static Request newRedirectRequest(Request current, Status status, Reference location) {
        Reference target =
                location.isRelative()
                        ? new Reference(current.getResourceRef(), location).getTargetRef()
                        : location;
        Request next = new Request(current);
        next.setResourceRef(target);

        boolean keepMethod = (status.getCode() == 307) || (status.getCode() == 308);
        boolean toGet =
                status.equals(Status.REDIRECTION_SEE_OTHER)
                        || (!keepMethod && Method.POST.equals(current.getMethod()));

        if (toGet) {
            if (!Method.HEAD.equals(current.getMethod())) {
                next.setMethod(Method.GET);
            }
            next.setEntity((Representation) null);
        } else if (current.getEntity() != null
                && (current.getEntity().isTransient() || !current.getEntity().isAvailable())) {
            // The entity was consumed by the first request and can't be sent again.
            return null;
        }

        // Never leak credentials to another origin.
        Reference from = current.getResourceRef();
        boolean sameOrigin =
                equalsIgnoreCase(from.getScheme(), target.getScheme())
                        && equalsIgnoreCase(from.getHostDomain(), target.getHostDomain())
                        && (from.getHostPort() == target.getHostPort());
        if (!sameOrigin) {
            next.setChallengeResponse(null);
            next.setProxyChallengeResponse(null);
        }

        next.setHostRef((Reference) null);
        return next;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return (a == null) ? (b == null) : a.equalsIgnoreCase(b);
    }

    private static void resetResponse(Response response, Request next) {
        response.setRequest(next);
        response.setEntity(null);
        response.setLocationRef((Reference) null);
        response.setAuthenticationInfo(null);
        response.setRetryAfter(null);
        response.getChallengeRequests().clear();
        response.getProxyChallengeRequests().clear();
        response.getCookieSettings().clear();
        response.getAllowedMethods().clear();
        response.getDimensions().clear();
    }

    // ------------------------------------------------------------------ connections

    /**
     * Acquires a channel ready to carry one exchange: an idle or new HTTP/1.1 connection, or a new
     * stream of an HTTP/2 connection.
     *
     * @param call The call that will use the channel.
     * @return The channel.
     * @throws IOException If no connection could be established.
     */
    Channel acquire(NettyClientCall call) throws IOException {
        // A routed origin is reached over its route's channel, never over QUIC.
        if (call.isConfidential()
                && call.getRoute() == null
                && getTransportMode() == TransportMode.HTTP3) {
            InetSocketAddress proxy = getProxy(true, call.getTargetHost());
            if (proxy == null && getSocksProxy(call.getTargetHost()) == null) {
                return acquireHttp3(call, null);
            }
            if (proxy != null && isProxyConnectUdp()) {
                Channel stream = acquireHttp3(call, proxy);
                if (stream != null) {
                    return stream;
                }
            }
        }

        Channel channel;
        do {
            // Null when the pool was dropped before it could connect: the next one is taken.
            channel = acquire(getPool(call), call);
        } while (channel == null);
        return channel;
    }

    /**
     * Acquires a channel of a pool: an idle or new HTTP/1.1 connection, or a new stream of its
     * HTTP/2 connection.
     *
     * @param pool The pool.
     * @param call The call that will use the channel.
     * @return The channel, or null if the pool was dropped before it could open a connection.
     * @throws IOException If no connection could be established.
     */
    private Channel acquire(OriginPool pool, NettyClientCall call) throws IOException {
        Channel channel = openPooledStream(pool.http2, call);
        if (channel != null) {
            return channel;
        }

        while ((channel = pool.idle.pollFirst()) != null) {
            if (channel.isActive()) {
                Channel reused = channel;
                getLogger().fine(() -> "Reusing the idle connection " + reused);
                bindHttp1(channel, call);
                return channel;
            }
            Channel inactive = channel;
            getLogger().fine(() -> "Discarding the inactive idle connection " + inactive);
        }

        if (getTransportMode() == TransportMode.HTTP1_1) {
            channel = connect(pool, call);
        } else {
            lock(pool.connectLock, call);
            try {
                channel = openPooledStream(pool.http2, call);
                if (channel != null) {
                    return channel;
                }
                channel = connect(pool, call);
                if (channel != null
                        && channel.pipeline().get(Http2MultiplexHandler.class) != null) {
                    channel.attr(STREAMS).set(new AtomicInteger(1));
                    pool.http2 = channel;
                    return openStream(channel, call);
                }
            } finally {
                pool.connectLock.unlock();
            }
        }

        if (channel != null) {
            bindHttp1(channel, call);
        }
        return channel;
    }

    /**
     * Opens a stream on a pooled HTTP/2 connection, if it is still usable.
     *
     * @param http2 The pooled HTTP/2 connection, possibly null.
     * @param call The call that will use the stream.
     * @return The stream, or null if the connection is gone, was retired, or closed while the
     *     stream was opened: a new connection must then be used.
     * @throws IOException If the stream could not be opened on a connection that is still active.
     */
    private Channel openPooledStream(Channel http2, NettyClientCall call) throws IOException {
        if (http2 == null || !http2.isActive() || !reserveStream(http2)) {
            return null;
        }

        try {
            return openStream(http2, call);
        } catch (IOException e) {
            if (http2.isActive()) {
                throw e;
            }
            getLogger().fine(() -> "The HTTP/2 connection closed while opening a stream: " + e);
            return null;
        }
    }

    /**
     * Reserves a stream on an HTTP/2 connection, unless it was retired to free its permit.
     *
     * @param parent The HTTP/2 connection.
     * @return True if reserved: the stream must then be opened, or the reservation released.
     */
    private static boolean reserveStream(Channel parent) {
        AtomicInteger streams = parent.attr(STREAMS).get();
        if (streams == null) {
            return false;
        }
        int count;
        do {
            count = streams.get();
            if (count < 0) {
                return false;
            }
        } while (!streams.compareAndSet(count, count + 1));
        return true;
    }

    /**
     * Releases a stream reserved on an HTTP/2 connection.
     *
     * @param parent The HTTP/2 connection.
     */
    private static void releaseStream(Channel parent) {
        AtomicInteger streams = parent.attr(STREAMS).get();
        if (streams != null) {
            streams.decrementAndGet();
        }
    }

    /**
     * Retires an HTTP/2 connection without streams, so that no stream is opened on it any more.
     *
     * @param parent The HTTP/2 connection.
     * @return True if retired: it can then be closed.
     */
    private static boolean retireIdle(Channel parent) {
        AtomicInteger streams = parent.attr(STREAMS).get();
        return (streams != null) && streams.compareAndSet(0, -1);
    }

    /**
     * Opens an HTTP/3 request stream, on the shared QUIC connection of the origin, direct or
     * through a CONNECT-UDP tunnel of the proxy.
     *
     * @param call The call that will use the stream.
     * @param proxy The unresolved address of the HTTP proxy to tunnel through, or null.
     * @return The request stream, or null if the proxy can't or won't tunnel to the origin: the
     *     call must then go through the TCP tunnel.
     * @throws IOException If no connection or stream could be established.
     */
    private Channel acquireHttp3(NettyClientCall call, InetSocketAddress proxy) throws IOException {
        Http3Support.Client client = getHttp3Client();
        String origin = call.getTargetHost() + ":" + call.getTargetPort();
        String proxyKey = (proxy == null) ? null : proxy.getHostString() + ":" + proxy.getPort();
        // Tunnels opened with different proxy credentials are not shared.
        String identity = String.valueOf(call.getTunnelProxyIdentity());
        String originKey = proxyKey + " " + origin + " as " + identity;
        String key = (proxyKey == null) ? origin : origin + " via " + proxyKey + " as " + identity;
        Channel connection = http3Connections.get(key);
        if (connection == null || !connection.isActive()) {
            // A refusal only prevents opening new tunnels: the open ones stay in use.
            if (isConnectUdpRefused(proxyKey, originKey)) {
                return null;
            }
            connection = openHttp3(client, call, proxy, proxyKey, originKey, key);
            if (connection == null) {
                return null;
            }
        }

        NettyClientHandler handler = new NettyClientHandler();
        handler.bind(call);
        call.setStreamKind(StreamKind.HTTP3);
        return client.openStream(
                connection,
                handler,
                new HttpContentDecompressor(false, 0),
                call.timeout(getConnectTimeout()));
    }

    /**
     * Returns the active QUIC connection of a key, opening it if needed. A connection being opened
     * only holds up the calls to the same destination. The lock of a key is forgotten when its
     * connection closes or fails to open, so that the locks don't pile up: a call that took a
     * forgotten lock tries again with the current one, so only one call opens a key at once.
     *
     * @param client The HTTP/3 client.
     * @param call The call.
     * @param proxy The unresolved address of the HTTP proxy to tunnel through, or null.
     * @param proxyKey The key of the proxy, or null.
     * @param originKey The key of the origin through the proxy, with the proxy credentials.
     * @param key The key of the connection.
     * @return The connection, or null if the proxy can't or won't tunnel to the origin.
     * @throws IOException If no connection could be established.
     */
    private Channel openHttp3(
            Http3Support.Client client,
            NettyClientCall call,
            InetSocketAddress proxy,
            String proxyKey,
            String originKey,
            String key)
            throws IOException {
        while (true) {
            ReentrantLock lock = http3Locks.computeIfAbsent(key, k -> new ReentrantLock());
            lock(lock, call);
            try {
                if (http3Locks.get(key) != lock) {
                    // Forgotten while this call waited for it.
                    continue;
                }
                try {
                    Channel connection = http3Connections.get(key);
                    if (connection != null && connection.isActive()) {
                        return connection;
                    }
                    if (isConnectUdpRefused(proxyKey, originKey)) {
                        // Refused while this call waited for the lock.
                        return null;
                    }
                    if (proxy == null) {
                        connection =
                                client.connect(
                                        call.getTargetHost(),
                                        call.getTargetPort(),
                                        call.timeout(getConnectTimeout()),
                                        addressFilter);
                    } else {
                        connection = connectThroughProxy(client, call, proxy, proxyKey, originKey);
                        if (connection == null) {
                            return null;
                        }
                    }
                    connections.add(connection);
                    http3Connections.put(key, connection);
                    final Channel opened = connection;
                    opened.closeFuture().addListener(f -> forgetHttp3(key, opened, lock));
                    return connection;
                } finally {
                    if (!http3Connections.containsKey(key)) {
                        http3Locks.remove(key, lock);
                    }
                }
            } finally {
                lock.unlock();
                // The connection may have closed while this call held the lock.
                forgetHttp3Lock(key, lock);
            }
        }
    }

    /**
     * Forgets a closed QUIC connection, and the lock of its key unless a call holds it to open
     * another connection, which then forgets it if that fails.
     *
     * @param key The key of the connection.
     * @param connection The closed connection.
     * @param lock The lock of the key.
     */
    private void forgetHttp3(String key, Channel connection, ReentrantLock lock) {
        if (http3Connections.remove(key, connection)) {
            forgetHttp3Lock(key, lock);
        }
    }

    /**
     * Forgets the lock of a key without connection, unless a call holds it: that call forgets it
     * once done.
     *
     * @param key The key of the connection.
     * @param lock The lock of the key.
     */
    private void forgetHttp3Lock(String key, ReentrantLock lock) {
        if (!http3Connections.containsKey(key) && lock.tryLock()) {
            try {
                if (!http3Connections.containsKey(key)) {
                    http3Locks.remove(key, lock);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Indicates whether a proxy can't tunnel to an origin with CONNECT-UDP, as found earlier.
     *
     * @param proxyKey The key of the proxy, or null without proxy.
     * @param originKey The key of the origin through the proxy, with the proxy credentials.
     * @return True if the proxy can't tunnel to the origin.
     */
    private boolean isConnectUdpRefused(String proxyKey, String originKey) {
        return proxyKey != null
                && (isConnectUdpRefused(proxyKey) || isConnectUdpRefused(originKey));
    }

    /**
     * Indicates whether a CONNECT-UDP refusal is remembered and not expired, forgetting it once
     * expired.
     *
     * @param key The key of the refusal.
     * @return True if the refusal is remembered and not expired.
     */
    private boolean isConnectUdpRefused(String key) {
        Long expiry = connectUdpRefused.get(key);
        if (expiry == null) {
            return false;
        }
        if (System.nanoTime() - expiry < 0) {
            return true;
        }
        connectUdpRefused.remove(key, expiry);
        return false;
    }

    /**
     * Remembers a CONNECT-UDP refusal for {@link #CONNECT_UDP_REFUSAL_TTL}.
     *
     * @param key The key of the refusal.
     * @return True if the refusal was not remembered yet.
     */
    private boolean refuseConnectUdp(String key) {
        boolean known = isConnectUdpRefused(key);
        long now = System.nanoTime();
        // Forgets the expired refusals, so that they don't pile up.
        connectUdpRefused.values().removeIf(expiry -> now - expiry >= 0);
        connectUdpRefused.put(key, now + CONNECT_UDP_REFUSAL_TTL);
        return !known;
    }

    /**
     * Opens a QUIC connection to the origin of a call through a CONNECT-UDP tunnel of the proxy.
     *
     * @param client The HTTP/3 client.
     * @param call The call.
     * @param proxy The unresolved address of the HTTP proxy.
     * @param proxyKey The key of the proxy.
     * @param originKey The key of the origin through the proxy, with the proxy credentials.
     * @return The QUIC connection, or null if the proxy can't or won't tunnel to the origin.
     * @throws IOException If the tunnel or the connection through it fails.
     */
    private Channel connectThroughProxy(
            Http3Support.Client client,
            NettyClientCall call,
            InetSocketAddress proxy,
            String proxyKey,
            String originKey)
            throws IOException {
        // The proxy connects to the origin server: its address is checked here, and given to the
        // proxy instead of its host name when pinned. The QUIC handshake keeps the host name.
        InetAddress checked = checkProxiedTarget(call.getTargetHost(), call.getTargetPort());
        String tunnelHost =
                ((checked != null) && isPinned(true))
                        ? NetUtil.toAddressString(checked)
                        : call.getTargetHost();
        try {
            return client.connect(
                    new Http3ConnectUdp.Target(
                            proxy.getHostString(),
                            proxy.getPort(),
                            Http3ConnectUdp.expand(
                                    getProxyConnectUdpPath(), tunnelHost, call.getTargetPort()),
                            call.getTargetHost(),
                            call.getTargetPort(),
                            call.getTunnelProxyAuthorization()),
                    call.timeout(getConnectTimeout()));
        } catch (Http3ConnectUdp.RefusedException e) {
            // Remembered for a while, so that the next requests go through the TCP tunnel at once.
            if (e.isProxyWide()) {
                if (refuseConnectUdp(proxyKey)) {
                    getLogger()
                            .info(
                                    "HTTP/3 is not used through the proxy "
                                            + proxyKey
                                            + ", the requests sent through it use HTTP/1.1 over"
                                            + " TCP for the next 5 minutes: "
                                            + e.getMessage());
                }
            } else if (refuseConnectUdp(originKey)) {
                getLogger()
                        .fine(
                                () ->
                                        "Using HTTP/1.1 over TCP through the proxy to "
                                                + call.getTargetHost()
                                                + ":"
                                                + call.getTargetPort()
                                                + ": "
                                                + e.getMessage());
            }
            return null;
        }
    }

    private Http3Support.Client getHttp3Client() throws IOException {
        Http3Support.Client result = this.http3Client;
        if (result == null) {
            synchronized (this) {
                result = this.http3Client;
                if (result == null) {
                    try {
                        result =
                                Http3Support.Client.create(
                                        group,
                                        SslUtils.getSslContextFactory(this),
                                        isHostnameVerification(),
                                        getIdleTimeout());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException(
                                "Interrupted while creating the HTTP/3 client");
                    } catch (GeneralSecurityException e) {
                        throw new IOException("Unable to create the HTTP/3 client", e);
                    }
                    this.http3Client = result;
                }
            }
        }
        return result;
    }

    /**
     * Releases a channel after an exchange.
     *
     * @param channel The channel.
     * @param reusable True if the connection can carry another exchange.
     */
    void release(Channel channel, boolean reusable) {
        if (channel.attr(POOL).get() == null) {
            // A stream of a multiplexed connection (HTTP/2 or HTTP/3).
            channel.close();
            return;
        }

        NettyClientHandler handler = channel.pipeline().get(NettyClientHandler.class);
        if (handler != null) {
            handler.unbind();
        }

        OriginPool pool = channel.attr(POOL).get();
        if (reusable && channel.isActive() && pool != null && group != null) {
            getLogger().fine(() -> "Returning the connection " + channel + " to the pool");
            pool.idle.offerFirst(channel);
        } else {
            getLogger().fine(() -> "Closing the connection " + channel + ", reusable=" + reusable);
            channel.close();
        }
    }

    private void bindHttp1(Channel channel, NettyClientCall call) throws IOException {
        NettyClientHandler handler = channel.pipeline().get(NettyClientHandler.class);
        if (handler == null) {
            throw new IOException("Connection not ready");
        }
        handler.bind(call);
    }

    /**
     * Opens a stream reserved on an HTTP/2 connection. The reservation is released when the stream
     * closes, or at once if it can't be opened.
     */
    private Channel openStream(Channel parent, NettyClientCall call) throws IOException {
        Channel stream;
        try {
            stream = openReservedStream(parent, call);
        } catch (IOException | RuntimeException e) {
            releaseStream(parent);
            throw e;
        }
        stream.closeFuture().addListener(f -> releaseStream(parent));
        return stream;
    }

    private Channel openReservedStream(Channel parent, NettyClientCall call) throws IOException {
        final NettyClientHandler handler = new NettyClientHandler();
        handler.bind(call);
        call.setStreamKind(StreamKind.HTTP2);
        Future<Http2StreamChannel> future =
                new Http2StreamChannelBootstrap(parent)
                        .option(ChannelOption.AUTO_READ, false)
                        // A failed request write, such as to a stream the server reset after its
                        // whole response, must not close the stream at once: that would drop the
                        // response frames still waiting to be read. The call closes the stream
                        // when it fails, and Netty once a reset stream is read to its end.
                        .option(ChannelOption.AUTO_CLOSE, false)
                        .handler(
                                new ChannelInitializer<Channel>() {
                                    @Override
                                    protected void initChannel(Channel stream) {
                                        ChannelPipeline p = stream.pipeline();
                                        p.addLast(new Http2StreamFrameToHttpObjectCodec(false));
                                        p.addLast(new HttpContentDecompressor(false, 0));
                                        p.addLast(Writability.HANDLER);
                                        p.addLast(handler);
                                    }
                                })
                        .open();
        return NettyFutures.await(
                future, call.timeout(getConnectTimeout()), "Unable to open an HTTP/2 stream");
    }

    private Channel connect(final OriginPool pool, final NettyClientCall call) throws IOException {
        final String proxyAuthorization = call.getTunnelProxyAuthorization();
        long timeout = call.timeout(getConnectTimeout());
        if (!reserveConnection(pool)) {
            return null;
        }
        try {
            if (!acquirePermit(pool, timeout)) {
                releaseConnection(pool, false);
                throw new ConnectException(
                        "Too many connections to " + pool.host + ":" + pool.port);
            }
        } catch (InterruptedException _) {
            releaseConnection(pool, false);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for a connection");
        }

        boolean acquired = true;
        try {
            // What the wait for a permit left of the deadline.
            timeout = call.timeout(getConnectTimeout());
            final SslContext ssl = pool.secure ? getSslContext() : null;
            // A transport route (e.g. an overlay network) replaces TCP and the proxies.
            final NettyClientTransport.Route route = pool.route;
            final InetSocketAddress proxy =
                    (route == null) ? resolve(getProxy(pool.secure, pool.host)) : null;
            final InetSocketAddress socksProxy =
                    (route == null && proxy == null) ? resolve(getSocksProxy(pool.host)) : null;
            InetAddress pinned = null;
            if ((proxy != null) || (socksProxy != null)) {
                // The proxy connects to the origin server: its address is checked here, and given
                // to the proxy instead of its host name when pinned.
                InetAddress checked = checkProxiedTarget(pool.host, pool.port);
                boolean tunnel = (socksProxy != null) || pool.secure;
                if (isPinned(tunnel)) {
                    pinned = checked;
                }
            }

            Bootstrap bootstrap =
                    new Bootstrap()
                            .group(group)
                            .option(ChannelOption.AUTO_READ, false)
                            .option(
                                    ChannelOption.CONNECT_TIMEOUT_MILLIS,
                                    (int) Math.min(Integer.MAX_VALUE, timeout))
                            .handler(
                                    new ChannelInitializer<Channel>() {
                                        @Override
                                        protected void initChannel(Channel ch) {
                                            initConnection(
                                                    ch,
                                                    pool,
                                                    ssl,
                                                    proxy,
                                                    proxyAuthorization,
                                                    socksProxy);
                                        }
                                    });

            SocketAddress remote =
                    configureTransport(bootstrap, pool, route, proxy, socksProxy, pinned);

            ChannelFuture connectFuture = bootstrap.connect(remote);
            Channel channel =
                    NettyFutures.await(
                            connectFuture,
                            timeout,
                            "Unable to connect to " + pool.host + ":" + pool.port);
            connections.add(channel);
            channel.closeFuture()
                    .addListener(
                            f -> {
                                releaseConnection(pool, true);
                                getLogger().fine(() -> "Closed the connection " + channel);
                            });
            acquired = false;

            Promise<String> ready = channel.attr(READY).get();
            try {
                NettyFutures.await(
                        ready,
                        call.timeout(getConnectTimeout()),
                        "Unable to establish the connection");
            } catch (IOException e) {
                channel.close();
                throw e;
            }
            getLogger().fine(() -> "Opened the connection " + channel);
            return channel;
        } finally {
            if (acquired) {
                releaseConnection(pool, true);
            }
        }
    }

    /**
     * Sets the transport of a connection on its bootstrap: the route's channel and resolver, or NIO
     * over TCP. Returns the address to connect to.
     *
     * @param bootstrap The bootstrap of the connection.
     * @param pool The pool of the origin.
     * @param route The transport route of the origin, or null for TCP.
     * @param proxy The HTTP proxy, or null.
     * @param socksProxy The SOCKS proxy, or null.
     * @param pinned The checked IP address of the origin server to give to the proxy instead of its
     *     host name, or null.
     * @return The address to connect to.
     */
    private SocketAddress configureTransport(
            Bootstrap bootstrap,
            OriginPool pool,
            NettyClientTransport.Route route,
            InetSocketAddress proxy,
            InetSocketAddress socksProxy,
            InetAddress pinned) {
        Predicate<InetSocketAddress> filter = addressFilter;
        if (route != null) {
            // The route's resolver maps the host name, never the system DNS. The names it leaves
            // unresolved, such as overlay network services, have no IP address to check.
            AddressResolverGroup<?> resolver =
                    (filter == null)
                            ? route.resolver()
                            : FilteringResolverGroup.wrap(route.resolver(), filter, true);
            bootstrap.channelFactory(route.channelFactory()).resolver(resolver);
            return InetSocketAddress.createUnresolved(pool.host, pool.port);
        }

        bootstrap.channel(NioSocketChannel.class).option(ChannelOption.TCP_NODELAY, true);
        SocketAddress bindAddress = getBindAddress();
        if (bindAddress != null) {
            bootstrap.localAddress(bindAddress);
        }

        if ((proxy != null && pool.secure) || (socksProxy != null)) {
            // Tunnel with CONNECT or SOCKS: the proxy handler sends the destination to the proxy,
            // the checked IP address when pinned, otherwise the host name for the proxy to resolve.
            bootstrap.resolver(NoopAddressResolverGroup.INSTANCE);
            return (pinned == null)
                    ? InetSocketAddress.createUnresolved(pool.host, pool.port)
                    : new InetSocketAddress(pinned, pool.port);
        }

        if (proxy != null) {
            // Forward proxy: absolute request URIs are sent to the proxy, with the checked IP
            // address when pinned.
            if (pinned != null) {
                bootstrap.attr(PINNED_TARGET, pinned);
            }
            return proxy;
        }

        if (filter != null) {
            // The address is checked once resolved, and connected to as checked.
            bootstrap.resolver(
                    FilteringResolverGroup.wrap(
                            DefaultAddressResolverGroup.INSTANCE, filter, false));
        }
        return InetSocketAddress.createUnresolved(pool.host, pool.port);
    }

    /**
     * Returns the connection pool of a call. Tunnels opened with different proxy credentials are
     * kept apart, and so are the routed connections from the TCP ones, and per route.
     *
     * @param call The call.
     * @return The pool.
     */
    private OriginPool getPool(NettyClientCall call) {
        NettyClientTransport.Route route = call.getRoute();
        String origin =
                (call.isConfidential() ? "https://" : "http://")
                        + call.getTargetHost()
                        + ":"
                        + call.getTargetPort();
        String proxyIdentity = call.getTunnelProxyIdentity();
        return pools.computeIfAbsent(
                new PoolKey(origin, proxyIdentity, route),
                k ->
                        new OriginPool(
                                k,
                                (proxyIdentity != null) || (route != null),
                                call.isConfidential(),
                                call.getTargetHost(),
                                call.getTargetPort(),
                                route,
                                getPermits(origin)));
    }

    /**
     * Returns the connection permits of an origin, shared by its pools.
     *
     * @param origin The origin.
     * @return The connection permits.
     */
    private Semaphore getPermits(String origin) {
        return permits.computeIfAbsent(
                origin, o -> new Semaphore(Math.max(1, getMaxConnectionsPerDestination())));
    }

    /**
     * Acquires a connection permit of the origin of a pool. When they are all taken, an idle
     * connection of another pool of the origin (opened with other proxy credentials, or over
     * another route) is closed to free one: an HTTP/1.1 one, or an HTTP/2 one without streams.
     *
     * @param pool The pool.
     * @param timeout The max time to wait, in milliseconds.
     * @return True if a permit was acquired.
     * @throws InterruptedException If interrupted while waiting.
     */
    private boolean acquirePermit(OriginPool pool, long timeout) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        boolean closed = false;
        while (!pool.permits.tryAcquire()) {
            // A connection becomes idle once its exchange or its last stream ends: until one is
            // closed, look again while waiting.
            closed = closed || closeIdleOfOtherPool(pool);
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            long wait = closed ? left : Math.min(left, PERMIT_POLL_NANOS);
            if (pool.permits.tryAcquire(wait, TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
        return true;
    }

    /**
     * Closes an idle connection of another pool of the origin of a pool.
     *
     * @param pool The pool.
     * @return True if a connection was closed.
     */
    private boolean closeIdleOfOtherPool(OriginPool pool) {
        for (OriginPool other : pools.values()) {
            if ((other != pool) && (other.permits == pool.permits) && closeIdle(other)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Closes an idle connection of a pool, to free its permit: an HTTP/1.1 one not carrying an
     * exchange, or its HTTP/2 one without streams.
     *
     * @param pool The pool.
     * @return True if a connection was closed.
     */
    private static boolean closeIdle(OriginPool pool) {
        Channel idle = pool.idle.pollLast();
        if (idle == null) {
            Channel http2 = pool.http2;
            idle = (http2 != null && retireIdle(http2)) ? http2 : null;
        }
        if (idle == null) {
            return false;
        }
        idle.close();
        return true;
    }

    /**
     * Returns the transport route to an origin, from the {@link NettyClientTransport} set in the
     * {@value NettyClientTransport#ATTRIBUTE} attribute of the client context, or null to connect
     * over TCP.
     *
     * @param host The host name of the origin.
     * @param port The port of the origin.
     * @return The route, or null.
     */
    private NettyClientTransport.Route getRoute(String host, int port) {
        Object transport =
                (getContext() == null)
                        ? null
                        : getContext().getAttributes().get(NettyClientTransport.ATTRIBUTE);
        return (transport instanceof NettyClientTransport t) ? t.route(host, port) : null;
    }

    /**
     * The key of the connection pool of an origin. Equal routes (same channel factory and resolver)
     * share a pool, distinct ones never do.
     *
     * @param origin The origin.
     * @param proxyIdentity The identity of the tunnel proxy credentials, or null.
     * @param route The transport route, or null.
     */
    record PoolKey(String origin, String proxyIdentity, NettyClientTransport.Route route) {}

    /**
     * Releases a connection of a pool, closed or not opened. A pool specific to proxy credentials
     * or to a route is dropped once it has no connection left, so that such pools do not
     * accumulate, for example when a transport returns a new route over time. A call holding it
     * meanwhile still works, its connection is simply not reused by the next calls.
     *
     * @param pool The pool.
     * @param permit True if the connection held a permit.
     */
    private void releaseConnection(OriginPool pool, boolean permit) {
        if (permit) {
            pool.permits.release();
        }
        if (!pool.transientPool) {
            pool.connections.decrementAndGet();
            return;
        }
        // Under the lock of the key, so that no connection is reserved meanwhile.
        pools.compute(
                pool.key,
                (k, current) ->
                        ((pool.connections.decrementAndGet() == 0) && (current == pool))
                                ? null
                                : current);
    }

    /**
     * Counts a connection about to be opened in a pool, unless the pool was dropped: a connection
     * of a dropped pool could not be reused nor have its permit reclaimed.
     *
     * @param pool The pool.
     * @return True if counted, false if the pool was dropped.
     */
    private boolean reserveConnection(OriginPool pool) {
        if (!pool.transientPool) {
            pool.connections.incrementAndGet();
            return true;
        }
        // Under the lock of the key, so that the pool isn't dropped meanwhile.
        boolean[] reserved = {false};
        pools.computeIfPresent(
                pool.key,
                (k, current) -> {
                    if (current == pool) {
                        pool.connections.incrementAndGet();
                        reserved[0] = true;
                    }
                    return current;
                });
        return reserved[0];
    }

    private void initConnection(
            Channel ch,
            OriginPool pool,
            SslContext ssl,
            InetSocketAddress proxy,
            String proxyAuthorization,
            InetSocketAddress socksProxy) {
        final Promise<String> ready = ch.eventLoop().newPromise();
        ch.attr(READY).set(ready);
        ch.attr(POOL).set(pool);
        ch.closeFuture()
                .addListener(f -> ready.tryFailure(new IOException("Connection closed by peer")));

        ChannelPipeline p = ch.pipeline();
        long idleTimeout = getIdleTimeout();
        if (idleTimeout > 0) {
            p.addLast("idle", new IdleStateHandler(0, 0, idleTimeout, TimeUnit.MILLISECONDS));
        }
        p.addLast("writability", Writability.HANDLER);

        ProxyHandler proxyHandler;
        if (socksProxy != null) {
            proxyHandler =
                    new Socks5ProxyHandler(
                            socksProxy, getSocksProxyUsername(), getSocksProxyPassword());
        } else if ((proxy != null) && pool.secure) {
            HttpHeaders connectHeaders = new DefaultHttpHeaders();
            if (proxyAuthorization != null) {
                connectHeaders.set(HttpHeaderNames.PROXY_AUTHORIZATION, proxyAuthorization);
            }
            proxyHandler = new HttpProxyHandler(proxy, connectHeaders);
        } else {
            initProtocols(ch, pool, ssl, ready, proxy != null);
            return;
        }

        proxyHandler.setConnectTimeoutMillis(getConnectTimeout());
        p.addLast("proxy", proxyHandler);
        p.addLast(
                "proxy-failure",
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                        // Already reported with the ready promise.
                        if (!(cause instanceof ProxyConnectException)) {
                            ctx.fireExceptionCaught(cause);
                        }
                    }
                });
        // The protocol handlers are only added once the tunnel is established, so that a refusal of
        // the proxy (e.g. a 407 response) is reported as is, not as a TLS handshake failure.
        proxyHandler
                .connectFuture()
                .addListener(
                        f -> {
                            if (f.isSuccess()) {
                                initProtocols(ch, pool, ssl, ready, false);
                            } else {
                                ready.tryFailure(f.cause());
                            }
                        });
    }

    /**
     * Adds the TLS and HTTP handlers of a connection, directly connected or tunneled.
     *
     * @param ch The connection channel.
     * @param pool The connection pool of the origin.
     * @param ssl The SSL context, or null for a cleartext connection.
     * @param ready The promise completed with the negotiated protocol.
     * @param forwardProxy True for a cleartext connection to a forward proxy.
     */
    private void initProtocols(
            Channel ch,
            OriginPool pool,
            SslContext ssl,
            Promise<String> ready,
            boolean forwardProxy) {
        ChannelPipeline p = ch.pipeline();
        final TransportMode mode = getTransportMode();
        if (ssl != null) {
            SSLEngine engine = ssl.newEngine(ch.alloc(), peerHost(pool.host), pool.port);
            if (isHostnameVerification()) {
                SSLParameters parameters = engine.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                engine.setSSLParameters(parameters);
            }
            SslHandler sslHandler = new SslHandler(engine);
            sslHandler.setHandshakeTimeoutMillis(getConnectTimeout());
            // The SSL handler closes the channel before the handler below hears of the failure: the
            // cause must be reported first, or the close would hide it.
            sslHandler
                    .handshakeFuture()
                    .addListener(
                            f -> {
                                if (!f.isSuccess()) {
                                    ready.tryFailure(handshakeCause(f.cause()));
                                }
                            });
            p.addLast("ssl", sslHandler);
            p.addLast(
                    "alpn",
                    new ApplicationProtocolNegotiationHandler(ApplicationProtocolNames.HTTP_1_1) {
                        @Override
                        protected void configurePipeline(
                                ChannelHandlerContext ctx, String protocol) {
                            if (ApplicationProtocolNames.HTTP_2.equals(protocol)
                                    && (mode == TransportMode.HTTP2
                                            || mode == TransportMode.DYNAMIC)) {
                                addHttp2Handlers(ctx.pipeline());
                            } else if (mode == TransportMode.HTTP2) {
                                ready.tryFailure(
                                        new IOException("The server doesn't support HTTP/2"));
                                ctx.close();
                                return;
                            } else {
                                addHttp1Handlers(ctx.pipeline());
                            }
                            ready.trySuccess(protocol);
                        }

                        @Override
                        protected void handshakeFailure(
                                ChannelHandlerContext ctx, Throwable cause) {
                            ready.tryFailure(cause);
                            ctx.close();
                        }
                    });
        } else if (mode == TransportMode.HTTP2 && !forwardProxy) {
            addHttp2Handlers(p);
            ready.trySuccess(ApplicationProtocolNames.HTTP_2);
        } else {
            if (mode == TransportMode.HTTP2) {
                // HTTP proxies generally don't accept HTTP/2 with prior knowledge.
                getLogger()
                        .fine(
                                "Using HTTP/1.1 through the forward proxy to "
                                        + pool.host
                                        + ":"
                                        + pool.port);
            }
            addHttp1Handlers(p);
            ready.trySuccess(ApplicationProtocolNames.HTTP_1_1);
        }
    }

    /**
     * Returns the failure of a TLS handshake to report. The message of a {@link
     * NotSslRecordException} is all the bytes received, in hex: it is replaced.
     *
     * @param cause The failure of the handshake.
     * @return The failure to report.
     */
    private static Throwable handshakeCause(Throwable cause) {
        return (cause instanceof NotSslRecordException)
                ? new SSLException("Not a TLS record: is the server using plain HTTP on this port?")
                : cause;
    }

    private void addHttp1Handlers(ChannelPipeline p) {
        p.addLast("http-codec", new HttpClientCodec(4096, getMaxResponseHeaderSize(), 8192));
        p.addLast("http-decompressor", new HttpContentDecompressor(false, 0));
        p.addLast("restlet", new NettyClientHandler());
    }

    private void addHttp2Handlers(ChannelPipeline p) {
        p.addLast("h2-frame-codec", Http2FrameCodecBuilder.forClient().build());
        p.addLast(
                "h2-multiplex",
                new Http2MultiplexHandler(
                        new ChannelInboundHandlerAdapter() {
                            @Override
                            public boolean isSharable() {
                                return true;
                            }
                        }));
        // Reads are not driven by a call on the parent connection.
        p.channel().config().setAutoRead(true);
    }

    private SslContext getSslContext() throws IOException {
        SslContext result = this.sslContext;
        if (result == null) {
            synchronized (this) {
                result = this.sslContext;
                if (result == null) {
                    try {
                        ApplicationProtocolConfig alpn =
                                switch (getTransportMode()) {
                                    // HTTP/3 doesn't use TCP: its fallback is HTTP/1.1.
                                    case HTTP1_1, HTTP3 -> ApplicationProtocolConfig.DISABLED;
                                    case HTTP2 -> alpn(ApplicationProtocolNames.HTTP_2);
                                    case DYNAMIC ->
                                            alpn(
                                                    ApplicationProtocolNames.HTTP_2,
                                                    ApplicationProtocolNames.HTTP_1_1);
                                };
                        result =
                                NettySsl.newContext(
                                        SslUtils.getSslContextFactory(this).createSslContext(),
                                        true,
                                        alpn,
                                        ClientAuth.NONE);
                        this.sslContext = result;
                    } catch (Exception e) {
                        throw new IOException("Unable to create the SSL context", e);
                    }
                }
            }
        }
        return result;
    }

    private static ApplicationProtocolConfig alpn(String... protocols) {
        return NettySsl.alpn(List.of(protocols));
    }

    @Override
    public synchronized void start() throws Exception {
        if (getTransportMode() == TransportMode.HTTP3) {
            Http3Availability.ensureAvailable();
            getLogger().warning("HTTP/3 support is experimental");
            if (isProxyConnectUdp()) {
                // An invalid URI template is a configuration error, refused at once (RFC 9298).
                Http3ConnectUdp.expand(getProxyConnectUdpPath(), "example.org", 443);
            }
            boolean httpsProxy = getHttpsProxyHost() != null;
            if ((httpsProxy && !isProxyConnectUdp())
                    || (!httpsProxy && getSocksProxyHost() != null)) {
                // Proxying QUIC requires CONNECT-UDP (RFC 9298) through an HTTP proxy.
                getLogger()
                        .info(
                                "HTTP/3 is not used through proxies unless \"proxyConnectUdp\" is"
                                        + " true with an HTTP proxy: the HTTPS requests sent"
                                        + " through a proxy use HTTP/1.1 over TCP");
            }
        }
        addressFilter = findAddressFilter();
        proxiedTargetPinning = ProxiedTargetPinning.of(getProxiedTargetPinning());
        super.start();
        group =
                new MultiThreadIoEventLoopGroup(
                        Math.max(0, getEventLoopWorkerThreads()), NioIoHandler.newFactory());
        connections = new DefaultChannelGroup("restlet-client", GlobalEventExecutor.INSTANCE);
        getLogger().info("Starting the Netty " + getProtocols() + " client");
    }

    @Override
    public synchronized void stop() throws Exception {
        getLogger().info("Stopping the Netty " + getProtocols() + " client");
        EventLoopGroup g = group;
        group = null;
        if (connections != null) {
            connections.forEach(c -> c.attr(NettyClientHandler.CLIENT_STOPPED).set(Boolean.TRUE));
            connections.close().awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
        Http3Support.Client h3 = http3Client;
        http3Client = null;
        if (h3 != null) {
            // After the QUIC connections, whose closing goes through these UDP channels.
            h3.close(5000);
        }
        pools.clear();
        permits.clear();
        http3Connections.clear();
        connectUdpRefused.clear();
        http3Locks.clear();
        if (g != null) {
            g.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
        sslContext = null;
        super.stop();
    }

    /**
     * Returns the address filter of the client: the {@value AddressFilters#ATTRIBUTE} context
     * attribute, otherwise the built-in filter named by the "addressFilter" parameter.
     *
     * @return The address filter, or null.
     * @throws IllegalArgumentException If the attribute is not a predicate, or the parameter names
     *     an unknown filter.
     */
    @SuppressWarnings("unchecked")
    private Predicate<InetSocketAddress> findAddressFilter() {
        Object attribute =
                (getContext() == null)
                        ? null
                        : getContext().getAttributes().get(AddressFilters.ATTRIBUTE);
        if (attribute instanceof Predicate<?> predicate) {
            return (Predicate<InetSocketAddress>) predicate;
        } else if (attribute != null) {
            throw new IllegalArgumentException(
                    "The "
                            + AddressFilters.ATTRIBUTE
                            + " attribute must be a Predicate<InetSocketAddress>");
        }
        return AddressFilters.valueOf(
                getHelpedParameters().getFirstValue(AddressFilters.PARAMETER, null));
    }

    /**
     * Returns the address filter checking the resolved address of each new connection, set when the
     * connector starts.
     *
     * @return The address filter, or null.
     */
    public Predicate<InetSocketAddress> getAddressFilter() {
        return addressFilter;
    }

    /**
     * Returns the "proxiedTargetPinning" parameter: "tunnels" (default), "all" or "none".
     *
     * @return Which connections through a proxy are pinned to the checked address of the origin
     *     server.
     */
    public String getProxiedTargetPinning() {
        return getHelpedParameters().getFirstValue("proxiedTargetPinning", "tunnels");
    }

    /**
     * Indicates whether a connection through a proxy is pinned to the checked address of the origin
     * server.
     *
     * @param tunnel True for a CONNECT, CONNECT-UDP or SOCKS tunnel, false for a forward proxy.
     * @return True if it is pinned.
     */
    private boolean isPinned(boolean tunnel) {
        ProxiedTargetPinning pinning = proxiedTargetPinning;
        return (pinning == ProxiedTargetPinning.ALL)
                || (tunnel && (pinning == ProxiedTargetPinning.TUNNELS));
    }

    /**
     * Sets the resolver of the host names of the origin servers reached through a proxy, for tests.
     *
     * @param resolver The resolver.
     */
    void setProxiedTargetResolver(HostResolver resolver) {
        this.proxiedTargetResolver = resolver;
    }

    /**
     * Checks the addresses of an origin server that a proxy will connect to: they are resolved
     * here, and must all pass the address filter.
     *
     * @param host The host name of the origin server.
     * @param port The port of the origin server.
     * @return The first address checked, without host name, so that a proxy given it doesn't
     *     resolve the name again, or null without address filter.
     * @throws AddressRefusedException If an address is refused.
     * @throws ConnectException If the host name can't be resolved.
     */
    private InetAddress checkProxiedTarget(String host, int port) throws ConnectException {
        Predicate<InetSocketAddress> filter = addressFilter;
        if (filter == null) {
            return null;
        }

        InetAddress[] addresses;
        try {
            addresses = proxiedTargetResolver.resolveAll(peerHost(host));
        } catch (UnknownHostException e) {
            ConnectException ce =
                    new ConnectException(
                            "Unable to resolve "
                                    + host
                                    + " to check it against the address filter");
            ce.initCause(e);
            throw ce;
        }

        if ((addresses == null) || (addresses.length == 0)) {
            throw new ConnectException(
                    "Unable to resolve " + host + " to check it against the address filter");
        }

        for (InetAddress address : addresses) {
            InetSocketAddress socketAddress = new InetSocketAddress(address, port);
            if (!AddressFilters.test(filter, socketAddress)) {
                throw new AddressRefusedException(host, socketAddress);
            }
        }
        return withoutHostName(addresses[0]);
    }

    /**
     * Returns an IP address without its host name, so that it is formatted as an IP literal.
     *
     * @param address The address.
     * @return The same IP address, without host name.
     */
    static InetAddress withoutHostName(InetAddress address) {
        try {
            return ((address instanceof Inet6Address ipv6) && (ipv6.getScopeId() != 0))
                    ? Inet6Address.getByAddress(null, ipv6.getAddress(), ipv6.getScopeId())
                    : InetAddress.getByAddress(address.getAddress());
        } catch (UnknownHostException e) {
            // Not possible with the bytes of an address.
            throw new IllegalStateException(e);
        }
    }

    /**
     * Replaces the host of an absolute request target with an IP address, keeping its user info,
     * port, path and query.
     *
     * @param target The absolute request target.
     * @param address The IP address.
     * @return The request target with the IP address.
     */
    static String pinTarget(String target, InetAddress address) {
        int start = target.indexOf("://");
        if (start < 0) {
            return target;
        }
        start += 3;
        int end = start;
        while ((end < target.length()) && ("/?#".indexOf(target.charAt(end)) < 0)) {
            end++;
        }
        String authority = target.substring(start, end);
        int at = authority.lastIndexOf('@');
        String hostPort = authority.substring(at + 1);
        int close = hostPort.startsWith("[") ? hostPort.indexOf(']') : -1;
        int colon = hostPort.indexOf(':', Math.max(close, 0));
        String port = (colon < 0) ? "" : hostPort.substring(colon);
        String literal = NetUtil.toAddressString(address);
        if (address instanceof Inet6Address) {
            literal = "[" + literal + "]";
        }
        return target.substring(0, start)
                + authority.substring(0, at + 1)
                + literal
                + port
                + target.substring(end);
    }

    /**
     * Takes a lock serializing the opening of connections, waiting no longer than the deadline of a
     * call, if it has one.
     *
     * @param lock The lock.
     * @param call The call.
     * @throws IOException If the deadline passed or the wait was interrupted.
     */
    private static void lock(ReentrantLock lock, NettyClientCall call) throws IOException {
        if (!call.hasDeadline()) {
            lock.lock();
            return;
        }

        try {
            if (!lock.tryLock(call.timeout(0), TimeUnit.MILLISECONDS)) {
                throw call.newDeadlineException();
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for a connection");
        }
    }

    /**
     * Schedules a task on the event loop group.
     *
     * @param task The task.
     * @param delayNanos The delay, in nanoseconds.
     * @return The scheduled task, or null if the connector is stopped.
     */
    ScheduledFuture<?> schedule(Runnable task, long delayNanos) {
        EventLoopGroup g = group;
        return (g == null) ? null : g.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
    }

    /**
     * Logs a failure.
     *
     * @param message The message.
     * @param e The failure.
     */
    void logFailure(String message, Throwable e) {
        getLogger().log(Level.FINE, message, e);
    }

    // ------------------------------------------------------------------ parameters

    /**
     * Returns the host given to a TLS engine: an IPv6 literal without its brackets, so that the
     * certificate is checked against it as an IP address.
     *
     * @param host The host of the origin server, an IPv6 literal being bracketed.
     * @return The host of the TLS peer.
     */
    static String peerHost(String host) {
        return (host.startsWith("[") && host.endsWith("]"))
                ? host.substring(1, host.length() - 1)
                : host;
    }

    /**
     * Returns the transport mode, validating the "httpClientTransportMode" parameter.
     *
     * @return The transport mode.
     */
    protected TransportMode getTransportMode() {
        String name = getHttpClientTransportMode();
        try {
            return TransportMode.valueOf(name);
        } catch (IllegalArgumentException | NullPointerException _) {
            throw new IllegalArgumentException(
                    String.format(
                            "'%s' is not one of the supported values: %s",
                            name, java.util.Arrays.toString(TransportMode.values())));
        }
    }

    /**
     * The address to bind socket channels to. Default to null.
     *
     * @return The bind address or null.
     */
    public SocketAddress getBindAddress() {
        final String bindAddress = getHelpedParameters().getFirstValue("bindAddress", null);
        final String bindPort = getHelpedParameters().getFirstValue("bindPort", null);

        if ((bindAddress != null) && (bindPort != null)) {
            return new InetSocketAddress(bindAddress, Integer.parseInt(bindPort));
        } else {
            return null;
        }
    }

    /**
     * The max time in milliseconds a connection can take to connect to destinations. Defaults to
     * 15_000.
     *
     * @return The connect timeout.
     */
    public long getConnectTimeout() {
        return Long.parseLong(getHelpedParameters().getFirstValue("connectTimeout", "15000"));
    }

    /**
     * Number of event loop threads doing network I/O. Defaults to 0, letting Netty decide.
     *
     * @return Number of event loop threads.
     */
    public int getEventLoopWorkerThreads() {
        return Integer.parseInt(
                getHelpedParameters().getFirstValue("eventLoop.workerThreads", "0"));
    }

    /**
     * Returns the event loop group doing network I/O, so that other Netty channels can share it.
     * The group belongs to this connector: it is created on start and shut down on stop, closing
     * the channels registered with it. Callers must not shut it down.
     *
     * <p>This is an engine extension point, meant for Restlet extensions.
     *
     * @return The event loop group, or null if the connector is not started.
     */
    @SuppressWarnings("exports")
    public EventLoopGroup getEventLoopGroup() {
        return group;
    }

    /**
     * Returns the HTTP client transport mode among the following options: "HTTP1_1", "HTTP2",
     * "HTTP3" (experimental) and "DYNAMIC". Default to "HTTP1_1".
     *
     * @return The HTTP client transport mode.
     */
    public String getHttpClientTransportMode() {
        return getHelpedParameters()
                .getFirstValue("httpClientTransportMode", TransportMode.HTTP1_1.name());
    }

    /**
     * The max time in milliseconds a connection can be idle (that is, without traffic of bytes in
     * either direction). Defaults to 30_000.
     *
     * @return The idle timeout.
     */
    public long getIdleTimeout() {
        return Long.parseLong(getHelpedParameters().getFirstValue("idleTimeout", "30000"));
    }

    /**
     * The max number of HTTP/1.1 connections to open to each destination. Defaults to 64.
     *
     * @return The maximum connections per destination.
     */
    public int getMaxConnectionsPerDestination() {
        return Integer.parseInt(
                getHelpedParameters().getFirstValue("maxConnectionsPerDestination", "64"));
    }

    /**
     * The max number of HTTP redirects that are followed. Defaults to 8.
     *
     * @return The maximum redirects.
     */
    public int getMaxRedirects() {
        return Integer.parseInt(getHelpedParameters().getFirstValue("maxRedirects", "8"));
    }

    /**
     * Returns the max size in bytes of the response status line and headers. Defaults to 8192.
     *
     * @return The max size in bytes of the response headers.
     */
    public int getMaxResponseHeaderSize() {
        return Integer.parseInt(
                getHelpedParameters().getFirstValue("maxResponseHeaderSize", "8192"));
    }

    /**
     * Returns the HTTP proxy to send a request to, or null to connect directly to the origin
     * server.
     *
     * @param secure True for an HTTPS request, false for an HTTP request.
     * @param targetHost The host name of the origin server.
     * @return The unresolved address of the HTTP proxy, or null.
     */
    InetSocketAddress getProxy(boolean secure, String targetHost) {
        String host = secure ? getHttpsProxyHost() : getProxyHost();
        return ((host == null) || isNonProxyHost(targetHost))
                ? null
                : InetSocketAddress.createUnresolved(
                        host, secure ? getHttpsProxyPort() : getProxyPort());
    }

    /**
     * Returns the SOCKS5 proxy to connect to an origin server through, or null to connect directly.
     * An HTTP proxy, if any for the request, takes precedence.
     *
     * @param targetHost The host name of the origin server.
     * @return The unresolved address of the SOCKS5 proxy, or null.
     */
    InetSocketAddress getSocksProxy(String targetHost) {
        String host = getSocksProxyHost();
        return ((host == null) || host.isEmpty() || isNonProxyHost(targetHost))
                ? null
                : InetSocketAddress.createUnresolved(host, getSocksProxyPort());
    }

    /**
     * Returns the host name of the SOCKS5 proxy, if specified: the "socksProxyHost" parameter, or
     * the "socksProxyHost" system property.
     *
     * @return The host name of the SOCKS5 proxy, if specified.
     */
    public String getSocksProxyHost() {
        return getHelpedParameters()
                .getFirstValue("socksProxyHost", System.getProperty("socksProxyHost"));
    }

    /**
     * Returns the port of the SOCKS5 proxy: the "socksProxyPort" parameter, or the "socksProxyPort"
     * system property, 1080 otherwise.
     *
     * @return The port of the SOCKS5 proxy.
     */
    public int getSocksProxyPort() {
        return Integer.parseInt(
                getHelpedParameters()
                        .getFirstValue(
                                "socksProxyPort", System.getProperty("socksProxyPort", "1080")));
    }

    /**
     * Returns the user name for the authentication with the SOCKS5 proxy, if specified: the
     * "socksProxyUsername" parameter, or the "java.net.socks.username" system property.
     *
     * @return The user name, or null.
     */
    public String getSocksProxyUsername() {
        return getHelpedParameters()
                .getFirstValue("socksProxyUsername", System.getProperty("java.net.socks.username"));
    }

    /**
     * Returns the password for the authentication with the SOCKS5 proxy, if specified: the
     * "socksProxyPassword" parameter, or the "java.net.socks.password" system property.
     *
     * @return The password, or null.
     */
    public String getSocksProxyPassword() {
        return getHelpedParameters()
                .getFirstValue("socksProxyPassword", System.getProperty("java.net.socks.password"));
    }

    /** Resolves the host name of a proxy address, if any. */
    private static InetSocketAddress resolve(InetSocketAddress address) {
        return (address == null)
                ? null
                : new InetSocketAddress(address.getHostString(), address.getPort());
    }

    /**
     * Returns the hosts to connect to directly, without proxy, separated by "|": the
     * "nonProxyHosts" parameter, or the "http.nonProxyHosts" system property, the loopback
     * addresses otherwise.
     *
     * @return The hosts to connect to directly, possibly empty.
     */
    public String getNonProxyHosts() {
        return getHelpedParameters()
                .getFirstValue(
                        "nonProxyHosts",
                        System.getProperty("http.nonProxyHosts", DEFAULT_NON_PROXY_HOSTS));
    }

    /**
     * Indicates whether a host must be connected to directly, without proxy.
     *
     * @param host The host name.
     * @return True if the host matches one of the {@link #getNonProxyHosts()} patterns.
     */
    boolean isNonProxyHost(String host) {
        String patterns = getNonProxyHosts();
        if ((patterns == null) || (host == null)) {
            return false;
        }

        String name = host.toLowerCase(Locale.ROOT);
        for (String pattern : patterns.split("\\|")) {
            if (matchesHost(pattern.trim().toLowerCase(Locale.ROOT), name)) {
                return true;
            }
        }
        return false;
    }

    /** Matches a host name against a pattern with an optional leading or trailing wildcard. */
    private static boolean matchesHost(String pattern, String host) {
        if (pattern.isEmpty()) {
            return false;
        } else if ("*".equals(pattern)) {
            return true;
        }
        boolean leading = pattern.startsWith("*");
        boolean trailing = pattern.endsWith("*");
        String core = pattern.substring(leading ? 1 : 0, pattern.length() - (trailing ? 1 : 0));
        if (leading && trailing) {
            return host.contains(core);
        } else if (leading) {
            return host.endsWith(core);
        } else if (trailing) {
            return host.startsWith(core);
        }
        return host.equals(core);
    }

    /**
     * Returns the host name of the HTTP proxy for HTTPS requests, if specified: the "proxyHost"
     * parameter, or the "https.proxyHost" system property.
     *
     * @return the host name of the HTTP proxy for HTTPS requests, if specified.
     */
    public String getHttpsProxyHost() {
        return getHelpedParameters()
                .getFirstValue("proxyHost", System.getProperty("https.proxyHost"));
    }

    /**
     * Returns the port of the HTTP proxy for HTTPS requests: the "proxyPort" parameter, or the
     * "https.proxyPort" system property, 3128 otherwise.
     *
     * @return the port of the HTTP proxy for HTTPS requests.
     */
    public int getHttpsProxyPort() {
        return Integer.parseInt(
                getHelpedParameters()
                        .getFirstValue("proxyPort", System.getProperty("https.proxyPort", "3128")));
    }

    /**
     * Returns the host name of the HTTP proxy for HTTP requests, if specified: the "proxyHost"
     * parameter, or the "http.proxyHost" system property.
     *
     * @return the host name of the HTTP proxy, if specified.
     */
    public String getProxyHost() {
        return getHelpedParameters()
                .getFirstValue("proxyHost", System.getProperty("http.proxyHost"));
    }

    /**
     * Returns the port of the HTTP proxy for HTTP requests: the "proxyPort" parameter, or the
     * "http.proxyPort" system property, 3128 otherwise.
     *
     * @return the port of the HTTP proxy.
     */
    public int getProxyPort() {
        return Integer.parseInt(
                getHelpedParameters()
                        .getFirstValue("proxyPort", System.getProperty("http.proxyPort", "3128")));
    }

    /**
     * The size in bytes of the buffer used to write request entities. Defaults to 8192.
     *
     * @return The request buffer size.
     */
    public int getRequestBufferSize() {
        return Integer.parseInt(getHelpedParameters().getFirstValue("requestBufferSize", "8192"));
    }

    /**
     * The max time in milliseconds of a whole call, from the connection to the end of the response
     * entity, including the redirects followed. Defaults to 0, for no limit.
     *
     * @return The request timeout.
     */
    public long getRequestTimeout() {
        return Long.parseLong(getHelpedParameters().getFirstValue("requestTimeout", "0"));
    }

    /**
     * The "User-Agent" HTTP header string. When null, uses the Restlet default. Default to null.
     *
     * @return The user agent field or null.
     */
    public String getUserAgentField() {
        return getHelpedParameters().getFirstValue("userAgentField", null);
    }

    /**
     * Whether to follow HTTP redirects. Defaults to true.
     *
     * @return Whether to follow redirects.
     */
    public boolean isFollowRedirects() {
        return Boolean.parseBoolean(getHelpedParameters().getFirstValue("followRedirects", "true"));
    }

    /**
     * Indicates whether, in the "HTTP3" transport mode, the HTTPS requests that go through the HTTP
     * proxy are sent over HTTP/3 in a CONNECT-UDP tunnel (RFC 9298): the "proxyConnectUdp"
     * parameter. Defaults to false (experimental).
     *
     * @return Whether to tunnel HTTP/3 through the proxy with CONNECT-UDP.
     */
    public boolean isProxyConnectUdp() {
        return Boolean.parseBoolean(
                getHelpedParameters().getFirstValue("proxyConnectUdp", "false"));
    }

    /**
     * Returns the path of the URI template of the CONNECT-UDP proxy: the "proxyConnectUdpPath"
     * parameter, "/.well-known/masque/udp/{target_host}/{target_port}/" by default.
     *
     * @return The path of the URI template.
     */
    public String getProxyConnectUdpPath() {
        return getHelpedParameters()
                .getFirstValue("proxyConnectUdpPath", Http3ConnectUdp.DEFAULT_PATH);
    }

    /**
     * Whether to check that the server certificate matches the host name. Defaults to true.
     *
     * @return Whether to verify host names.
     */
    public boolean isHostnameVerification() {
        return Boolean.parseBoolean(
                getHelpedParameters().getFirstValue("hostnameVerification", "true"));
    }
}
