package dev.hoori.db.core.query;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A TCP relay to a real server, on a free port of 127.0.0.1, which can hold up what goes through
 * it: every connection but the first waits {@link #delay} before it is passed on, as a cancel's
 * connection does over a slow network, and {@link #freeze} holds everything, as a server that is
 * paused does.
 */
public final class Relay implements AutoCloseable {

  public static final String HOST = "127.0.0.1";

  private final ServerSocket server;
  private final String host;
  private final int port;
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private final CountDownLatch closed = new CountDownLatch(1);
  private volatile CountDownLatch request = new CountDownLatch(0);
  private volatile Duration delay = Duration.ZERO;
  private volatile boolean frozen;
  private int accepted;

  public Relay(String host, int port) throws IOException {
    this.server = new ServerSocket(0, 50, InetAddress.getByName(HOST));
    this.host = host;
    this.port = port;
    Thread.ofVirtual().start(this::accept);
  }

  public int port() {
    return server.getLocalPort();
  }

  /** How long every connection after the first waits before it reaches the server. */
  public void delay(Duration delay) {
    this.delay = delay;
  }

  /** From now on nothing goes through, and new connections wait. */
  public void freeze() {
    frozen = true;
  }

  /** Signals the first client traffic after login, even if the relay holds the request. */
  CountDownLatch nextRequest() {
    request = new CountDownLatch(1);
    return request;
  }

  private void accept() {
    try {
      while (true) {
        var client = server.accept();
        sockets.add(client);
        var later = accepted++ > 0;
        Thread.ofVirtual().start(() -> pass(client, later));
      }
    } catch (IOException _) {
      // The relay is closed.
    }
  }

  private void pass(Socket client, boolean later) {
    try (client) {
      if (later && closed.await(delay.toNanos(), TimeUnit.NANOSECONDS)) {
        return;
      }
      if (frozen) {
        closed.await();
        return;
      }
      Socket upstream;
      synchronized (this) {
        if (closed.getCount() == 0) {
          return;
        }
        upstream = new Socket(host, port);
        sockets.add(upstream);
      }
      Thread.ofVirtual().start(() -> copy(upstream, client, false));
      copy(client, upstream, true);
    } catch (IOException _) {
      // The client or the server went away.
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private void copy(Socket from, Socket to, boolean fromClient) {
    try (from;
        to) {
      InputStream in = from.getInputStream();
      OutputStream out = to.getOutputStream();
      var buffer = new byte[8192];
      for (int read; (read = in.read(buffer)) >= 0; ) {
        if (fromClient) {
          request.countDown();
        }
        if (frozen) {
          closed.await();
          return;
        }
        out.write(buffer, 0, read);
        out.flush();
      }
    } catch (IOException _) {
      // Closing both sockets also ends the other copy.
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static void close(Socket socket) {
    try {
      socket.close();
    } catch (IOException _) {
      // Closed already.
    }
  }

  @Override
  public synchronized void close() throws IOException {
    closed.countDown();
    server.close();
    sockets.forEach(Relay::close);
  }
}
