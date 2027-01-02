Changes log
===========

- 3.0 Milestone 5 (month-day-2026)
    - Breaking changes
        - `ByteArrayRepresentation` now reports the number of wrapped bytes as its size, unless an
          expected size is given, where it reported an unknown size (-1). The Netty client then
          sends such a request body with a `Content-Length` header instead of
          `Transfer-Encoding: chunked` (#1882).
        - The lookups by name of a `Series<Header>`, in particular `Message.getHeaders()`, now
          ignore the case of the names by default, as HTTP requires: `getFirstValue("Content-Type")`
          finds a header received as `content-type` (HTTP/2 sends lower-case names), `set`,
          `removeAll` and `removeFirst` act on the header whatever its case, and `getNames()` and
          `getValuesMap()` list a name once. The new `CaseInsensitiveNamedValue` interface, which
          `Header` implements, tells a `Series` so; the series of other entries, such as `Form`,
          keep comparing the names exactly, and the lookups with an explicit `ignoreCase` argument
          keep their meaning. New constructor `Series(Class, boolean ignoreCase)` (#1261).
        - A header set through `Message.getHeaders()` now takes precedence over the one that the
          Restlet API writes for the same name, whatever the name (`Authorization`, `Accept`,
          `Cache-Control`...), where it was ignored with a warning; the replacement is logged at
          FINE. A `User-Agent` set that way also wins over the `userAgentField` parameter of the
          Netty client. The connector remains in charge of what its transport requires, such as
          the length of the body (#1198).
        - The credentials cookie of `CookieAuthenticator` is now encrypted with
          `AES/GCM/NoPadding`, which detects any alteration of it, instead of `AES`, which did not
          (#1844). Each cookie has its own key, derived from the secret key of the application,
          which must have at least 16 bytes. Cookies of the former format are rejected, unless
          `setEncryptAlgorithm("AES")` selects the former algorithm.
        - An MCP client in the experimental `McpProtocol.AUTO` mode now fails to start with a legacy
          server that refuses `server/discover` with a `4xx` other than `400`, `404`, `405`, `406`
          or `415`, such as a `403` from a gateway allowing known methods only, where it fell back
          to the `initialize` handshake. Select `McpProtocol.VERSION` for such a server, which also
          reaches its earlier revisions (#1900, #1898).
        - The era-neutral methods of `McpClientAdapter` (`listTools`, `callTool`, `listResources`,
          `listResourceTemplates`, `readResource`, `listPrompts` and `getPrompt`) now fail the same
          way with a legacy server as with a modern one: a JSON-RPC error is thrown as the SDK's
          `io.modelcontextprotocol.modern.McpException`, with the same code, message and data,
          instead of the legacy `io.modelcontextprotocol.spec.McpError`, and a request for a
          capability the server didn't declare fails with the `-32601` method not found error a
          `2026-07-28` server answers with, instead of an `IllegalStateException`. The error codes
          remain each revision's own, such as `-32002` for a legacy resource not found (#1907).
        - The MCP client now sends a request once more when it found that a legacy server's session,
          kept through `setLegacySessions` or resumed through `setLegacyResumedHandshake`, expired:
          the server never processed it, and the client sends it on the session its new
          `initialize` opens, so that the caller sees no failure. A call is sent once more at most,
          and only when its own request got the expiry answer, as each of several concurrent calls
          may, or was not sent yet when another one did (#1966): the other calls in flight on the
          expired session still fail.
          `setLegacyRetryOnExpiry(false)` makes that request fail, as it did before (#1945).
    - Bugs fixed
        - The comparison of secrets by `SecretVerifier.compare()`, used by `LocalVerifier`,
          `MapVerifier`, `MemoryRealm`, `DigestVerifier` and the Amazon S3 verifier, stopped at the
          first difference, so its duration depended on the expected secret (CWE-208). It now
          depends only on the length of the received one. The HTTP Digest authentication also checks
          the response digest and the server nonce this way.
        - With the identity check of `LogService` enabled, the IDENT query is now sent to the peer of
          the connection, where it was sent to the upstream address, which the `X-Forwarded-For`
          header gives when `useForwardedForHeader` is set: a request could then make the server
          resolve a name and connect to the IDENT port of an address of its choice (#1888).
        - The MCP client could refuse a call to a legacy server made right after the previous one
          when `maxConcurrentCalls` left no other slot: the call now frees its slot before it hands
          over its answer, as it does with a modern server (#1905).
        - When a legacy server expired its session while `maxConcurrentCalls` left no other slot,
          the MCP client failed the `initialize` handshake it starts again at once, logging an
          error, and initialized again only on the next call: the request that hit the expiry now
          frees its slot first (#1924).
        - The same happened when the expiry was found by the MCP client's reply to a request a
          legacy server sent during a call: the reply now fails that call, whose answer can no
          longer come, and frees that call's slot first (#1934).
        - The same happened when the expiry was found by a notification of the MCP client, such
          as a roots change, while its calls held every slot: every call on the expired session,
          whose answer can no longer come, now fails and frees its slot first (#1939).
        - The MCP client now answers a legacy server's `ping` with an empty result, where it
          refused it as not found, as the 2025-11-25 revision requires. It keeps the
          `elicitationId` of a legacy server's URL elicitation, which it dropped: the handler finds
          it in the request's `_meta` under `McpClientAdapter.LEGACY_ELICITATION_ID`, and the new
          `setLegacyElicitationComplete` gets the id of each `notifications/elicitation/complete`;
          a URL elicitation without one is refused with invalid params. A legacy sampling request
          offering `tools` or a `toolChoice`, whose tools it dropped, is now refused with invalid
          params, as the client declares no `sampling.tools`. Once elicitation is declared, an
          elicitation of a mode not declared is refused with invalid params too, where it was
          refused as not found (#1926).
        - The Netty server could make a client lose the response to an HTTP/1.1 request whose body
          was still arriving when the server closed the connection, such as an error answered
          without reading a chunked body: the client got a connection reset instead of the
          response. The server now shuts down its output and discards the rest of the request for
          at most 2 seconds and 1 MiB before closing the connection, as Apache httpd and Jetty do.
          This also fixes the flaky `EventStreamTestCase.serverRejectsEventStreams` test of the
          Smithy extension (#1882).
        - `Request.getOriginalRef()` now honours the `X-Forwarded-Proto` and `X-Forwarded-Port`
          headers whatever the case of their names (for example `x-forwarded-proto`, as sent over
          HTTP/2), as the other headers already are (#1261).
        - `DefaultSslContextFactory` now keeps the order of the enabled cipher suites and protocols,
          given by the `enabledCipherSuites` and `enabledProtocols` parameters or the setters, minus
          the unsupported and disabled ones and the repeated ones: they were passed to the SSL
          sockets and engines in a random order, so a server preferring its own order did not
          prefer the first suites of the list. Without an enabled list, the default order of the
          suites and protocols is kept (#1910).
        - `DefaultSslContextFactory` with only disabled cipher suites or protocols, given by the
          `disabledCipherSuites` and `disabledProtocols` parameters or the setters, enabled all the
          other supported ones on the SSL sockets and engines, including those that the JVM leaves
          disabled by default: disabling a single suite to harden a server made every other
          supported suite and protocol, such as TLSv1.1, TLSv1 or SSLv3, negotiable, unless
          `jdk.tls.disabledAlgorithms` excluded it. Without an enabled list, the disabled ones are
          now removed from the suites and protocols enabled by default, in their order: for an SSL
          engine, those that it enables when it is created, which are those of the server mode for a
          JDK engine. The Netty client, which switches such engines to client mode, now takes its
          lists from the default parameters of the context, which come from a client socket. A
          subclass overriding `getSelectedCipherSuites` or `getSelectedSslProtocols` receives those
          default ones in that case. With an enabled list, the selection is unchanged (#1948).
        - The WebSocket client ignored the cipher suites and protocols of a Restlet SSL context,
          enabled or disabled, and used those of Netty: a disabled TLSv1.2 stayed enabled. With a
          Restlet context, it now uses the default parameters of the context, which come from a
          client socket: the JVM client defaults, minus the disabled ones, when the context has no
          enabled list. The JVM enables more cipher suites by default than Netty, so such a client
          now offers more of them, even without any list (#1948).
        - `Request.getOriginalRef()` no longer fails with a `NumberFormatException` on an
          `X-Forwarded-Port` header that holds a list, such as `443,80` sent by chained proxies, or
          a value that is not a port number. The first entry of the list is used, as for
          `X-Forwarded-Proto` (`https,http`), which was taken whole as the scheme. An empty or
          invalid first entry leaves the port or the scheme of the request unchanged. Issue #1385.
        - A `Directory` negotiating content served an arbitrary variant of an incomplete name, such
          as `test.txt` with the files `test.fr.txt` and `test.es.txt`, whatever the preferences of
          the client, when the default language of the `MetadataService` matched one of them or was
          not set: the FILE client answered the name with the first file found with the same base
          name and compatible metadata. When several files match such a name, the FILE client now
          lets the `Directory` negotiate among them
          (`EntityClientHelper.ATTRIBUTE_CALLER_NEGOTIATES` request attribute). A direct FILE
          request, a `Directory` without negotiation and a name with a single matching file keep the
          former lookup. When it lists the variants, the `Directory` now also keeps a base name with
          a dot whole, such as `report.2024` for `report.2024.fr.pdf`, where it cut it at the first
          dot and found no variant: a `DELETE` of a file such as `jquery.min.js` in a modifiable
          `Directory`, answered 404, now deletes it. Issue #908.
        - The `Warning` header, obsoleted by RFC 9111 (section 5.5), is now deprecated in the API
          (`Warning`, `Message.getWarnings()` and `setWarnings()`, `WarningReader`, `WarningWriter`,
          the `Status.INFO_*` warn codes): it is still read and written. Its reader now accepts a list
          of warnings, reads a missing warn-agent as `-`, and ignores a non-numeric warn-code instead
          of throwing a `NumberFormatException` (#1184).
        - `CookieAuthenticator` let the credentials cookie take precedence over the login form: with
          a cookie that could not be read, logging in with a right password was answered 401, and
          with the cookie of another user, that user stayed logged in and the password of the form
          was not checked. The form now wins on a login request, and an unreadable cookie no longer
          erases the credentials of the request (#1840).
        - The experimental Netty HTTP/3 server left a request stream open when it answered before
          reading the whole request body, for example when the call stopped reading it: the stream
          kept one of the 100 streams that a client may open on a connection, so a connection that
          served 100 such requests could open no more. The server now asks the client to stop
          sending the rest of the body (`STOP_SENDING` with `H3_NO_ERROR`, RFC 9114, section
          4.1.2) once the response is complete, as it resets such an HTTP/2 stream (#1824).
        - The Netty HTTP/2 server leaked the request body frames that arrived after a
          call stopped reading its body and before the call ended, such as the frame that ends a
          gRPC client stream: the stream channel waits for its queued frames to be read before it
          closes, so neither was ever released. The server now reads and releases the rest of the
          body once the call ends (#1824).
        - The Netty HTTP/1.1 server stopped reading a keep-alive connection when it answered an
          upgrade request, such as one carrying the `Upgrade: h2c` header that Java's `HttpClient`
          sends on each request of a cleartext connection, before its body was fully received, for
          example with a 401 or 403 status. The next request on that connection was then never
          read, and the client got no response until the connector idle timeout closed the
          connection (#1782).
        - The Netty server logged a failed TLS handshake at `WARNING` with a stack trace, and, for
          a plain HTTP request sent to an HTTPS port, wrote the first bytes of the request in hex
          into the log, `Authorization` and API key headers included (#1809). A TLS failure is now
          a client error, logged at `FINE` like an `IOException`, and the bytes of a record that is
          not TLS are never logged, including before the protocol negotiation of an HTTP/2 server
          completes (#1816).
        - The Netty HTTPS client reported a failed TLS handshake, for example with a server whose
          certificate is not trusted, as `Connection closed by peer`, without its cause. The
          throwable of the response's status now has the `SSLException` of the handshake among its
          causes, and `McpWebhookSender` reports such a failure as `tls_error` instead of
          `connection_refused` (#1973).
        - `WebSocketClient` put all the bytes received in hex in its exception message when a "wss"
          URI reached a server that does not use TLS. The message now tells the likely cause
          (#1980).
        - An MCP server answers a 2025-11-25-style `initialize` that offers a protocol version it
          does not serve, such as `2025-06-18`, with `protocolVersion: 2025-11-25`, as the version
          negotiation of the specification requires, where it refused it with `-32600` (HTTP
          400) (#1813).
        - An MCP server whose resource subscriptions are turned off with
          `McpServerAdapter.setResourceSubscriptions(false)` advertised `"subscribe": false` in
          `capabilities.resources` of `server/discover`, where its documentation says the field is
          left out. It is now left out (#1806).
        - The SLF4J extension logged a `java.util.logging` message with parameters, such as
          `logger.log(Level.FINE, "Value {0}", value)`, with its `{0}` placeholders left as written,
          because SLF4J only fills in `{}` placeholders. `Slf4jLogger` now formats such a message
          with `MessageFormat`, as `java.util.logging.Formatter` does, before it reaches SLF4J. A
          message without a `{0}`-style placeholder is passed to SLF4J with its parameters, as
          before. A `LogRecord` with both parameters and a throwable no longer loses its parameters
          (#1822).
        - An MCP client in `McpProtocol.AUTO` mode took any `4xx` without a JSON-RPC response, or
          with a JSON-RPC error other than a modern one, answering its `server/discover` probe for
          a legacy server, and remembered that era for the endpoint until the JVM stopped once
          the `initialize` fallback got through: a dual-era server refusing the probe with a `401`,
          `403`, `407` or `429` for a moment (a rate-limit window, credentials refreshed between
          the two requests) stayed on the legacy era, without the features of 2026-07-28. Only a
          `400`, `404`, `405`, `406` or `415`, as a server answers a method or a message shape it
          does not know, now marks a legacy server. Another `4xx` now fails the start with its
          status and remembers no era, so the next start probes again. Answering the first request
          of a remembered era, such a status now fails the start without a probe, and forgets the
          era, so the next start probes. The same holds when the probe is answered with an event
          stream, whose `5xx` or refusing `4xx` with a JSON-RPC error no longer marks a legacy
          server either (#1900).
        - An MCP client set to `McpProtocol.VERSION`, the default of `McpClientAdapter`, failed to
          start with a legacy server speaking an earlier revision only, such as `2025-06-18`,
          `2025-03-26` or `2024-11-05`: its `initialize` offered `2025-11-25` and refused any
          other answer, so such a server could only be reached in `McpProtocol.AUTO` mode, through
          a `server/discover` probe. It now accepts any of `McpProtocol.LEGACY_VERSIONS` that the
          server answers with, as the version negotiation of MCP specifies, without a probe, and
          `getNegotiatedVersion()` tells which one. Over HTTP, the client speaks the Streamable HTTP
          transport only: a `2024-11-05` server on the HTTP+SSE transport of that revision is still
          not reached. JSON-RPC batches, which a `2025-03-26` server may send, are not read. A
          caller that needs exactly `2025-11-25` checks `getNegotiatedVersion()` after `start()`
          (#1898).
        - `ChallengeAuthenticator` ignored the `Verifier.RESULT_UNSUPPORTED` result: the client got
          an empty response with a 200 (OK) status, though the protected resource was not called. It
          now refuses the credentials as invalid ones, with a new challenge or a 403 (Forbidden)
          status, and does the same with any unexpected result. A status that the verifier set
          itself before returning such a result was kept; it is now replaced, as for the other
          results (#1974).
    - Enhancements
        - `McpClientAdapter.listResources()`, `listResourceTemplates()` and `listPrompts()` list
          in both eras, on the modern types, like `listTools()`: a caller no longer needs the
          modern era's SDK client, which the adapter doesn't have when the server is legacy
          (#1899).
        - `McpServerAdapter.getEvents()` (experimental) serves the MCP Events extension
          (`io.modelcontextprotocol/events`, SEP-3415), advertised in `server/discover`: the
          `events/list`, `events/poll`, `events/stream`, `events/subscribe` and
          `events/unsubscribe` methods, with the `Mcp-Name` check, the `Mcp-Param-*` check of the
          arguments an event type annotates with `x-mcp-header`, opaque cursors and the error
          codes of the extension (#1876). Event types (`McpEventType`) can be added, replaced and
          removed at run time, announced by `notifications/events/list_changed` when
          `setListChanged(true)`. Events come from the default in-memory `McpEventBuffer`, fed by
          `emit`, or from the application's `McpEventSource`, which says what changed since a
          cursor and which `signal` wakes. An `events/stream` reads its source only as fast as the
          client takes its notifications, and drops nothing: it has its own worker pool and quota
          (`setMaxStreams`), apart from the request limit and `subscriptions/listen`. Webhook
          subscriptions, for an authenticated principal only, are kept by an
          `McpEventSubscriptionStore` (in memory by default) and delivered by an
          `McpWebhookDelivery` (in memory with retries by default): the endpoint is verified with
          a challenge before its first delivery, each POST is signed as Standard Webhooks specify,
          redirects are never followed, and callback URLs must be `https` and resolve to globally
          routable addresses, unless their origin is in `getAllowedCallbackOrigins()`.
          Webhook delivery also works with a store shared by several replicas (#1891, #1892,
          #1893): `McpEventSubscriptionStore.claim()` says whether this process delivers a
          subscription, asked before a pump starts, including on a refresh handled by a replica
          that doesn't deliver it, and on each recovery pass, which stops the pumps of the
          subscriptions another replica took over or removed, and is asked even when the
          subscription can't be read (#1927); `updateCursor()` saves the delivery position alone,
          so that a refresh stored meanwhile by another replica keeps its expiry and secret. A
          store failing to read one expired subscription no longer holds up the checks of the
          others (#1932).
        - `McpClientAdapter.setLogHandler()` receives the log messages (`notifications/message`) a
          2026-07-28 server sends on the stream of a request, before its response, which the MCP
          Java SDK's client dropped: in order, with the request's Reactor context, without failing
          the request when a message is malformed or the handler fails. `setLogLevel()` asks each
          request for a level through `io.modelcontextprotocol/logLevel` in its `_meta`, unless the
          request sets one. Both work over HTTP only (#1896).
        - `McpClientAdapter.setLegacyCapabilities()` declares client capabilities to a legacy
          server in `initialize`, none by default: `roots`, `sampling` and `elicitation`, in form
          or URL mode. `setLegacyRoots()`, `setLegacySampling()`, `setFormElicitation()` and
          `setUrlElicitation()` answer the matching requests (`roots/list`,
          `sampling/createMessage`, `elicitation/create`), and `start()` requires one for each
          capability declared. Over HTTP, a handler gets the Reactor context of the call whose
          response stream carried the request, so one adapter answers concurrent calls each for its
          own caller; over stdio, where a request belongs to no call, an empty context. A request
          for a capability not declared is still refused as not found. New `callTool()`,
          `readResource()` and `getPrompt()` overloads take the Reactor context of the request, in
          either era (#1905).
        - `McpClientAdapter.listTools()`, `listResources()`, `listResourceTemplates()` and
          `listPrompts()` have overloads taking the Reactor context of the request, in either era:
          with a 2026-07-28 server, the call customizer and the log handler get it over HTTP; with
          a legacy server, the handlers answering what the server asks during the listing do, over
          HTTP only (#1925).
        - `McpClientAdapter.getEventsClient()` (experimental, over HTTP) is the client of the MCP
          Events extension (#1878): `McpEventsClient` reads the extension from `server/discover`,
          lists the event types, polls, streams with `events/stream`, opening it again from the
          last cursor received when it drops or stays silent for three heartbeats, as a
          `ReconnectPolicy` says, and subscribes and unsubscribes webhook endpoints. Arguments
          annotated with `x-mcp-header` are mirrored into `Mcp-Param-*` headers, and a request
          answered with `HeaderMismatch` is sent once more after listing the types again.
          `McpWebhookReceiver` is such an endpoint: it checks the Standard Webhooks signature and
          timestamp of each delivery with the secrets of its subscription, refusing a message
          without a `webhook-id` or with an empty one, generates secrets
          (`newSecret()`), binds a registered secret to its subscription on its first message, and
          hands the other messages to the application, which can refuse one for good (410).
        - `ReconnectPolicy` describes when a long-lived connection opens again: an initial delay
          growing by a multiplier up to a maximum, with jitter, a maximum of attempts, and which
          failures are retried, by default all but a 4xx response other than 408 and 429 (#1879).
          `EventStreamReader` takes one, with a `ReconnectListener` told of connections, drops and
          give-ups, and honours the server's `retry:` field after a stream that ended;
          `EventStreamSource.of(client, requests)` opens the stream with a Restlet client, sending
          `Last-Event-ID` and failing with an `UnexpectedResponseException` on a status other than
          2xx or a media type other than `text/event-stream`, and stopping on 204. In the WebSocket
          extension, `ReconnectingWebSocket` opens a client session again as a policy says, with
          handshake headers supplied on each attempt, and runs an opening hook on each new session,
          such as to send subscription messages again; a refused handshake now fails with an
          `UnexpectedResponseException` carrying its status.
        - The experimental `SmithyServerAdapter` of the Smithy extension serves operations with
          event streams, which it answered with a 501 (Not Implemented) response, for the
          restJson1, RPCv2 CBOR and RPCv2 JSON protocols (#1559). As the server protocols of
          smithy-java 1.9.1 have no event codec, the adapter frames the events itself, with the
          AWS event stream codec of the SDK's clients (the `aws-event-streams` module, to add to the
          class path) and the payload codec of the protocol. Input events are read as they arrive,
          each one bounded by `setMaxRequestBytes`, and those signed by the client are unwrapped
          without being verified. Output events are flushed one by one as the operation writes
          them. An error member of the event union, written or closing the writer, is sent as a
          modeled error event, another error as an error message, and so is the stop of the
          adapter. Both ways are bounded by the reader, a client closing its reader fails the
          operation's next write, and streaming both ways at once needs HTTP/2. Tested against
          the generated clients over `SmithyClientAdapter` and over the SDK's own `java.net.http`
          transport.
        - The experimental HTTP/3 support of the Netty client can go through an HTTP/3 proxy, in a
          CONNECT-UDP tunnel (MASQUE, RFC 9298), where the HTTPS requests sent through a proxy
          used HTTP/1.1 over TCP (#1572). It is enabled with the new `proxyConnectUdp` parameter
          (experimental, `false` by default) in the `HTTP3` transport mode: the client sends an
          extended CONNECT request to the proxy, on its UDP port of the `proxyPort` number, with
          the proxy credentials of the request, and runs the QUIC connection to the origin server
          inside the tunnel, its packets carried by HTTP Datagrams (RFC 9297) in QUIC DATAGRAM
          frames, or in DATAGRAM capsules when they don't fit. The new `proxyConnectUdpPath`
          parameter sets the URI template path of the proxy,
          `/.well-known/masque/udp/{target_host}/{target_port}/` by default, such as
          `/masque{?target_host,target_port}`; an invalid one fails the start. A proxy that can't be
          reached over HTTP/3, doesn't advertise the extended CONNECT method and HTTP Datagrams,
          or refuses the tunnel is used as before, with HTTP/1.1 in a TCP tunnel, and CONNECT-UDP
          is tried again after 5 minutes; a 407 refusal is returned with its challenges, as for a
          TCP tunnel. As in direct HTTP/3, the origin server must support HTTP/3. Netty has no API
          for HTTP Datagrams yet, so Restlet frames them itself.
        - The credentials cookie of `CookieAuthenticator` is now `Secure` when the request is
          confidential, and has the attribute `SameSite=Lax`. The Javadoc of `getCredentialsCookie()`
          shows how to change an attribute (#1853).
        - `CookieAuthenticator` ignores a credentials cookie issued longer ago than `maxCookieAge`
          (when it is greater than 0), where only the browser knew the age. As the cookie is issued
          again on each authenticated request, it is an idle timeout (#1848).
        - The Netty HTTPS server chooses its certificate by the host name that the client requests
          with the TLS "server name indication" extension (SNI), so several virtual hosts can
          share one HTTPS port with their own certificates (#1816). The new
          `serverNameSslContextFactories` context attribute maps host names, such as
          `api.example.com`, or wildcards, such as `*.example.com`, to `SslContextFactory`
          instances, over HTTP/1.1, HTTP/2 and the experimental HTTP/3. A client that requests no
          name, or one that is not mapped, gets the certificate of the connector's
          `sslContextFactory`, or, with the new `rejectUnknownServerNames` parameter, an unknown
          name fails the handshake (with an `unrecognized_name` alert over TCP). The requested
          name is given to the application in the new `org.restlet.https.serverName` request
          attribute (`HeaderConstants.ATTRIBUTE_HTTPS_SERVER_NAME`), for example to refuse a
          request whose `Host` header names another host.
        - `McpServerAdapter.setListChanges(boolean)` (experimental) lets an application whose
          tools, resources and prompts are fixed at start stop advertising `listChanged` on them in
          `server/discover`, so that no client keeps a `subscriptions/listen` stream open for list
          changes that never come. A `subscriptions/listen` asking for `toolsListChanged`,
          `resourcesListChanged` or `promptsListChanged` then has them left out of its
          acknowledgment, and a list change broadcast through `getChanges()` is ignored, as a
          resource update is with resource subscriptions off. It is `true` by default, so nothing
          changes for existing applications, and the 2025-11-25 edge is unchanged (#1806).
        - `GrpcClientAdapter.setResolving(false)` sends plaintext calls to the target's host name
          instead of the addresses that grpc-java's DNS name resolver finds for it, so that the
          borrowed client connector resolves the name or routes the call by it, as a
          `NettyClientTransport` route to an overlay network such as OpenZiti does (#1805). The
          request's resource reference then carries the host name, as the `Host` header does, and
          a name known only to the connector can be a target. TLS calls already kept the host name,
          used for SNI and to check the server certificate.
        - An MCP server application can serve each `subscriptions/listen` stream on its own, such
          as one carrying the `notifications/tasks` of the Tasks extension, where it could only
          broadcast to all streams (#1807). An `McpSubscription` given a listener (`withListener`,
          experimental) gets, once a stream is acknowledged, the stream's new
          `McpListenStream` handle (experimental): `send` delivers a notification to that stream
          only, after its acknowledgment and coalesced by key as a broadcast one; `complete` ends
          it gracefully once what it took was written, with the completion result of
          `subscriptions/listen`, as at its expiry, over HTTP and stdio; `isOpen` and `onEnd` tell
          when it ended, however it ended. A notification published `forElement(x)` (experimental)
          only reaches the streams whose field was honoured with a list containing `x`, such as
          the streams that agreed to a task among the `taskIds` they asked for.
        - `CookieSetting` supports the `Partitioned` attribute (CHIPS) with `isPartitioned()` and
          `setPartitioned(boolean)`; the `Set-Cookie` writer and reader handle it (#1827). Browsers
          ignore a partitioned cookie without `Secure`, and a cross-site one also needs
          `SameSite=None`: Restlet adds nothing, so that a proxy relays what a backend sent, and
          logs a warning when it writes a partitioned cookie without `Secure`. Note for proxies and
          for a `Redirector` in server mode: a backend's `Partitioned`, dropped until now, reaches
          the browser, which then keeps one cookie per embedding site, beside any older
          unpartitioned cookie of the same name. `setPartitioned(false)` in `rewrite(Response)`
          switches it off.
        - The `Set-Cookie` writer logs a warning when it writes a `SameSite=None` cookie without
          `Secure`, which browsers ignore. The header is written unchanged, so that a proxy relays
          what a backend sent (#1830). It does the same for a cookie whose name starts with
          `__Secure-` or `__Host-` (ignoring the case, as browsers do) and breaks the rules of that
          prefix: `Secure` for both, and for `__Host-` also a `Path` of `/` and no `Domain`
          (#1832).
        - The Crypto extension signs and verifies webhooks per Standard Webhooks (#1875). The new
          `StandardWebhooks` class signs a message, setting its `webhook-id`, `webhook-timestamp`
          and `webhook-signature` headers, with a `v1` HMAC-SHA256 signature per secret, and
          verifies one: its secrets are given as `whsec_` base64 strings, several of them for a
          rotation, a webhook passes if any of its `v1` signatures matches any secret, signatures
          are compared in constant time, and a timestamp further than the tolerance (5 minutes by
          default) from the current time is refused. The signature covers the raw bytes of the
          entity, which is buffered so that it can still be read or sent. The new
          `StandardWebhooksFilter` verifies the incoming requests before the next Restlet, and
          answers 401 (Unauthorized) when the verification fails, or 413 when the entity is larger
          than `maxEntitySize` (1 MiB by default). `DigestUtils` gets `toHMacSha256(byte[],
          byte[])` and `toHMacSha1(byte[], byte[])`, to sign raw bytes without a charset, and
          `isEqual(String, String)`, a constant-time comparison.
        - `StandardWebhooks` also signs and verifies the asymmetric `v2a` (ed25519) signatures of
          Standard Webhooks, with the JDK's ed25519 (#1889). `StandardWebhooks.forEndpoint()`
          takes the identifier of the endpoint, which these signatures cover, and keys of either
          kind: `whsec_` secrets, `whsk_` private keys (the 32-byte seed, or 64 bytes with the
          public key), which sign, and `whpk_` public keys, which only verify. A
          `webhook-signature` header can mix `v1` and `v2a` signatures, and a webhook passes if
          any of them verifies with any key, checking at most four distinct `v2a` signatures so
          that a forged header can't cost much CPU. The deprecated `v1a` signatures are ignored.
          The endpoint verification extension is supported too: `signChallenge()` sets a new
          `webhook-challenge` header on a request and signs it, `answerChallenge()` answers it
          with the `webhook-challenge-response` header, computed with the first key, and
          `verifyChallengeResponse()` checks the answer against every key.
          `StandardWebhooksFilter` answers challenges itself, unless `setAnswerChallenges(false)`.
        - The Netty client can refuse to connect to some addresses, so that an application calling
          URLs supplied by others, such as webhook callbacks, can't be made to reach internal
          services (#1877). The new `addressFilter` parameter set to `globallyReachable` refuses
          the loopback, unspecified, link-local (such as cloud metadata services), private,
          unique local IPv6, shared (CGNAT), multicast and other special-purpose addresses, also
          IPv4-mapped (`AddressFilters.isGloballyReachable()`), and any
          `Predicate<InetSocketAddress>` can be set instead in the
          `org.restlet.engine.connector.addressFilter` context attribute. The address is checked
          once resolved, for each new connection, so for each redirect followed, and the
          connection is made to the address checked, so that a name resolving elsewhere later
          (DNS rebinding) can't get around it. It applies over HTTP/1.1, HTTP/2 and HTTP/3, and to
          the addresses that a `NettyClientTransport` route resolves. Through an HTTP or SOCKS
          proxy, including HTTP/3 through CONNECT-UDP, the client resolves the host name of the
          origin server itself and refuses the request if any of its addresses is refused, or if
          it can't be resolved, before reaching the proxy. Behind a proxy, this check is only
          best-effort: the proxy resolves the name again, so a name answering another address to
          the proxy (DNS rebinding) gets around it, and the proxy must enforce the egress rules
          itself. A refused address fails the call at once with a 1000 (connection error)
          status holding an `AddressRefusedException`. The new `requestTimeout` parameter (0, no
          limit, by default) bounds a whole call, from the connection to the end of the response
          entity, redirects included, which the connect and idle timeouts did not bound for a
          response sending bytes slowly: the call fails with a 1001 (communication error) status
          holding a `SocketTimeoutException`, or, after the response head, reading the rest of the
          entity fails and the connection is closed.
        - With an address filter, the Netty client now opens its CONNECT, CONNECT-UDP and SOCKS5
          tunnels to the IP address of the origin server that it checked, instead of its host
          name, so that the proxy can't resolve the name to another address (DNS rebinding), while
          the TLS server name, the certificate check and the `Host` header keep the host name
          (#1887). The new `proxiedTargetPinning` parameter set to `all` also sends that address
          in the absolute URI of the requests to a forward proxy, which a proxy then uses for the
          `Host` header it forwards, and set to `none` leaves the host name to the proxy, such as
          one allowing destinations by name; it is `tunnels` by default.
        - The WebSocket client of the WebSocket extension honours an address filter too (#1888):
          the new `WebSocketClient.setAddressFilter()`, or else the filter of the borrowed HTTP
          client, checks the resolved address of each connection, which is then made to the
          address checked. A refused address fails `connect()` with an `AddressRefusedException`,
          without connecting. The WebSocket transport of `GraphqlClientAdapter` applies the filter
          of its borrowed client, whose `requestTimeout` parameter also bounds the connection and
          the opening handshake: the connect timeout of `WebSocketClient` now bounds them
          together, where each could take that long. `ReconnectPolicy.isRetryable()` no longer
          retries a refused address, so a `ReconnectingWebSocket`, and an event stream read with
          `EventStreamReader` or `McpEventsClient`, gives up at once. `IdentClient` stays outside
          the filter on purpose: it only connects to the IDENT port of the peer of a connection
          that a server accepted.
        - The MCP client can resume a legacy server's session that an earlier client opened
          without sending `initialize` again, which strict legacy servers refuse:
          `McpClientAdapter.setLegacyResumedHandshake` takes, with the session id of
          `setLegacySessionId`, what that session's handshake negotiated, a new
          `McpLegacyHandshake`, which `getLegacyHandshake` tells after a start. Once the server
          answers that the session expired, the client initializes again without it, keeping the
          new session, and sends the request that found the expiry once more (#1945). Unlike with
          `setLegacySessions`, neither session is deleted when the client stops. Legacy only, over
          HTTP (#1933).
        - `McpClientAdapter.setLegacySessionExpiry` takes a predicate telling which failures of a
          legacy server other than a `404`, such as a `400` whose JSON-RPC error names the session,
          report an expired session, which the client then handles as a `404`. It gets a new
          `McpLegacyRejection`: the HTTP status and the JSON-RPC error code and message, if any.
          Only `404` is recognized by default (#1946).
    - Misc
        - The MCP extension now depends on the Crypto extension, whose `StandardWebhooks` signs the
          MCP Events webhook deliveries and checks the signatures that `McpWebhookReceiver`
          receives. The authenticator helpers of the Crypto extension (HTTP Digest, AWS, Azure
          Shared Key) are then on the class path of MCP applications too (#1894).

- 3.0 Milestone 4 (12-06-2026)
    - Enhancements
        - An MCP server can end a `subscriptions/listen` stream, such as one carrying the
          `notifications/tasks` of the Tasks extension, when the credential that opened it expires
          or is revoked, where the stream outlived it until the client went away (#1783). The
          authorization step, such as an `McpInterceptor`, sets `McpRequestContext.setStreamExpiry`
          (experimental), typically to the bearer token's `exp`, and `setStreamCheck`
          (experimental), a check run before each notification. At the expiry, or once the check
          refuses or fails, the stream delivers nothing more and ends gracefully with the
          completion result of `subscriptions/listen`, over HTTP and stdio, so the client can listen
          again with a fresh credential.
        - The smithy-java client transport of the Smithy extension (`SmithyClientAdapter`)
          supports event streams, documented as unsupported until now (#1559). Input events are
          sent and flushed one by one as they are written, each one signed by the SDK's auth
          scheme, which chains the SigV4 signatures of the events; output events are read as the
          application reads them. Both ways are bounded by the reader, closing the reader cancels
          an output stream, closing the writer with an error aborts the request, and a peer
          breaking a stream fails the reader. Over HTTP/1.1, an operation with an input event
          stream only returns once its writer is closed, so its request timeout covers the whole
          input stream, and waiting for an output event before closing the writer blocks;
          streaming both ways at once needs the HTTP/2 transport mode. The SigV4 signer of
          smithy-java 1.9.1 only signs an input event stream whose payload hash is given, with an
          `x-amz-content-sha256` header set to `STREAMING-AWS4-HMAC-SHA256-EVENTS` before signing.
        - The experimental `SmithyServerAdapter` answers the calls of operations with event
          streams with a 501 (Not Implemented) response, without running them, as the server
          protocols of smithy-java 1.9.1 have no event codec (#1559).
    - Bugs fixed
        - The MCP STDIO server sends a `notifications/cancelled` naming the request of a
          `subscriptions/listen` stream it ends itself, after its closing result, as MCP 2026-07-28
          requires of a server that tears a stream down. A stream the client cancelled, or that
          failed, is not told (#1811).
        - The "Expires" date of a "Set-Cookie" header is now read as RFC 6265 section 5.1.1 describes: a
          two digit year such as `37` is no longer read as a year of the antiquity (the cookie was
          seen as expired), a date without day of the week or time zone is no longer ignored, and an
          impossible date such as `32 Oct` is ignored instead of rolled over. The time zone is not read
          any more: a named zone or a numeric offset, not allowed in an HTTP date, is read as GMT
          (#1793).
        - A "Set-Cookie" header whose "Expires" date is more than about 68 years ahead, such as the
          common "Fri, 31 Dec 9999 23:59:59 GMT", was read as a negative "maxAge": the number of
          seconds overflowed. It is now `Integer.MAX_VALUE` (#1789).
        - The MCP client sends its requests as an entity that can be read again, where it sent a
          transient one: a request customizer can hash the body, as the signer of AWS Signature
          Version 4 (`ChallengeScheme.HTTP_AWS_SIGV4`) does, which refused a service other than S3
          and left an S3 body unsigned (`UNSIGNED-PAYLOAD`) (#1777).
        - An MCP server no longer refuses, on the retry, a `requestState` the application sealed
          itself, such as that of an `upload_required` result of the files extension (#1781). Over
          HTTP and stdio, the states claimed by the predicate given to
          `McpServerAdapter.setApplicationRequestStates` (experimental) bypass the `requestState`
          codec and reach the handler unchanged in `params.requestState`, where the application
          must verify them. The codec still seals the `input_required` states and opens the
          others, so a state neither accepts is refused.
        - The gRPC client reported an HTTP/2 stream reset by the server as a closed connection,
          with `UNAVAILABLE`: it now maps the RST_STREAM error code as the gRPC over HTTP/2
          specification does, `CANCEL` to `CANCELLED`, `REFUSED_STREAM` to `UNAVAILABLE`,
          `ENHANCE_YOUR_CALM` to `RESOURCE_EXHAUSTED`, `INADEQUATE_SECURITY` to
          `PERMISSION_DENIED` and any other code to `INTERNAL`. The Netty client connector reports
          such a reset with the new `StreamResetException`, which carries the error code, as the
          cause of the failed exchange, of a failed response body read and of the disconnect
          signal, where it reported an `IOException` for a connection closed by the peer (#1561).
        - The Netty HTTP/2 client could fail the body of a response that the server completed
          before resetting the stream with `NO_ERROR`, as it may while the request body is still
          being sent: a request write failing on the reset stream closed it before the last
          frames of the response were read (#1561).
        - The Netty HTTP/1.1 server answers a fully received request whose call gives no response
          within the connector idle timeout (`connector.idleTimeout`, 30 s by default) with a 500
          status and a warning naming the request, then closes the connection, where it closed the
          connection without a word. The response the call produces later is dropped, and
          reported as not delivered to its `onSent` callback. A request whose body stalls on the
          client side still has its connection closed (#1782).
    - Misc
        - Upgraded smithy-java library to version 1.9.1 (#1559).

- 3.0 Milestone 3 (12-01-2026)
    - Breaking changes
        - `new Tag()` and `new Tag(String)` now create a **strong** entity tag, as RFC 9110 section
          8.8.3 defines it (a tag is strong unless it carries the `W/` prefix): they created a weak
          tag, so a server doing `representation.setTag(new Tag("v1"))` sent `ETag: W/"v1"`, which
          can never match an `If-Match` or `If-Range` condition (strong comparison). The `ETag`
          header written by such a server loses its `W/` prefix. A tag that is really weak must be
          created with `new Tag(value, true)` or the new `Tag.weak(String)`; `Tag.strong(String)` is
          the explicit counterpart (#1694).
        - `CacheDirective` no longer has the `digit` attribute: `isDigit()`, `setDigit(boolean)` and
          the constructor `CacheDirective(String, String, boolean)` are removed (use
          `new CacheDirective(name, value)`). The attribute had no effect on the header that is
          written, and made a directive built by a factory such as `CacheDirective.maxAge(60)`
          different from the same directive read from a header: two directives are now equal when
          their names and values are equal (#1730).
        - The MCP extension moves from the MCP Java SDK 2.2.0-M2 to 2.2.0, the release Spring AI
          2.1.0 uses (#1705). The SDK types in its public API changed with it: `SubscriptionFilter`
          is an open set of fields (`SubscriptionFilter.of(...)` replaces its constructor),
          `InputRequest` is a sealed interface without `params()`, `RequestStateCodec.open`
          returns a nullable string instead of an `Optional`, parameter headers moved to
          `McpHeaders`, and completions and resource templates have their own handler types.
        - `McpResourceTemplate` gains a third component, its optional completion handler (#1705).
          Its two-argument constructor is kept, but a record pattern written for two components no
          longer compiles, and `equals`, `hashCode` and `toString` include the handler.
        - The MCP extension depends on Jackson 3, as `org.restlet.ext.jackson` does, through the
          SDK's `mcp-json-jackson3` module, instead of Jackson 2 (#1705). An application that got
          Jackson 2 through it must now declare it.
        - The MCP 2026-07-28 client is the SDK's: `McpClientAdapter.getModernClient()` returns
          its `McpAsyncClient`, which sends its requests over the adapter's Restlet HTTP
          connector, within the adapter's limits, and `McpModernClient` is removed. The SDK's
          client lists the tools it doesn't know before calling one with `x-mcp-header`
          arguments, leaves out of its listings, and refuses to call, a tool whose header
          argument is a number, and fails an `input_required` request it can't answer instead of
          returning the result; its `callOnce`, `readOnce` and `getOnce` return it.
          `McpInputHandler`, `setInputHandler` and `setModernCapabilities` give way to
          `setFormElicitation` and `setUrlElicitation`, whose handlers also set the declared
          elicitation capabilities, and `setMaxInputRounds` requires at least one round.
          Task-augmented calls, which the SDK's client can't declare, go through
          `McpClientAdapter.getTasksClient()`, an `McpTasksClient`: its `callTool` takes the
          tool's definition, from which it mirrors the annotated arguments, no longer takes a
          progress listener, and still returns an `input_required` result it can't answer.
        - `DefaultSslContextFactory` now uses the JVM default algorithms for the trust manager
          (`TrustManagerFactory.getDefaultAlgorithm()`, `PKIX`) and the key manager
          (`KeyManagerFactory.getDefaultAlgorithm()`) instead of the obsolete `SunX509`, unless the
          `ssl.TrustManagerFactory.algorithm` or `ssl.KeyManagerFactory.algorithm` system property,
          the `trustManagerAlgorithm` or `keyManagerAlgorithm` parameter, or the setters say
          otherwise (#1397). A valid certificate chain that is not in order is no longer rejected
          with a "Certificate chaining error". The `PKIX` validation is the standard one, and
          stricter than `SunX509` on unusual chains: set the trust manager algorithm to `SunX509`
          to get the previous behavior.
        - `GrpcClientAdapter` now uses TLS unless `setPlaintext(true)` is set, instead of failing to
          start with `UnsupportedOperationException`. TLS requires a borrowed HTTPS client, and
          plaintext a borrowed HTTP client, both of the core Netty connector. Targets are
          validated at start: a port between 1 and 65535 is required, IPv6 hosts must be
          bracketed and without zone, other hosts must be ASCII host names, and user information
          and percent-encoding are refused.
    - Enhancements
        - `McpServerAdapter.setResourceSubscriptions(boolean)` lets an application that never
          broadcasts resource updates stop advertising `capabilities.resources.subscribe` in
          `server/discover`, so that no client waits for `notifications/resources/updated` that
          never come; a `subscriptions/listen` asking for resource updates is then answered as for
          any field the server doesn't honour. It is `true` by default, so nothing changes for
          existing applications (#1751).
        - `McpClientAdapter.setCallCustomizer(BiConsumer<Request, ContextView>)` gives the customizer
          of a 2026-07-28 request over HTTP the Reactor context its call was subscribed with, so a
          client passes per-call state, such as a credential computed from the call's parameters,
          with `contextWrite` on the call; the request customizer runs on a worker thread, where
          the state of the calling thread is not visible (#1770).
        - `Redirector.MODE_CLIENT_PERMANENT_STRICT` answers 308 (Permanent Redirect), which makes
          the client repeat the request with the same method and content, unlike
          `MODE_CLIENT_PERMANENT` (301) that lets a user agent turn a POST into a GET. It comes with
          `Response.redirectPermanentStrict(...)`, `ServerResource.redirectPermanentStrict(...)` and
          `Router.redirectPermanentStrict(...)`. The Javadoc of the 301 helpers no longer promises
          that the method is kept (#1746).
        - `McpClientAdapter` in `auto` mode now probes stdio servers too (#1670), over its own
          stream or a `stdio:` connector: it sends `server/discover` within the request timeout and
          keeps the 2026-07-28 client when the server names that revision, or falls back to a
          legacy `initialize`, offering the legacy revisions, on the same stream when the server
          rejects the probe or leaves it unanswered, dropping a late answer to the probe. The
          2026-07-28 client, also when asked for explicitly, now speaks over stdio through the SDK's
          stdio transport; `getTasksClient()` stays HTTP only.
        - `McpServerAdapter.setJsonMapper` and `McpClientAdapter.setJsonMapper` (for the
          2026-07-28 client) let the application supply the JSON mapper of the MCP messages, the
          SDK's Jackson 3 one by default (#1705).
        - Applications publish their own notifications on MCP `subscriptions/listen` streams
          (#1700), such as the `notifications/tasks` of the Tasks extension.
          `McpServerAdapter.getSubscriptions()` declares the subscription fields the application
          honours (`McpSubscription`), as asked for or scoped to the listening principal, and an
          `McpNotification` broadcast through `getChanges()` reaches the streams that asked for its
          field, or only those of its scope. `setSubscriptionRestriction` narrows what each caller
          receives. A stream too slow to write its changes keeps them pending instead of
          queueing them without bound: a later one replaces a pending one of the same coalescing
          key (such as a task's state) in place, and past 1024 pending the oldest is dropped.
        - MCP results can tell 2026-07-28 clients how long to reuse them (#1703).
          `McpServerAdapter.setCacheHint(method, McpCacheHint)` sets the `ttlMs` and `cacheScope`
          of `server/discover`, `tools/list`, `resources/list`, `resources/templates/list` and
          `prompts/list`, which were never cacheable before; `tools/list` stays private while tool
          filters apply. A `resources/read` result keeps the hint its handler gives it, and
          2025-11-25 clients still get no hints.
        - `McpJsonResult.withCacheHint(McpCacheHint)` gives the `complete` result of an MCP
          extension method, such as `skills/list`, its `ttlMs` and `cacheScope` (#1720). As for
          the other hinted results, the answer to a retry after `input_required` is not reusable.
          `McpJsonResult.complete` and `of` refuse these fields on a `complete` result, which would
          keep their hint on that answer; `McpTask.toResult()` builds a `tasks/get` result, whose
          `ttlMs` is how long the task is kept.
        - The MCP STDIO connector takes its limits from the `McpServerAdapter` it serves (#1706):
          its message size, concurrent calls, request timeout and listen streams, instead of a
          fixed 1 MiB, 128 calls and 30 seconds, so that a large result or a slow tool can be
          allowed. Serving another Restlet, it takes them from the `Server`'s parameters of the
          same names.
        - MCP prompts and resource templates can complete their arguments for
          `completion/complete` (#1705): a prompt's completion handler
          (`McpAsyncPrompt.withCompletionHandler`, kept by `McpBlocking.prompt`) and
          `McpResourceTemplate.withCompletionHandler` are served, and `McpBlocking.completion`
          adapts a blocking one.
        - Conditional writes on the client side (#100). `ClientResource` gets per-call overloads
          `put`, `patch` and `delete` taking `Conditions`; they apply to that call only and are
          never retried. `Conditions.unchangedSince(Response)` builds an "If-Match" condition from
          the strong entity tag that was read, or an "If-Unmodified-Since" condition if the
          modification date can be deduced to be strong (the response date is at least one second
          after it, RFC 9110 section 8.8.2.2), and refuses to build an unconditional write
          otherwise. `Conditions.ifAbsent()` builds "If-None-Match: *" to create a resource only if
          it does not exist. A failed condition is reported as a 412 `ResourceException`.
        - MCP extensions can add their methods and advertise themselves on `McpServerAdapter`
          (#1698). `getMethods()` registers `McpMethod` handlers, such as `skills/list` or
          `tasks/get`, served to 2026-07-28 clients through the same interceptors, `_meta` checks,
          sealed `requestState` and error mapping as the methods MCP defines; a method may declare
          the params field its `Mcp-Name` header mirrors, which also binds its sealed state to that
          field's value, and whether it answers `input_required`.
          `getExtensions()` advertises extensions under `capabilities.extensions` in
          `server/discover`. `McpJsonResult` writes a result from JSON fields. Legacy clients get
          -32601 for these methods.
        - MCP Tasks extension (`io.modelcontextprotocol/tasks`) on server and client (#1699).
          `McpServerAdapter.setTaskStore(McpTaskStore)` serves `tasks/get`, `tasks/update` and
          `tasks/cancel` on the application's tasks, scoped to the principal that created them
          (`McpRequestContext.principal()`), and advertises the extension. A tool returns an
          `McpTaskResult` to run a call as a task, only to clients declaring the extension
          (`McpTaskResult.isDeclared`). `McpTasksClient.callTool` returns that task, and
          `awaitTask` polls it to its result, answering its questions through the elicitation
          handlers; `getTask`, `updateTask` and `cancelTask` drive it directly.
        - The sealed `requestState` of MCP `input_required` results can be sealed by the
          application's codec, `McpServerAdapter.setRequestStateCodec(RequestStateCodec)` (#1701).
          `McpAeadRequestStateCodec` seals it with AES-256-GCM, so the client can't read it, with a
          configurable TTL. `McpRequestBinding` gives a codec what to bind the state to: the user,
          the arguments digest, and an extension method's name param.
        - Blocking MCP handlers (#1702). `McpBlocking` turns the SDK's sync tools, resources and
          prompts, and blocking extension methods, into `McpServerAdapter` registrations that run
          on a virtual thread, never on a shared pool: the one serving their request, or their own
          for a streaming body or a call an interceptor moved off a virtual thread. Restlet's
          thread-local variables of the connector's call are set around them (current request and
          response, context, application, virtual host), through the new
          `McpRequestContext.withRestletLocals`, and `McpServerAdapter.getCallScopes()` binds
          application context around them (`ScopedValue`s, `ThreadLocal`s, MDC, tracing), the
          first scope outermost. `McpRequestContext.transportResponse()` gives the transport
          response.
        - The gRPC extension supports TLS. `GrpcClientAdapter` sends calls through its borrowed
          HTTPS client, which negotiates HTTP/2 with ALPN, resolves the target and checks the
          server certificate against the target's host name, also sent with SNI. TLS settings
          (trust store, "hostnameVerification", "sslContextFactory", ...) and HTTPS proxy are the
          client's.
          `GrpcServerAdapter` serves calls on an HTTPS listener negotiating HTTP/2 with ALPN. Both
          adapters report the transport security level, so call credentials requiring privacy and
          integrity can be used; the client reports no security when "hostnameVerification" is
          off, since the peer is then not authenticated. The client's TLS settings must not change
          while the adapter is started, and plaintext calls must not go through an HTTP forward
          proxy.

    - Bugs fixed
        - The Netty server connector releases the response entity when the client is gone before the
          response is written, or when writing the response fails before its head is sent: it left
          the entity unreleased, so a stream wrapping another connection, such as a proxied
          upstream answer, stayed open (#1774).
        - The MCP extension answers a `POST` without content with a `400` parse error: it answered
          `503` and logged a `NullPointerException`, as an entity without content has no stream to
          read (#1768); the MCP client likewise fails with an `IOException`, not a
          `NullPointerException`, on a response without content.
        - The MCP client no longer refuses, at random, a call made from a handler that answers the
          result of another call, such as an elicitation handler, when `maxConcurrentCalls` leaves
          no other slot: a call now frees its slot before it hands over its answer, where it freed
          it a moment after, and the handler's call could find the slot still held (#1772).
        - The MCP STDIO connector no longer treats a clean end of its input as a failure: the requests
          already sent are answered before it closes (within the request timeout of the adapter,
          plus 5 s), where they were aborted, so a client that half-closes stdin after its last request, or a
          request piped into the server, lost its answer; a listen stream, which never ends by
          itself, is cancelled at the end of the input. The end of the input is logged at `FINE`
          instead of a `WARNING` with a stack trace, and `getFailure()` still reports it. An I/O
          error on the input still aborts what is in flight (#1765).
        - The MCP extension no longer logs an `ERROR` from Reactor ("Operator called default
          onErrorDropped", with an `UnsupportedOperationException`) for each request it serves: the
          disconnect signal of the request, a minimal stage whose `cancel` throws, was cancelled when
          the exchange won the race against it. It is now read through a copy (#1764).
        - A request whose preconditions fail ("If-Match", "If-None-Match"...) with a method that the
          resource does not support is now answered 405 (Method Not Allowed) with the "Allow"
          header, instead of 412 (Precondition Failed) or of the status of a custom precondition
          such as 428, as RFC 9110 section 13.2.1 requires. The supported methods are the ones
          declared by `ServerResource.updateAllowedMethods()`, the annotated methods by default;
          a resource that declares nothing is not changed (#1752).
        - A conditional write (`If-Match`, `If-None-Match`...) to a resource that supports the method
          but cannot be read (for example an annotated `@Put` without GET) was answered 405 (Method
          Not Allowed) by the missing GET, used to retrieve the validators, although the method is
          supported. The preconditions are now evaluated as for a resource with no known
          representation: `If-Match` fails with 412, `If-None-Match` passes. The resource can
          override `getInfo()` to provide its validators. Only a resource that declares its methods
          (`ServerResource.updateAllowedMethods()`, the annotated methods by default) is concerned
          (#1753).
        - An "If-Range" header carrying a date is now honoured only if that date is a strong
          validator, as RFC 9110 section 13.1.5 requires: a "Last-Modified" less than one second
          older than the response is weak, so the range is ignored and the whole entity is sent
          instead of a partial content (#1742).
        - A HEAD request answered 304 (Not Modified) now carries the same headers as the GET
          request: the validators and caching headers only, not the other entity headers such as
          `Content-Type` and `Last-Modified` (RFC 9110, section 15.4.5) (#1738).
        - The `Range` header is now applied to GET requests only, as RFC 9110 section 14.2 requires:
          a HEAD request with a range was answered "206 Partial Content" (and so was OPTIONS), it is
          now answered as without the range (#1734).
        - A 304 (Not Modified) response now carries the `Expires` header of the entity, as RFC 9110
          section 15.4.5 requires, so that a revalidating cache refreshes it (#1712).
        - An MCP request whose `MCP-Protocol-Version` header is neither 2026-07-28 nor 2025-11-25,
          such as a newer, older or malformed version, is answered with
          `UnsupportedProtocolVersionError` (-32022) listing the versions served, so that a client
          can pick one and retry, instead of a bare HTTP 400 without a body (#1704).
        - Every MCP `UnsupportedProtocolVersionError` (-32022) an `McpServerAdapter` answers over
          HTTP lists both versions it serves there, 2026-07-28 and 2025-11-25. The modern server's
          answer to an `initialize` sent with the 2026-07-28 header listed 2026-07-28 only, and named
          it in its message, now "Unsupported protocol version" as for the adapter's own answers.
          The `requested` version echoed over HTTP is cut to 64 characters, so that a long version
          no longer turns the answer into an HTTP 500 (#1723). `dispatch`, which serves 2026-07-28
          only, still lists that version alone.
        - Over STDIO, an MCP request whose `_meta` names a protocol version other than 2026-07-28
          and 2025-11-25 is answered with `UnsupportedProtocolVersionError` (-32022) listing both,
          as over HTTP, instead of being served as a 2025-11-25 request (#1725). A notification
          naming one is dropped.
        - An MCP STDIO session no longer ends on a message over the size limit, which is answered
          with an invalid request error (-32600) under its id when it can be read, nor on a
          2025-11-25 request over the call limit or the request timeout, whose handler fails, or
          whose response exceeds the size limit, such as a large tool result, which is answered
          with an internal error (-32603) (#1706).
        - A 2026-07-28 MCP request sending its `Mcp-Method` or `Mcp-Name` header more than once is
          refused with a header mismatch (-32020), as the MCP SDK's own transport does, instead of
          being checked on its first value only (#1705).
        - The default MCP `requestState` codec binds the state to the call's arguments too, so a
          state sealed for a `tools/call` can't be replayed with other arguments (#1701).
        - `Redirector.getTargetRef()` now removes the dot segments (`.` and `..`) of the target
          URI (RFC 3986, section 5.2.4), so the `Location` header of a client redirection and the
          URI of a server redirection are normalized (#238). Relative-path targets such as
          `../x` are left untouched, as they need their base reference. A reverse proxy built on
          `http://backend/root/{rr}` now resolves a `..` found in the remaining part itself, which
          it did not before the request reached the backend.
        - The Jackson, Gson and JSON (org.json) converters now handle the `application/*+json`
          media types, such as `application/vnd.example+json` (#1185). They were ignored, so
          an incoming `+json` entity was not converted, and a `+json` response was left to another
          converter (such as JAXB) when it scored higher than the 0.5 given by Jackson. A custom
          converter that won for these media types may now lose to the JSON converters.
        - The gRPC client dropped the metadata having a standard HTTP header name, such as the
          "authorization" bearer token of call credentials: it is now sent as is, repeated values
          included, except "host", "proxy-authorization", "content-type", "content-encoding" and
          "content-length", which would change the routing or the description of the gRPC body.
        - The HTTPS client connector checked the certificate of an IPv6 literal host, such as
          `https://[::1]:8443/`, against its bracketed form, so hostname verification always
          failed, over HTTP/1.1, HTTP/2 and HTTP/3: the address is now checked without brackets.
    - Misc
        - Upgraded the MCP Java SDK library to version 2.2.0 (#1705).

- 3.0 Milestone 2 (11-22-2026)
    - Breaking changes
        - Java 25 is now the minimum version (compiled with `--release 25`).
        - The HTTP/HTTPS server and client connectors of the core now rely on Netty 4.2 instead of
          Jetty 12. The connector class names are unchanged
          (`org.restlet.engine.connector.HttpServerHelper`, `HttpsServerHelper`,
          `HttpClientHelper`), and the Jetty dependencies are removed. No Netty type is exposed by
          the public API, apart from the `NettyClientTransport` connector SPI: the module requires
          the Netty modules without `requires transitive`.
        - Server calls run by default on virtual threads, one per call ("threadPool.virtual"
          parameter, `true` by default). Set it to `false` to use a pool of platform threads
          configured by the existing "threadPool.*" parameters.
        - Server connector parameters: added "threadPool.virtual", "server.maxConcurrentCalls",
          "eventLoop.bossThreads", "eventLoop.workerThreads". Kept "threadPool.minThreads",
          "threadPool.maxThreads", "threadPool.threadsPriority", "threadPool.idleTimeout",
          "connector.acceptQueueSize", "connector.idleTimeout", "http.requestHeaderSize",
          "http.outputBufferSize", "server.maxConnections", "shutdown.gracefully",
          "shutdown.timeout", "http.transport.protocol(s)". The other Jetty-specific parameters
          ("connector.acceptors", "connector.selectors", "lowResource.*", "http.*CacheSize", ...)
          are removed and ignored.
        - HTTP/3 is now **experimental**, on Netty's QUIC and HTTP/3 codecs. It is off by default,
          and enabled with HTTP3 in "http.transport.protocols" (server, combined with HTTP1_1 or
          HTTP2) or "httpClientTransportMode" (client). It requires the optional
          `io.netty:netty-codec-http3` dependency and the native QUIC library of the platform
          (`io.netty:netty-codec-native-quic` with the platform classifier: Linux, macOS, Windows
          x86_64). The server serves HTTP/3 on the UDP port having the same number as the TCP port
          and advertises it with the "Alt-Svc" response header; the client doesn't discover it
          with "Alt-Svc" and only uses it when asked to. TLS comes from the key and trust stores
          of the `DefaultSslContextFactory` (custom `SslContextFactory` implementations and the
          cipher suite and protocol settings are not supported). The Jetty "http3PemWorkDir" and
          "http3.pem.workdir" parameters are removed. See `org.restlet.engine.netty.Http3Support`
          for the documented limits.
        - Client connector: removed `getHttpClient()`, `createHttpClient()`, the Jetty
          authentication and cookie stores (`get/setAuthenticationStore`, `get/setCookieStore`),
          `get/setExecutor`, `getScheduler` and the "cookieSupported", "addressResolutionTimeout",
          "connectBlocking", "destinationIdleTimeout", "httpComplianceMode",
          "maxRequestsQueuedPerDestination", "responseBufferSize", "strictEventOrdering" and
          "http3PemWorkDir" parameters. Added "hostnameVerification" (`true` by default) and
          "eventLoop.workerThreads". "maxResponseHeadersSize" is renamed "maxResponseHeaderSize"
          (8192 by default). Redirects ("followRedirects", "maxRedirects") are now followed by
          the connector for synchronous calls, without leaking credentials to other origins.
        - Removed `JettyServerHelper`, `JettyServerCall`, `JettyClientCall`, `JettyHandler`,
          `RestletSslContextFactoryClient` and `RestletSslContextFactoryServer`.
        - Removed the `org.restlet.engine.adapter` package (`Adapter`, `Call`, `ClientAdapter`,
          `ClientCall`, `HttpClientHelper`, `HttpRequest`, `HttpResponse`, `HttpServerHelper`,
          `ServerAdapter`, `ServerCall`) and the "adapter" connector parameter. The Netty
          connectors now map Netty messages directly to Restlet requests and responses, and
          `NettyServerHelper` and `NettyClientHelper` extend `ServerHelper` and `ClientHelper`.
          Custom HTTP connectors should extend those classes. Request headers remain available
          with `Message.getHeaders()`.
        - `MultiPartRepresentation` no longer exposes Jetty types: parts are instances of the new
          `MultiPartRepresentation.Part` class (name, file name, headers, content
          representation), parsing takes an optional storage directory instead of a Jetty
          `MultiPartConfig`, and generation streams the parts.
        - Removed the OSGi support: the `Activator`, the `osgi.core` dependency and the bundle
          packaging (Maven artifacts are now plain JARs, without `Bundle-*` manifest headers).
          `XmlFactoryProvider` of the Jackson extension now relies on the plain `ServiceLoader`.
          OSGi users should stay on 2.x.
        - Removed the `Protocol.WAR` constant ("war" scheme, Web Archive Access Protocol), a
          leftover of the Servlet mode, which is no longer supported. `Protocol.valueOf("war")`
          now returns a new, unknown protocol. Use CLAP or FILE references instead.
        - Cookies now follow RFC 6265 only, the obsolete RFC 2109 and RFC 2965 formats are dropped.
          Removed `Cookie.get/setVersion()`, `CookieSetting.get/setComment()` and the constructors
          of `Cookie` and `CookieSetting` taking a version or a comment, as well as the
          `Set-Cookie2` support (`HeaderConstants.HEADER_SET_COOKIE2`): a `Set-Cookie2` response
          header is no longer parsed as a cookie setting. `Set-Cookie` no longer writes `Version`,
          `Comment` or `Discard`, nor quotes values and attributes, and writes `Max-Age` together
          with `Expires`. The request `Cookie` header no longer writes `$Version`, `$Path` and
          `$Domain`. When reading, these legacy pairs and attributes are silently ignored, and a
          comma is no longer a separator between cookies (several `Cookie` headers are joined with
          semicolons). `Max-Age` now takes precedence over `Expires` when both are present.
        - CORS: allowing credentials together with the `*` origin (`CorsService`, `CorsFilter`) is now
          rejected with an `IllegalStateException` (when the service creates its filter, or when the
          filter starts), because it required echoing any request origin. List the allowed origins
          explicitly. Without a valid configuration, `CorsFilter` adds no CORS headers. Issue #1611.
        - CORS: `CorsFilter` now applies configuration changes made after the first request (the
          internal `CorsResponseHelper` is rebuilt by the setters). Issue #1611.
        - HTTP Basic: the credentials sent by a client are now decoded as UTF-8, falling back to
          ISO-8859-1 when the bytes are not valid UTF-8. A `ChallengeAuthenticator` using
          `ChallengeScheme.HTTP_BASIC` now advertises `charset="UTF-8"` in its challenge (RFC 7617),
          and a `ChallengeResponse` built from a challenge request copies that `charset`
          parameter, so the client encodes its credentials in UTF-8. The charsets can be changed per
          authenticator with `ChallengeAuthenticator.setCredentialsCharset()` (UTF-8 by default,
          advertised in the challenge only when it is UTF-8) and `setCredentialsFallbackCharset()`
          (ISO-8859-1 by default, null to reject invalid UTF-8). Issue #1455.
        - STDIO connector construction fails fast without an explicit or uniquely registered
          supporting helper class. Applications with multiple STDIO protocol helpers must
          select one explicitly.
        - `Tag.equals(Object)` compares the name and the weakness again, consistently with
          `hashCode()`: `W/"a"` no longer equals `"a"`. `Tag.equals(Object, boolean)` is removed;
          use the new `Tag.strongMatch(Tag)` and `Tag.weakMatch(Tag)` (RFC 9110 section 8.8.3.2).
          Code comparing a tag parsed from a header with `new Tag("x")` must use `new Tag("x",
          false)`, as `new Tag(String)` creates a weak tag.
        - `If-Match` and `If-Range` now use the strong comparison of the entity tags, as required by
          RFC 9110: a weak tag never matches. A resource that returns a weak tag (the default of
          `new Tag(String)`) is no longer matched by `If-Match`, which gets a 412, and answers a
          `Range` request with a complete 200 response when it has an `If-Range`. Use `new Tag(value,
          false)` for a strong tag.
        - `Conditions.getStatus()` evaluates the preconditions in the order of RFC 9110 section
          13.2.2 and applies its ignore rules: "If-Unmodified-Since" is evaluated before
          "If-None-Match" and "If-Modified-Since", and is ignored when there is an "If-Match";
          "If-Modified-Since" is ignored when there is an "If-None-Match", so that the tag decides
          (a matching tag gives a 304 whatever the dates, and a tag that does not match is no longer
          overridden by an unmodified date), and it is ignored for the methods other than GET and
          HEAD (it gave a 412). Requests sending several conditional headers can get another status.
        - `ServerResource` no longer evaluates the preconditions of a request (`If-Match`,
          `If-None-Match`, ...) when the status set while retrieving the validators of the current
          representation, by `get()` or `getInfo()`, is neither a success (2xx) nor 412: an error or
          a redirection set by the resource now takes precedence, as required by RFC 9110 section
          13.2.1, instead of being replaced by a 304 or a 412. Resources that set a non-success status
          and still return a representation are the only ones affected. Issue #129.
    - Enhancements
        - Added the MCP extension using the official Java SDK (2.2.0-M2) on shared Restlet HTTP
          connectors and explicitly configured STDIO helpers, built on the SDK's stateless MCP
          2026-07-28 model, experimentally: the SDK's modern API is a preview. Messages and calls
          are bounded, responses may stream over SSE, and requests are cancelled when the client
          goes away. Borrowed HTTP connectors are not stopped by the MCP client.
        - `McpServerAdapter` registers tools, resources, resource templates and prompts on the
          SDK's modern types (`getTools()`, `getResources()` with `McpResource`,
          `getResourceTemplates()` with `McpResourceTemplate`, `getPrompts()`); a name, URI or URI
          template may only be used once. Tool filters (`McpToolFilter`) and interceptors
          (`McpInterceptor`) also use the modern types, and apply once to each request of either
          era. 2026-07-28 requests get `input_required` results, sealed with a key that
          `setRequestStateKey()` shares between instances, and streamed progress;
          `subscriptions/listen` streams carry the changes published through `getChanges()`,
          within `setMaxListenStreams()`. Over stdio, a message whose `_meta` names 2026-07-28 is
          answered line by line as it streams, and `notifications/cancelled` ends the request it
          names.
        - MCP 2025-11-25 clients are served by a legacy edge translating their requests into the
          2026-07-28 model, so it can be dropped when the deprecation window closes. It exposes
          nothing 2026-07-28 deprecates or removes: `initialize` is answered from
          `server/discover` with tools, resources and prompts only, `ping` gets an empty result,
          notifications are dropped, `logging/setLevel` and resource subscriptions are not found,
          no session is issued, `GET` gets a `405`, and nothing is requested from the client. A
          legacy client gets the final result of a streaming request, and an error instead of an
          `input_required` result.
        - `McpClientAdapter` speaks MCP 2025-11-25 by default, through the SDK's client behind the
          same legacy edge. `setProtocolVersion(McpProtocol.MODERN_VERSION)` makes it speak
          2026-07-28 over HTTP: `start()` runs `server/discover`, and `getModernClient()` returns
          an `McpModernClient` for listings, tool calls, resource reads and prompts, with streamed
          progress, `subscriptions/listen`, and cancellation by disposing the request. An
          `input_required` result is answered by the `McpInputHandler` set with
          `setInputHandler()` and the request retried, within `setMaxInputRounds()`.
          `setProtocolVersion(McpProtocol.AUTO)` speaks whichever era the server does, as the
          2026-07-28 revision specifies for a dual-era client: over HTTP, `start()` sends
          `server/discover`; a `4xx` without a JSON-RPC response, or a JSON-RPC error other than
          an unsupported version (`-32022`), marks a legacy server, which gets an `initialize`
          handshake offering `McpProtocol.LEGACY_VERSIONS` (2025-11-25 back to 2024-11-05). The era
          found is remembered per endpoint URI for the life of the JVM, and probed again when it
          proves wrong; over stdio, `auto` speaks 2025-11-25. `getNegotiatedVersion()` tells the
          revision in use, and `listTools()`, `callTool()`, `readResource()` and `getPrompt()` work
          in both eras on the modern types. With a legacy server, the client declares no roots,
          sampling or elicitation capability, never sets a logging level, refuses the requests the
          server sends, and opens no listening `GET` stream.
        - Legacy MCP sessions are opt-in, since 2026-07-28 removed them:
          `McpClientAdapter.setLegacySessions(true)` keeps the `Mcp-Session-Id` a legacy server
          returns on `initialize`, sends it with later requests, initializes again after it
          expires, and deletes it on `stop()`; `setLegacySessionId()` sends a session id the caller
          owns, which is never replaced or deleted; `getLegacySessionId()` tells the one in use.
          They have no effect on modern servers, and go away with the legacy edge.
        - Added experimental SDK-native gRPC hosting of unary, server-streaming,
          client-streaming and bidirectional methods on a borrowed Restlet/Netty HTTP/2 listener.
          Request messages are read as the application requests them, within the queue budget,
          so an unread request pushes back on the client, while responses stream out; a
          bidirectional call exchanges messages both ways over one HTTP/2 stream. Generated and dynamic services can share the
          listener with REST routes. grpc-java owns service dispatch, framing and status semantics;
          Restlet owns HTTP I/O and finite message, queue, concurrency and call-duration budgets.
          Cancellation and response completion terminate each logical transport exactly once;
          admission remains held until response transmission or cancellation. Adapter shutdown
          leaves the borrowed listener and supplied callback executor running and reports timeout
          explicitly. TLS configuration and physical gRPC connection controls are not supported
          by the server adapter.
        - Added an experimental SDK-native gRPC client on a borrowed Restlet HTTP/2 connector,
          for unary, server-streaming, client-streaming and bidirectional calls, with explicit
          plaintext opt-in, bounded messages and call admission. Each call is one HTTP/2 exchange
          whose request body is written while its response is read; request messages are queued
          within a per-call budget that the SDK's readiness follows, and response messages are read
          as the application requests them, within the same budget.
          Regression tests cover authority mapping, cancellation before and after headers,
          disconnect recovery, malformed responses and shared connector ownership. Empty
          responses retain SDK missing-status diagnostics instead of failing on a null stream.
          Shutdown arriving before SDK listener installation is replayed once; interrupted
          shutdown still closes owned transport resources and preserves the interrupt.
          TLS and physical gRPC connection controls remain unsupported.
        - Added the Smithy extension, with a smithy-java 1.8.0 client transport on Restlet HTTP
          client connectors. Generated and dynamic SDK clients find it through service loading,
          before the JDK transport, or are given one borrowing an existing client. Requests are
          sent exactly as serialized and signed, redirects are not followed, and response bodies
          are streamed. Request bodies of unknown length are streamed too, and closed once
          written; in-memory ones are kept without copy until written, including after an early
          response. A Host header set by the SDK is kept. Request timeouts, which cover the
          response head, and thread interruption abort the request. Event streams are not
          supported.
        - Added experimental smithy-java 1.8.0 server hosting to the Smithy extension. Its
          `SmithyServerAdapter` hosts services, generated or built from a model, behind a Restlet
          router beside other routes, and its `SmithyServerBuilder`, which `Server.builder()`
          finds under the name `restlet`, or alone when the SDK's Netty server is absent, listens
          on Restlet HTTP/1.1 and HTTP/2 server connectors. The SDK protocols, such as restJson1 and RPCv2
          CBOR, resolve, validate and serialize each call, and its handlers run on the request
          thread. Request bodies, concurrent calls and call durations are bounded; deadlines,
          client disconnects and stopping interrupt the operation. As smithy-java's server
          modules split a package, its optional `server-core` dependency stays on the class path:
          run as a named module, the extension reads it with
          `--add-reads org.restlet.ext.smithy=ALL-UNNAMED`, a named module using SDK or generated
          service types reads it with `--add-reads <its module>=ALL-UNNAMED` when compiled and
          run, and the builder is only discovered on the class path.
        - Added the supported `org.restlet.util.StreamTransport` seam for protocol-neutral,
          bounded synchronous byte I/O, serialized writes, borrowed-stream cancellation and
          owned subprocess lifecycle with separate bounded stderr capture. No protocol
          framing, default STDIO helper or SDK dependency is added to core.
        - STDIO connector construction now requires an explicit or uniquely registered
          supporting helper class, rather than implicitly selecting the first protocol helper.
        - Added `Request.getDisconnectSignal()` and connector notification of abnormal
          termination independently of entity I/O. Abort requests made before connector
          registration are remembered; wrappers delegate lifecycle and copies remain independent.
        - HTTP clients publish response completion before exposing body EOF to consumers,
          so an empty terminal response is not exposed while its exchange still appears active.
        - HTTP/1.1 observes idle disconnects after request-body consumption while preserving
          ordered pipelining with bounded decoded lookahead (1024 messages / 1 MiB accounted
          content/header storage). Overflow closes the connection; protocol upgrades retain
          their existing handoff. HTTP/2 and HTTP/3 keep stream-level disconnect notification.
        - HTTP/2 and HTTP/3 clients deliver response headers without waiting for the first
          response body byte. This allows idle duplex and SSE responses to expose their
          headers before the peer sends a message.
        - Empty HTTP/2 and HTTP/3 server responses with no entity or trailers end with their
          initial headers, rather than a subsequent empty DATA frame.
        - Added test-only MCP and gRPC SDK feasibility probes over the Restlet HTTP/2
          connectors. These do not introduce production RPC extensions.
        - Added the `HeaderConstants.ATTRIBUTE_RAW_REQUEST_HEADERS` request attribute. The HTTP
          client writes these headers as-is, standard ones included, each name replacing the
          values produced from the Restlet API or the `userAgentField` parameter. A Host header is
          written as-is while the connection still goes to the target; headers defining the
          connection or the message length are ignored. SDKs that serialize and sign their own
          requests can rely on it.
        - Added the `HeaderConstants.ATTRIBUTE_STREAMED_RESPONSE` request attribute. The HTTP/1.1
          client then returns the response with its head, as over HTTP/2 and HTTP/3, instead of
          waiting for a first body byte to tell whether the body is empty.
        - Added test-only smithy-java 1.8.0 client and server feasibility probes over the
          Restlet HTTP connectors.
        - Added the `EventStreamRepresentation`, `ServerSentEvent` and `EventStreamReader` APIs for
          streaming and reading Server-Sent Events over the HTTP connectors, including optional
          comment heartbeats and reconnects honoring `retry:` and `Last-Event-ID`. The
          `server.maxEventStreams` parameter limits concurrent event streams.
        - Added the `MultipartStreamRepresentation` and `MultipartStreamReader` APIs for streaming
          `multipart/*` content whose parts are produced over time, such as `multipart/mixed`
          responses of incremental protocols. Each part is flushed with its trailing delimiter so
          that readers process it at once; content containing the delimiter is rejected. The
          reader returns parts as they arrive, with a maximum part size. Added the
          `MediaType.MULTIPART_MIXED` constant. Issue #1587.
        - `EventStreamRepresentation` sends the response head before the first event, so that
          clients get the status and headers of an idle stream without heartbeats. Issue #1598.
        - `EventStreamReader` limits the size of an event, 1 Mi characters by default
          (`setMaxEventSize`). A larger line or event fails the read and closes the reader. Issue
          #1597.
        - Added the experimental `org.restlet.ext.websocket` extension, on HTTP/1.1 upgrades.
          `WebSocketUpgrader` (or `WebSocketUpgrade.accept`) accepts upgrades that went through
          the normal routing, filters and authenticators, and runs a `WebSocketHandler` on its own
          virtual thread with a blocking `WebSocketSession` (`receive`, `sendText`, `sendBinary`,
          `close`). `WebSocketClient` opens client sessions on "ws" and "wss" URIs; it is configured
          with setters, which are rejected while it is started, and can be stopped, reconfigured
          and started again (`connect` starts a stopped client). The server
          answers pings, pings idle sessions, and supports the "websocket.maxSessions",
          "websocket.maxMessageSize", "websocket.maxFrameSize" and "websocket.compression"
          parameters. Server and client support "permessage-deflate" compression (RFC 7692),
          enabled by default. `WebSocketClient.setClient` shares the I/O threads of a borrowed,
          started Netty HTTP `Client` instead of creating its own, with or without a context
          (issue #1599). `Client.getHelper()` is now public, as an engine extension point.
        - Added the experimental `org.restlet.ext.graphql` extension, on graphql-java.
          `GraphqlServerAdapter` serves a `graphql.GraphQL` instance as a Restlet, following the
          GraphQL over HTTP draft (`application/graphql-response+json` and `application/json`);
          operations run on the call's virtual thread. `GraphqlClientAdapter` sends operations
          through a borrowed `Client` and returns native `ExecutionResult` values, throwing
          `GraphqlTransportException` when no GraphQL response is received. The server accepts
          queries over `GET` when enabled (off by default), applies the draft's status codes per
          response media type, limits the request size (1 MiB by default) and the parser per
          adapter (`ParserOptions`, never the process-wide defaults), and gives data fetchers the
          Restlet request and client info through `RestletGraphql` context keys. The client can
          validate documents locally against a `GraphQLSchema` without a network call, bounds
          responses (10 MiB by default, never truncated) and accepts a request customizer for API
          key headers. Subscriptions are served and consumed over Server-Sent Events
          (`graphql-sse`, distinct connections mode) when `GraphqlTransport.SSE` is enabled: one
          result requested at a time, client disconnects cancel the subscription, and finite
          limits apply (64 active subscriptions and 1 MiB of queued bytes per subscription by
          default). `GraphqlClientAdapter.subscribe` returns a `Publisher<ExecutionResult>`
          honoring demand; cancelling it aborts the request. With `GraphqlTransport.WEBSOCKET`,
          the server adapter also accepts `graphql-transport-ws` WebSocket upgrades on its own path
          (HTTP/1.1 only), with several operations per connection, a `connection_init` timeout
          and the protocol's close codes; `org.restlet.ext.websocket` is an optional dependency,
          loaded only then. `GraphqlClientAdapter.setSubscriptionTransport(WEBSOCKET)` multiplexes
          subscriptions over one `graphql-transport-ws` connection sharing the borrowed client's
          event loop. Incremental delivery of `@defer` results over `multipart/mixed` is
          available on both sides when enabled (experimental, off by default): the client
          returns graphql-java's `IncrementalExecutionResult`, whose item publisher reads the
          delayed results. Issue #1581.
        - Added the `NettyConnectionUpgrade` engine hook: a Restlet returning a "101 Switching
          Protocols" response with this response attribute takes over the HTTP/1.1 connection
          (`NettyUpgradeContext`), which the WebSocket extension relies on.
          `NettyClientHelper.getEventLoopGroup()` lets extensions share the event loop of the Netty
          HTTP client connector.
        - Added `Response.getProtocol()` and `setProtocol()`: the protocol, with its version,
          used by the server to reply (for example HTTP/1.1, HTTP/2.0 or HTTP/3.0), set by the HTTP
          client connector. When unknown, the protocol of the request is returned.
          `Response.toString()` now shows it.
        - Added request and response trailers to the HTTP connectors, supporting HTTP/1.1 chunked
          transfers and HTTP/2 trailing headers.
        - HTTP/2 and HTTP/3 responses can add trailers after streaming the response head and body;
          HTTP/1.1 still requires trailer names to be known before the response head is sent.
        - HTTP/2 clients receive a response as soon as its headers arrive, while the request entity
          continues to be written on a virtual thread.
        - Active client requests can be aborted; HTTP stream failures surface as I/O errors and a
          communication-error response callback.
        - HTTP/2 and HTTP/3 requests advertise `te: trailers`; stream header names are normalized
          to lowercase at the HTTP boundary.
        - Added the `Protocol.STDIO` pseudo-protocol constant for standard input/output connectors.
        - The HTTP client connects directly to the hosts listed in the "nonProxyHosts" parameter
          or the "http.nonProxyHosts" system property, without proxy. As with the JDK, the
          loopback addresses are excluded by default. Issue #401.
        - The HTTP client supports SOCKS5 proxies, with optional username/password
          authentication: "socksProxyHost", "socksProxyPort", "socksProxyUsername" and
          "socksProxyPassword" parameters, defaulting to the "socksProxyHost", "socksProxyPort",
          "java.net.socks.username" and "java.net.socks.password" system properties. An HTTP
          proxy takes precedence. Issue #1573.
        - Added an optional origin matcher to CORS (`CorsService`, `CorsFilter`, `setAllowedOriginMatcher(Predicate<String>)`) to accept origins that are not listed, for example any sub-domain. The response always contains the exact request origin. Issue #1611.
        - Added the `SameSite` attribute to cookie settings (`CookieSetting.get/setSameSite()`,
          `SameSite` enum), read and written in `Set-Cookie`.
        - Added the `Template.MODE_STARTS_WITH_SEGMENT` matching mode: like `MODE_STARTS_WITH`, but
          the match must end on a URI path segment boundary, so a route attached to "/mcp" matches
          "/mcp", "/mcp/tools" and "/mcp?x=1" but not "/mcpx". Useful for mounting several
          routers or applications under path prefixes on one connector.
        - Added the `ServerResource.hasPreconditions()` and
          `getPreconditionStatus(RepresentationInfo)` methods to add preconditions to the standard
          ones: override both, calling `super` to keep evaluating the conditional headers of the
          request. A request that only carries a custom precondition no longer skips the evaluation
          when `hasPreconditions()` says so. The Javadoc of `doConditionalHandle()` now explains that
          the validators of a conditional PUT, POST or DELETE come from `getInfo()`, which calls
          `get()` by default. Issues #65 and #262.
        - Added the constants of the HTTP statuses 308 (`Status.REDIRECTION_PERMANENT_STRICT`), 421,
          422 (`CLIENT_ERROR_UNPROCESSABLE_CONTENT`), 426, 428, 431, 451 and 511 of RFC 6585,
          RFC 9110 and RFC 7725, with their reason phrase, description and URI. `Status.valueOf()`
          returned a status without any of them. Issue #850.
        - Added the `CacheDirective` factories `mustUnderstand()` (RFC 9111), `immutable()`
          (RFC 8246), `staleWhileRevalidate(int)` and `staleIfError(int)` (RFC 5861), with their
          `HeaderConstants.CACHE_*` names. The two numeric ones reject a negative number of seconds.
        - The Javadoc of `ServerResource.getPreconditionStatus()` shows how to require conditional
          writes by answering 428 (`Status.CLIENT_ERROR_PRECONDITION_REQUIRED`) to a write without
          precondition.
        - Added client-side AWS Signature Version 4 authentication (`ChallengeScheme.HTTP_AWS_SIGV4`,
          `HttpAwsSigV4Helper` in the Crypto extension), for Amazon S3, the other AWS services and
          the S3-compatible object stores such as MinIO. The region, the service (`s3` by
          default), the session token of temporary credentials and an unsigned payload option are
          given as parameters of the `ChallengeResponse`. The `HTTP_AWS_S3` scheme still uses
          Signature Version 2, which AWS no longer accepts for buckets created since June 2020.
        - Added the experimental OpenZiti extension (`org.restlet.ext.openziti`, OpenZiti Java
          SDK 0.35.0): `ZitiClientTransport.install(client, zitiContext)` routes the calls of an
          HTTP client to the origins an OpenZiti identity has a service for, such as
          `crm.internal:443`, over the Ziti overlay network, without resolving their host name
          with the system DNS, and the other calls over TCP. TLS, HTTP/1.1 and HTTP/2 run over it
          as over TCP. Client side only. The transport listens to the context's events until
          closed: close it once the client is stopped, or install another one, which closes it.
        - Added the `NettyClientTransport` SPI to the Netty client connector, set with the
          "org.restlet.engine.netty.clientTransport" client context attribute: it can route the
          requests to some origins through another Netty channel and resolver than TCP, the HTTP
          and SOCKS proxies and HTTP/3 being then bypassed, and the proxy credentials removed. It exposes Netty types and is meant for
          extensions depending on Netty, such as the OpenZiti one.
    - Bugs fixed
        - The Netty HTTP/2 client no longer turns a complete response into a communication error,
          nor reports the request as disconnected, when the server answers before the end of the
          request, such as with an immediate error, then closes the stream.
        - The Netty connectors now flush each full output buffer of a request or response body,
          so a producer that pauses after filling one no longer holds back what it produced
          until it resumes or ends. Issue #1632.
        - `Client.setContext()` now stores the connector helper in the "org.restlet.engine.helper"
          context attribute, as the constructors do, so clients added with
          `Component.getClients().add(Protocol)` expose it too.
        - Fixed the OpenAPI extension build path for Commons Lang types inherited from Swagger.
        - Slf4j bridge reports wrong line number and caller class in log4j. Issue #233.
        - When GET is an allowed method of a server resource, HEAD is now also listed (e.g. in the Allow header of a 405 response). Issue #266.
        - The HTTP client sends the proxy credentials of HTTPS requests with the CONNECT request
          of the tunnel, instead of sending them to the origin server inside the tunnel. A
          refusal of the proxy to open the tunnel with a challenge is returned as a 407 response.
          Issue #1569.
        - The HTTP client uses the "https.proxyHost" and "https.proxyPort" system properties for
          HTTPS requests, instead of "http.proxyHost" and "http.proxyPort", like the JDK. The
          "proxyHost" and "proxyPort" parameters still apply to both. Issue #1570.
        - In the "HTTP2" transport mode, the HTTP client uses HTTP/1.1 for cleartext requests
          sent through a forward proxy, instead of HTTP/2 with prior knowledge that HTTP proxies
          generally refuse. Issue #1571.
        - The HTTP client no longer replaces the status of a synchronous response with a
          communication error (1001) when the connection fails after the response head, for
          example when the client stops before the end of the body: the failure reaches the
          entity stream only, and is ignored after the head of a response announcing an empty
          body. The failures caused by stopping the client report "Client stopped". Issue #1601.
        - The `Max-Age` and `Path` attributes of a cookie setting are no longer quoted. Issue #1334.
        - `MultiPartRepresentation.setBoundary` kept only the boundary parameter when replacing an
          existing boundary, dropping the media type's other parameters. Issue #1600.
        - `Restlet.handle()` no longer fails with a `NullPointerException` when the Restlet has no context and cannot be started.
        - `CookieAuthenticator` no longer lets the next restlet overwrite the redirection sent after
          a login. Issue #554.
        - CorsService and CorsFilter now add `Vary: Origin` to every response when the CORS answer depends on the request origin (origin allow-list or credentials allowed), including requests without an `Origin` header, so shared caches no longer serve the response of one origin to another. A static `*` without credentials still sends no `Vary`, as recommended by the Fetch standard. Issue #1611.
        - Fixed the parsing of a `WWW-Authenticate` challenge made of a token68 ending with `=`
          (such as a `Negotiate` token): the whole header was dropped. Issue #191.
        - The `realm` and `charset` parameters of an HTTP Basic challenge are now recognized whatever
          their case (`Realm=`, `Charset=`), as required by RFC 9110. Issue #1455.
        - `ChallengeScheme.valueOf()` returned `HTTP_OAUTH` for the names of the Bearer and MAC schemes
          (`HTTP_Bearer`, `HTTP_MAC`) instead of `HTTP_OAUTH_BEARER` and `HTTP_OAUTH_MAC`. Issue #1618.
        - The gRPC client could reject a call with `RESOURCE_EXHAUSTED` ("gRPC call limit exceeded")
          right after the end of the previous one: the call slot was released after the caller was
          notified. Issue #1622.
        - A gRPC client call whose deadline expired could end with `UNAVAILABLE` instead of
          `DEADLINE_EXCEEDED`: the peer resets the stream when its deadline expires, which the
          Restlet HTTP/2 client reported as a closed connection. Such failures after the deadline
          now end the call with `DEADLINE_EXCEEDED`, as with grpc-netty.
        - The HTTP/1.1 server connector no longer closes a kept-alive connection without notice when
          the application answers without reading the request body (for example an early 401, 403
          or 406). The unread body is discarded when it is already received, or when at most
          256 KiB of it remain in transit; otherwise the response announces `Connection: close`.
          Clients reusing the connection failed with a "Communication Error" (1001).
        - The description of `Status.CLIENT_ERROR_TOO_MANY_REQUESTS` (429) contained backslashes
          before the quotes of "rate limiting".
        - The HTTP/1.1 server connector answered 400 to a request having a header field or a request
          line larger than the "http.requestHeaderSize" parameter (8192 bytes by default). It now
          answers 431 (Request Header Fields Too Large, RFC 6585) and 414 (URI Too Long, RFC 9110),
          still closing the connection. The other requests that cannot be decoded still get a 400.
        - `If-None-Match: *` was ignored for a resource having an entity tag: a "create only" PUT
          overwrote the existing resource instead of getting a 412 (a GET did not get a 304). It is
          now false for any existing resource, as required by RFC 9110 section 13.1.2. `*` is also
          recognized when it is not the first tag of an `If-Match` or `If-None-Match` list.
        - `If-None-Match` compares the entity tags with the weak comparison whatever the method: a
          weak tag and a strong tag with the same name did not match on a PUT, POST or DELETE.
        - `If-Range` with a date never matched when the modification date of the entity had
          milliseconds, as `FileRepresentation` has, so clients could not resume a download. The
          dates are now compared with a precision of one second.
        - The `Range` request header is now handled as RFC 9110 section 14 requires. A header with
          a range unit other than `bytes`, or an invalid one (`bytes=a-b`, `bytes=5-3`, `bytes=`,
          a number too large for a `long`), is ignored and the whole entity is returned, instead of
          a 500 error (`NumberFormatException`), a 501 or a meaningless 206: `RangeReader.read`
          returns an empty list and never throws. The `bytes` unit is matched ignoring case. A
          range selecting nothing of the entity (first position at or after its end, or
          `bytes=-0`) is answered with a 416 (Range Not Satisfiable) and a
          `Content-Range: bytes */length` header, instead of a 206 or a response the client could
          not read. A range ending after the end of the entity (`bytes=8-12` on 10 bytes), or a
          suffix longer than it (`bytes=-500`), is cut at the end of the entity, instead of an
          invalid `Content-Range` or a broken response. An empty entity still ignores the header,
          and several ranges still get a 501.
        - `CacheDirective.noCache(String)`, `noCache(List)`, `privateInfo(String)` and
          `privateInfo(List)` produced a doubly quoted value (`no-cache="\"Set-Cookie\""`), and a
          list was written as one quoted name per element. The directive value now holds the raw
          field names (`Set-Cookie`, or `Set-Cookie, Authorization` for a list, no quotes), and
          `CacheDirectiveWriter` writes them as a single quoted-string
          (`no-cache="Set-Cookie, Authorization"`), as required by RFC 9111 section 5.2.2.4. Code
          reading `getValue()` of these directives no longer sees the quotes. Issue #745.
    - Misc
        - Fixed JDK HTTP client accessibility in core and WebSocket tests in Eclipse and VS Code,
          without adding a production module dependency.
        - Pinned the Maven Deploy plugin to version 3.2.0 (avoids resolving incompatible Maven 4 beta versions).
        - Added Netty 4.2.19 (imported with the `netty-bom`). CI builds with Java 25.
        - Added graphql-java 26.1 (GraphQL extension).
        - The `dangling-doc-comments` lint, new in Java 23, is disabled because license headers
          use Javadoc-style comments.
        - The HTTP client logs the steps of its exchanges and connections at the FINE level. CI
          writes the FINE logs of the core tests to `target/restlet-fine.log` ("ci-logging"
          profile) and uploads them when the build fails. Issue #1601.
 
- 3.0 Milestone 1 (10-11-2026)
    - Breaking changes
        - The Jackson extension now relies on Jackson 3 (`tools.jackson` packages, version 3.2.3).
          The Jackson types exposed by `JacksonRepresentation` (`ObjectMapper`, `ObjectReader`,
          `ObjectWriter`, `CsvSchema`) are now the Jackson 3 ones. Jackson 3 exceptions are
          unchecked (`JsonParseException` becomes `StreamReadException`).
        - Jackson 3 defaults change the generated JSON, XML, YAML and CSV: properties are sorted
          alphabetically and dates are written as ISO-8601 strings instead of timestamps.
        - `ObjectRepresentation.VARIANT_OBJECT_XML_SUPPORTED` and
          `ObjectRepresentation.VARIANT_OBJECT_BINARY_SUPPORTED` are now `final`. They can only be
          enabled with the system properties of the same names, and no longer at runtime.
        - Added `module-info.java` to the core and all extensions (JPMS modules named after the
          Maven artifacts, e.g. `org.restlet` and `org.restlet.ext.jackson`). The converter and
          authenticator helpers are declared with `provides`. Applications that use the module path
          must `requires` the Restlet modules they use. Third-party libraries without a module
          descriptor are required as automatic modules. Classpath usage is unchanged.
        - Removed `Reference.clone()`, deprecated since 2.7. Use `Reference.copy()` instead.
        - The `TaskService` methods `invokeAll` and `invokeAny` now have the generic signatures of
          `ExecutorService` instead of raw types.
        - The `ImmutableDate` setters, which always throw, are now marked as `@Deprecated`.
    - Bugs fixed
        - `Resource.isConfidential()` and `Resource.isLoggable()` threw a `NullPointerException`
          when the resource had no request. They now return `false`.
        - The `ClientResource(Context, Request)` constructor always threw a
          `NullPointerException`. It now creates a response linked to the request.
    - Misc
        - Upgraded Jackson extension to Jackson 3.2.3. The OpenAPI extension remains on Jackson 2
          (2.22.3), as required by swagger-core.
        - Replaced the deprecated Jetty `ConnectionLimit` with `NetworkConnectionLimit` and Spring's
          deprecated `@NonNull`/`@Nullable` with the JSpecify ones.
        - Upgraded JUnit library to 6.1.3.
        - Upgraded Hamcrest library to 3.0 (`hamcrest` replaces `hamcrest-all`).
        - Upgraded OSGi core library to 8.0.0 (`osgi.core` replaces `org.osgi.core`).
        - Upgraded Woodstox library to 7.2.1 and Stax2 API to 4.3.0.
        - Removed the unused Log4j 1.2.17 version property.
        - Upgraded Maven to 3.9.16 (also in the Maven wrapper).
        - Upgraded all Maven plugins (compiler, surefire, bundle, javadoc, enforcer, spotless, ...).
        - The build now enforces Maven 3.9+, Java 21+ and dependency convergence, compiles with
          `-Xlint:all -Werror` (no warnings left) and runs SpotBugs on `verify`.
        - Javadoc is now checked with doclint (html, syntax, reference and accessibility) and the
          errors found were fixed. Missing comments are not checked yet.
        - CI runs `verify` (Spotless, JaCoCo coverage and SpotBugs checks), fails when tests fail,
          publishes coverage reports. GitHub Actions are updated by Dependabot.
