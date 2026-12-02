package dev.hoori.db.core.mcp;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/** An immutable HTTP response produced by {@link McpProtocol} for the HTTP transport or a test. */
public record McpResponse(int status, Map<String, String> headers, byte[] body) {

  public static final byte[] NO_BODY = new byte[0];

  public McpResponse {
    headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
    body = body == null ? NO_BODY : Arrays.copyOf(body, body.length);
  }

  public static McpResponse empty(int status) {
    return new McpResponse(status, Map.of(), NO_BODY);
  }

  public static McpResponse empty(int status, Map<String, String> headers) {
    return new McpResponse(status, headers, NO_BODY);
  }

  public static McpResponse json(int status, byte[] body) {
    return new McpResponse(status, Map.of("Content-Type", "application/json; charset=utf-8"), body);
  }

  public static McpResponse json(int status, Map<String, String> extraHeaders, byte[] body) {
    var all = new java.util.LinkedHashMap<String, String>();
    all.put("Content-Type", "application/json; charset=utf-8");
    all.putAll(extraHeaders);
    return new McpResponse(status, all, body);
  }

  @Override
  public byte[] body() {
    return Arrays.copyOf(body, body.length);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof McpResponse r
        && status == r.status
        && headers.equals(r.headers)
        && Arrays.equals(body, r.body);
  }

  @Override
  public int hashCode() {
    return Objects.hash(status, headers, Arrays.hashCode(body));
  }

  @Override
  public String toString() {
    return "McpResponse[status=" + status + ", headers=" + headers + ", bytes=" + body.length + "]";
  }
}
