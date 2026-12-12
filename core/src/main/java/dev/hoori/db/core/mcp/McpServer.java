package dev.hoori.db.core.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Local MCP Streamable HTTP server bound to {@code 127.0.0.1} on path {@value #PATH}, or to every
 * interface where asked, as for a client in WSL.
 * Handlers run on virtual threads and enforce Host/Origin (403), bearer token (401), Content-Type
 * (415), body size limit of 1 MiB counted as read (413, after dropping up to 64 KiB more of the
 * body), body read timeout of 10 s (408), and at most 16 concurrent requests. A request whose
 * head and body have not come whole within {@value #REQUEST_SECONDS} s loses its connection, as do
 * connections past {@value #MAX_CONNECTIONS}, and an answer, a refusal's too, not written within
 * {@value #WRITE_TIMEOUT_MILLIS} ms, as to a client that stops reading it, loses its connection and
 * slot.
 */
public final class McpServer {

  public static final String PATH = "/mcp";
  public static final int MAX_BODY_BYTES = 1 << 20; // 1 MiB
  public static final int MAX_CONCURRENT = 16;
  public static final long BODY_READ_TIMEOUT_MILLIS = 10_000L;
  // From an answer's first byte to its last, however much of it the client has read meanwhile: a
  // client that reads takes many MiB in far less.
  public static final long WRITE_TIMEOUT_MILLIS = 30_000L;
  // From a request's first byte until its body has been read; the body's 10 s run within it, so a
  // head slower than 10 s leaves less, and its client loses the connection rather than reads 408.
  public static final int REQUEST_SECONDS = 20;
  // Idle keep-alive connections count too: clients that hold all of them shut out the next one.
  public static final int MAX_CONNECTIONS = 64;

  // The JDK's server bounds a request's head, and the reading on from a refused one's body, only
  // by these, which it reads once in a JVM, as its first server is created: McpServer is
  // HooriDB's only one. A value given at the JVM's launch stays, and is the way to set them where
  // something else creates such a server first.
  static {
    System.getProperties()
        .putIfAbsent("sun.net.httpserver.maxReqTime", String.valueOf(REQUEST_SECONDS));
    System.getProperties()
        .putIfAbsent("jdk.httpserver.maxConnections", String.valueOf(MAX_CONNECTIONS));
  }

  // What is read and dropped of a body over the limit, within its read's time, so that a client
  // still writing it reads the 413 rather than the reset of closing on bytes unread.
  private static final int DRAIN_BYTES = 64 << 10;

  private static final String HEADER_HOST = "Host";
  private static final String HEADER_ORIGIN = "Origin";
  private static final String HEADER_AUTHORIZATION = "Authorization";
  private static final String HEADER_CONTENT_TYPE = "Content-Type";
  private static final String HEADER_CONTENT_LENGTH = "Content-Length";
  private static final String HEADER_CONNECTION = "Connection";
  private static final String CONNECTION_CLOSE = "close";

  /** Factory seam so tests and {@code --script} runs never open a real socket unless asked. */
  @FunctionalInterface
  public interface Starter {
    Handle start(int port, boolean allInterfaces, Supplier<String> token, McpProtocol protocol)
        throws IOException;
  }

  /** A listening MCP server bound to a concrete loopback port. */
  public interface Handle extends AutoCloseable {
    int port();

    @Override
    void close();
  }

  // The token a request was let in with, for the calls it makes, which check it is still the one.
  private static final ScopedValue<String> REQUEST_CREDENTIAL = ScopedValue.newInstance();

  /** The token the request on this thread was let in with, or null outside a request. */
  public static String credential() {
    return REQUEST_CREDENTIAL.isBound() ? REQUEST_CREDENTIAL.get() : null; // orElse takes no null
  }

  private sealed interface BodyRead {
    record Ok(ByteBuffer bytes) implements BodyRead {}

    record TooLarge() implements BodyRead {}

    record TimedOut(Future<BodyRead> reader) implements BodyRead {}

    record Failed() implements BodyRead {}
  }

  private final HttpServer server;
  private final ExecutorService executor; // handlers and body readers, each a virtual thread
  private final Semaphore concurrency;
  private final Set<String> hosts; // the Host headers let in; empty lets any in
  private final Supplier<String> token;
  private final McpProtocol protocol;
  private final long bodyReadTimeoutMillis;
  private final long writeTimeoutMillis;

  private McpServer(
      HttpServer server,
      int maxConcurrent,
      Set<String> hosts,
      Supplier<String> token,
      McpProtocol protocol,
      long bodyReadTimeoutMillis,
      long writeTimeoutMillis) {
    this.server = server;
    this.executor = Executors.newVirtualThreadPerTaskExecutor();
    this.concurrency = new Semaphore(maxConcurrent);
    this.hosts = hosts;
    this.token = token;
    this.protocol = protocol;
    this.bodyReadTimeoutMillis = bodyReadTimeoutMillis;
    this.writeTimeoutMillis = writeTimeoutMillis;
  }

  /** Starts a real MCP server on {@code 127.0.0.1:<port>} (or a free port when {@code port == 0}). */
  public static Handle start(int port, Supplier<String> token, McpProtocol protocol)
      throws IOException {
    return start(port, false, token, protocol);
  }

  /**
   * Starts a real MCP server on {@code 127.0.0.1:<port>}, or on every interface with any Host
   * header where {@code allInterfaces}; Origin and the bearer token are checked either way.
   */
  public static Handle start(
      int port, boolean allInterfaces, Supplier<String> token, McpProtocol protocol)
      throws IOException {
    return start(
        port,
        allInterfaces,
        token,
        protocol,
        MAX_CONCURRENT,
        BODY_READ_TIMEOUT_MILLIS,
        WRITE_TIMEOUT_MILLIS);
  }

  /** Package-private overload for tests that verify concurrency or body read timeouts quickly. */
  static Handle start(
      int port,
      Supplier<String> token,
      McpProtocol protocol,
      int maxConcurrent,
      long bodyReadTimeoutMillis)
      throws IOException {
    return start(port, token, protocol, maxConcurrent, bodyReadTimeoutMillis, WRITE_TIMEOUT_MILLIS);
  }

  /** Package-private overload for tests that verify the answer's write timeout quickly. */
  static Handle start(
      int port,
      Supplier<String> token,
      McpProtocol protocol,
      int maxConcurrent,
      long bodyReadTimeoutMillis,
      long writeTimeoutMillis)
      throws IOException {
    return start(
        port, false, token, protocol, maxConcurrent, bodyReadTimeoutMillis, writeTimeoutMillis);
  }

  private static Handle start(
      int port,
      boolean allInterfaces,
      Supplier<String> token,
      McpProtocol protocol,
      int maxConcurrent,
      long bodyReadTimeoutMillis,
      long writeTimeoutMillis)
      throws IOException {
    Objects.requireNonNull(token, "token");
    Objects.requireNonNull(protocol, "protocol");
    // shortcut: every interface lets the LAN in too, guarded by the token alone; narrow to WSL's.
    var address = allInterfaces
        ? new InetSocketAddress(port)
        : new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port);
    var http = HttpServer.create(address, 0);
    int bound = http.getAddress().getPort();
    var mcp = new McpServer(
        http,
        maxConcurrent,
        allInterfaces ? Set.of() : Set.of("127.0.0.1:" + bound, "localhost:" + bound),
        token,
        protocol,
        bodyReadTimeoutMillis,
        writeTimeoutMillis);
    http.setExecutor(mcp.executor);
    http.createContext("/", mcp::handle);
    http.start();
    return new Handle() {
      @Override
      public int port() {
        return bound;
      }

      @Override
      public void close() {
        mcp.stop();
      }
    };
  }

  private void stop() {
    server.stop(0);
    executor.shutdownNow();
  }

  // Only a request its head lets in takes a slot. Closing the answer to one refused, or to one that
  // finds no slot free, reads on from its unread body until the request's time is up.
  private void handle(HttpExchange exchange) throws IOException {
    var current = token.get(); // one token for the check and for the calls it lets in
    // A full server says so before it looks at the head, as when it took a slot first.
    var response = concurrency.availablePermits() == 0 ? busy() : refusal(exchange, current);
    boolean admitted = response == null && concurrency.tryAcquire();
    if (response == null && !admitted) {
      response = busy();
    }
    try {
      if (admitted) {
        response = route(exchange, current);
      }
      if (response != null) {
        sendBounded(exchange, response);
      }
    } finally {
      exchange.close();
      if (admitted) {
        concurrency.release();
      }
    }
  }

  private static McpResponse busy() {
    return McpResponse.empty(503, Map.of("Retry-After", "1"));
  }

  // What the request's head refuses, or null where it is let in.
  private McpResponse refusal(HttpExchange exchange, String current) {
    var headers = exchange.getRequestHeaders();
    if (!validHostAndOrigin(headers)) {
      return McpResponse.empty(403);
    }
    if (!PATH.equals(exchange.getRequestURI().getPath())) {
      return McpResponse.empty(404);
    }
    if (!authorized(headers, current)) {
      return McpResponse.empty(401, Map.of("WWW-Authenticate", "Bearer"));
    }
    var method = exchange.getRequestMethod();
    if ("POST".equals(method)) {
      return validJsonContentType(headers) ? null : McpResponse.empty(415);
    }
    if (!"GET".equals(method) && !"DELETE".equals(method)) {
      return McpResponse.empty(405, Map.of("Allow", "POST, DELETE"));
    }
    // Their answer, made without reading a body, would wait on it within a slot.
    return hasBody(headers) ? McpResponse.empty(400) : null;
  }

  private McpResponse route(HttpExchange exchange, String current) throws IOException {
    var headers = exchange.getRequestHeaders();
    return switch (exchange.getRequestMethod()) {
      case "GET" -> protocol.handleGet();
      case "DELETE" ->
        ScopedValue.where(REQUEST_CREDENTIAL, current).call(() -> protocol.handleDelete(headers));
      default -> handlePost(exchange, headers);
    };
  }

  private McpResponse handlePost(HttpExchange exchange, Map<String, List<String>> headers)
      throws IOException {
    if (contentLengthExceedsLimit(headers)) {
      return refuse(exchange, 413, "Request body over 1 MiB", null);
    }
    return switch (readBodyBounded(exchange)) {
      // The token again: it may have been regenerated while the body was read.
      case BodyRead.Ok(var bytes) -> dispatch(headers, bytes.array());
      case BodyRead.TooLarge _ -> refuse(exchange, 413, "Request body over 1 MiB", null);
      case BodyRead.TimedOut(var reader) ->
        refuse(exchange, 408, "Request body not read in time", reader);
      case BodyRead.Failed _ -> McpResponse.empty(400, Map.of(HEADER_CONNECTION, CONNECTION_CLOSE));
    };
  }

  // Answers a refused body that may not have ended, then closes the connection rather than let the
  // JDK read on, until the request's time is up, from a client that may never send the rest. The
  // answer has a
  // body: one without would end the exchange, and start that read, at once. Once it is out, the
  // reader and this thread, interrupted, close the channel at their next read. Returns null, as
  // the answer is sent.
  private McpResponse refuse(
      HttpExchange exchange, int status, String reason, Future<BodyRead> reader)
      throws IOException {
    var body = (reason + "\n").getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set(HEADER_CONTENT_TYPE, "text/plain; charset=utf-8");
    exchange.getResponseHeaders().set(HEADER_CONNECTION, CONNECTION_CLOSE);
    try (var _ = new WriteDeadline(writeTimeoutMillis, executor)) {
      exchange.sendResponseHeaders(status, body.length);
      var out = exchange.getResponseBody();
      out.write(body);
      out.flush();
    } finally {
      if (reader != null) {
        reader.cancel(true);
      }
      Thread.currentThread().interrupt();
      try {
        exchange.getRequestBody().close(); // drains what is buffered, up to the channel
      } catch (IOException _) {
        // The channel closed, as meant.
      } finally {
        Thread.interrupted();
      }
    }
    return null;
  }

  // The token again, as it may have been regenerated while the body was read; the calls of the
  // request carry the one it was let in with.
  private McpResponse dispatch(Map<String, List<String>> headers, byte[] bytes) {
    var current = token.get();
    if (!authorized(headers, current)) {
      return McpResponse.empty(401, Map.of("WWW-Authenticate", "Bearer"));
    }
    return ScopedValue.where(REQUEST_CREDENTIAL, current)
        .call(() -> protocol.handlePost(headers, bytes));
  }

  private boolean validHostAndOrigin(Map<String, List<String>> headers) {
    if (hasHeader(headers, HEADER_ORIGIN)) {
      return false;
    }
    var host = McpProtocol.singleHeader(headers, HEADER_HOST);
    if (host == null) {
      return false;
    }
    // Empty where reached by another host's address, as WSL reaches Windows.
    return hosts.isEmpty() || hosts.contains(host.toLowerCase(Locale.ROOT));
  }

  private static boolean authorized(Map<String, List<String>> headers, String expected) {
    var auth = McpProtocol.singleHeader(headers, HEADER_AUTHORIZATION);
    if (auth == null || auth.length() <= 7) {
      return false;
    }
    if (!auth.substring(0, 7).equalsIgnoreCase("Bearer ")) {
      return false;
    }
    return TokenStore.matches(expected, auth.substring(7));
  }

  private static boolean validJsonContentType(Map<String, List<String>> headers) {
    var raw = McpProtocol.singleHeader(headers, HEADER_CONTENT_TYPE);
    if (raw == null) {
      return false;
    }
    var parts = raw.split(";", -1); // keeps an empty media type, refused below
    var mediaType = parts[0].strip().toLowerCase(Locale.ROOT);
    if (!"application/json".equals(mediaType)) {
      return false;
    }
    for (int i = 1; i < parts.length; i++) {
      var param = parts[i].strip();
      int eq = param.indexOf('=');
      if (eq > 0 && "charset".equalsIgnoreCase(param.substring(0, eq).strip())) {
        var charset = unquote(param.substring(eq + 1).strip());
        if (!"utf-8".equalsIgnoreCase(charset)) {
          return false;
        }
      }
    }
    return true;
  }

  private static String unquote(String value) {
    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }

  // A body that would still end within the drain is read and refused as counted.
  private static boolean contentLengthExceedsLimit(Map<String, List<String>> headers) {
    var raw = McpProtocol.singleHeader(headers, HEADER_CONTENT_LENGTH);
    if (raw == null) {
      return false;
    }
    try {
      return Long.parseLong(raw.strip()) > MAX_BODY_BYTES + DRAIN_BYTES;
    } catch (NumberFormatException _) {
      return false;
    }
  }

  private BodyRead readBodyBounded(HttpExchange exchange) {
    Future<BodyRead> task = executor.submit(() -> readUpToLimit(exchange.getRequestBody()));
    try {
      return task.get(bodyReadTimeoutMillis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException _) {
      // The reader is stopped once the 408 is out: interrupting it closes the channel.
      return new BodyRead.TimedOut(task);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return new BodyRead.Failed();
    } catch (ExecutionException _) {
      return new BodyRead.Failed();
    }
  }

  private static BodyRead readUpToLimit(InputStream in) {
    var out = new ByteArrayOutputStream();
    var buffer = new byte[8192];
    int total = 0;
    try {
      int n;
      while ((n = in.read(buffer)) >= 0) {
        total += n;
        if (total > MAX_BODY_BYTES) {
          in.readNBytes(DRAIN_BYTES); // dropped; stops at the body's end
          return new BodyRead.TooLarge();
        }
        out.write(buffer, 0, n);
      }
      return new BodyRead.Ok(ByteBuffer.wrap(out.toByteArray()));
    } catch (IOException _) {
      return new BodyRead.Failed();
    }
  }

  // As the JDK frames a request it passes on: chunked, or a single valid length.
  private static boolean hasBody(Map<String, List<String>> headers) {
    if (hasHeader(headers, "Transfer-Encoding")) {
      return true;
    }
    var length = McpProtocol.singleHeader(headers, HEADER_CONTENT_LENGTH);
    return length != null && Long.parseLong(length) > 0;
  }

  private static boolean hasHeader(Map<String, List<String>> headers, String name) {
    for (var entry : headers.entrySet()) {
      var values = entry.getValue();
      if (name.equalsIgnoreCase(entry.getKey()) && values != null && !values.isEmpty()) {
        return true;
      }
    }
    return false;
  }

  // Writes the answer, and ends the exchange's streams, on the handler's own thread within its
  // time. Past it, the interrupt closes the channel under the write, which throws, and the JDK then
  // drops the connection, which it would otherwise go on counting, as the answer did not end.
  private void sendBounded(HttpExchange exchange, McpResponse response) throws IOException {
    try (var _ = new WriteDeadline(writeTimeoutMillis, executor)) {
      send(exchange, response);
    }
  }

  // Interrupts the thread that made it once its time is up, unless closed before; once closed, no
  // interrupt comes, and one that came after the write had ended is cleared.
  private static final class WriteDeadline implements AutoCloseable {
    private final Thread writer = Thread.currentThread();
    private boolean open = true;

    WriteDeadline(long millis, Executor executor) {
      CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS, executor)
          .execute(this::expire);
    }

    private synchronized void expire() {
      if (open) {
        open = false;
        writer.interrupt();
      }
    }

    @Override
    public synchronized void close() {
      open = false;
      Thread.interrupted();
    }
  }

  private static void send(HttpExchange exchange, McpResponse response) throws IOException {
    for (var entry : response.headers().entrySet()) {
      exchange.getResponseHeaders().set(entry.getKey(), entry.getValue());
    }
    var body = response.body();
    if (body.length == 0) {
      exchange.sendResponseHeaders(response.status(), -1);
      return;
    }
    exchange.sendResponseHeaders(response.status(), body.length);
    try (var out = exchange.getResponseBody()) {
      out.write(body);
    }
  }
}
